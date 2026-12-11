package com.intrafleettech.processing;

import com.intrafleettech.processing.EngineState.Episode;
import com.intrafleettech.processing.EngineState.Fix;
import com.intrafleettech.processing.EngineState.Stay;
import com.intrafleettech.processing.EngineState.Trip;
import com.intrafleettech.processing.Outputs.EventRow;
import com.intrafleettech.processing.Outputs.TripRow;
import com.intrafleettech.processing.Outputs.VisitRow;

import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The detectors (progress.md P3-2 to P3-7) as one pure fold: {@code fold(state, position)} changes the state and
 * says which trips and events to write. It reads no clock, no database and no network, so the same positions in
 * device-time order always give the same result, whenever and however often they are processed.
 *
 * <p>Rules that hold for every detector:
 * <ul>
 *   <li>Nothing derived crosses a change of owner. When a position belongs to another client or vehicle than the
 *       one before it, everything open is closed at the previous position and the state starts again.</li>
 *   <li>A row is written as soon as it is known and rewritten as it grows; the natural key (start time) never
 *       changes while it does.</li>
 *   <li>Whatever may still change is in the state, so {@link #reemit} can write it again from a checkpoint.</li>
 * </ul>
 */
public final class Engine {

    public static final String OVERSPEED = "OVERSPEED";
    public static final String DEVICE_OVERSPEED = "DEVICE_OVERSPEED";
    public static final String HARSH_ACCELERATION = "HARSH_ACCELERATION";
    public static final String HARSH_BRAKING = "HARSH_BRAKING";
    public static final String HARSH_CORNERING = "HARSH_CORNERING";
    public static final String UNKNOWN_TAG = "UNKNOWN_TAG";
    public static final String NO_DRIVER_TAG = "NO_DRIVER_TAG";
    public static final String POWER_UNPLUG = "POWER_UNPLUG";
    public static final String OFFLINE = "OFFLINE";

    public static final String MOVING = "MOVING";
    public static final String IDLING = "IDLING";
    public static final String PARKED = "PARKED";
    public static final String NO_GPS = "NO_GPS";

    /** Above this speed a vehicle counts as moving. */
    public static final double MOVING_KMH = 5;
    /** Reporting without a fix for this long is NO_GPS. */
    public static final long NO_GPS_AFTER_MS = 600_000;
    /** A step between two fixes that implies more than this is a GPS jump, not driving. */
    public static final double MAX_PLAUSIBLE_KMH = 200;
    /** An overspeed ends when speed falls below this share of the limit. */
    public static final double CLOSE_FACTOR = 0.97;
    /** A tracker-reported and a server-detected overspeed this close together are one episode. */
    public static final long LINK_TOLERANCE_MS = 30_000;
    /**
     * A stay at a site ends only when the vehicle is this far outside it: fixes of a vehicle parked at the fence
     * wander a few metres either way and must not end the stay.
     */
    public static final double SITE_EXIT_MARGIN_M = 30;
    /** AVL ID of the tracker's own overspeed event. */
    public static final int IO_OVERSPEED = 255;

    private static final int JUMPS_BEFORE_BELIEVED = 3;
    private static final double JUMP_SLACK_M = 50;

    /** The settings in force for a client's vehicle. Must return the same value for the same arguments in a run. */
    @FunctionalInterface
    public interface SettingsSource {
        Settings of(long tenantId, Long vehicleId);
    }

    private Engine() {
    }

    /** Takes one position, which must be later than every position folded into {@code s} before. */
    public static void fold(EngineState s, Pos p, SettingsSource settings, Outputs out) {
        long t = p.ms();

        // ---- a change of owner ends everything
        if (s.lastTime != 0 && (s.tenantId != p.tenantId() || !Objects.equals(s.vehicleId, p.vehicleId()))) {
            endTrip(s, settings.of(s.tenantId, s.vehicleId), out);
            closeEpisodes(s, s.lastTime, true, out);
            endStays(s, s.lastTime, out);
            boolean ignitionSeen = s.ignitionSeen;
            reset(s);
            s.ignitionSeen = ignitionSeen; // a fact about the tracker's wiring, not about its owner
        }
        Settings cfg = settings.of(p.tenantId(), p.vehicleId());
        s.tenantId = p.tenantId();
        s.vehicleId = p.vehicleId();

        // ---- a long silence ends the trip and any overspeed at the last record before it
        if (s.lastTime != 0 && t - s.lastTime >= cfg.gapMs()) {
            endTrip(s, cfg, out);
            closeEpisodes(s, s.lastTime, false, out);
        }
        // ---- ignition has been off long enough: the trip that ended then can no longer resume
        if (s.trip != null && s.trip.endedAt != null && t - s.trip.endedAt >= cfg.tripEndDelayMs()) {
            s.trip = null;
        }

        // ---- ignition and movement
        boolean moving = Boolean.TRUE.equals(p.movement()) || (p.fixValid() && p.speedKmh() > MOVING_KMH);
        boolean wasOn = s.ignition;
        boolean on = switch (cfg.ignitionSource()) {
            case MOVEMENT -> moving;
            case IGNITION -> p.ignition() != null ? p.ignition() : wasOn;
            case AUTO -> {
                if (p.ignition() != null) {
                    s.ignitionSeen = true;
                    yield p.ignition();
                }
                yield s.ignitionSeen ? wasOn : moving;
            }
        };

        // ---- driver tag: cleared when ignition goes off, set by any record that carries one. This works whether
        // the tracker sends the tag once or on every record.
        if (wasOn && !on) {
            s.tag = null;
        }
        if (p.driverTag() != null && !p.driverTag().equals(s.tag)) {
            s.tag = p.driverTag();
            out.tagSeen(s.tenantId, s.tag, t);
            Map<String, Object> payload = Outputs.payload();
            payload.put("tag", s.tag);
            out.event(new EventRow(s.tenantId, s.vehicleId, UNKNOWN_TAG, t, t, lat(p, s), lon(p, s), s.tag, payload,
                    null, true));
        }

        trip(s, p, t, on, moving, cfg, out);
        overspeed(s, p, t, on, cfg, out);
        harsh(s, p, t, out);
        unplug(s, p, t, out);
        sites(s, p, t, cfg, out);

        // ---- status after this record
        if (p.fixValid()) {
            s.noFixSince = null;
        } else if (s.noFixSince == null) {
            s.noFixSince = t;
        }
        boolean fast = p.fixValid() ? p.speedKmh() > MOVING_KMH : moving;
        String status = s.noFixSince != null && t - s.noFixSince >= NO_GPS_AFTER_MS ? NO_GPS
                : !on ? PARKED
                : fast ? MOVING : IDLING;
        if (!status.equals(s.status)) {
            s.status = status;
            s.statusSince = t;
        }

        if (p.fixValid()) {
            s.lastFix = new Fix(p.lat(), p.lon(), t);
        }
        s.ignition = on;
        s.moving = moving;
        s.lastTime = t;
    }

    /**
     * Writes again every row the state can still change: the trip in progress (or just ended), the current
     * overspeed episodes, an open power-unplug. A rewind starts with this, so rows that later positions had grown
     * go back to what they were at the checkpoint.
     */
    public static void reemit(EngineState s, SettingsSource settings, Outputs out) {
        if (s.lastTime == 0) {
            return;
        }
        if (s.trip != null) {
            emitTrip(s, settings.of(s.tenantId, s.vehicleId), true, out);
        }
        if (s.overCandidate != null) {
            // Later positions may have turned this candidate into an event that starts here; the replay writes it
            // again if they still do.
            out.removeEvent(OVERSPEED, s.overCandidate.t);
        }
        emitOver(s, out);
        emitDeviceOver(s, out);
        if (s.unplug != null) {
            emitUnplug(s, out);
        }
        if (s.stays != null) {
            s.stays.forEach((zone, stay) -> out.visit(new VisitRow(s.tenantId, s.vehicleId, zone, stay.start, null)));
        }
        if (s.stayCandidates != null) {
            // As with an overspeed candidate: later positions may have made a visit that starts here.
            s.stayCandidates.forEach(out::removeVisit);
        }
    }

    // ------------------------------------------------------------------------------------------------- trips

    private static void trip(EngineState s, Pos p, long t, boolean on, boolean moving, Settings cfg, Outputs out) {
        Trip trip = s.trip;
        if (trip != null && trip.endedAt != null && on) {
            // Ignition came back within the delay: the same trip goes on. The pause is neither driving nor idling.
            trip.endedAt = null;
            trip.lastT = t;
        }
        if (trip == null && on && moving) {
            trip = s.trip = new Trip();
            trip.start = t;
            trip.lastT = t;
            // Where the vehicle is when it sets off: this record's fix, else where it was last seen.
            Fix from = p.fixValid() ? new Fix(p.lat(), p.lon(), t) : s.lastFix;
            if (from != null) {
                trip.fix = new Fix(from.lat, from.lon, from.t);
                trip.startLat = trip.endLat = from.lat;
                trip.startLon = trip.endLon = from.lon;
            }
            trip.canStart = p.canMileageM();
            trip.odoStart = p.odometerM();
        }
        if (trip == null || trip.endedAt != null) {
            return;
        }
        // The stretch since the previous record was idling if the vehicle stood still with ignition on.
        if (t > trip.lastT && !s.moving) {
            trip.idleMs += t - trip.lastT;
        }
        trip.lastT = t;
        if (p.fixValid()) {
            if (trip.fix == null) {
                accept(trip, p, t);
                if (trip.startLat == null) {
                    trip.startLat = p.lat();
                    trip.startLon = p.lon();
                }
            } else {
                double metres = haversineM(trip.fix.lat, trip.fix.lon, p.lat(), p.lon());
                double plausible = MAX_PLAUSIBLE_KMH / 3.6 * (t - trip.fix.t) / 1000.0 + JUMP_SLACK_M;
                if (metres <= plausible) {
                    trip.gpsM += metres;
                    accept(trip, p, t);
                } else if (++trip.rejected >= JUMPS_BEFORE_BELIEVED) {
                    accept(trip, p, t); // the vehicle really is there now; the way it got there is not counted
                }
            }
            trip.maxSpeed = Math.max(trip.maxSpeed, p.speedKmh());
        }
        if (trip.canStart != null && p.canMileageM() != null) {
            trip.canLast = p.canMileageM();
        }
        if (trip.odoStart != null && p.odometerM() != null) {
            trip.odoLast = p.odometerM();
        }
        if (s.tag != null) {
            trip.tag = s.tag; // the last tag seen is the trip's driver
        }
        if (!on) {
            trip.endedAt = t;
        }
        emitTrip(s, cfg, false, out);
    }

    private static void accept(Trip trip, Pos p, long t) {
        trip.fix = new Fix(p.lat(), p.lon(), t);
        trip.endLat = p.lat();
        trip.endLon = p.lon();
        trip.rejected = 0;
    }

    /** Ends a running trip at its last record and forgets it (silence or change of owner). */
    private static void endTrip(EngineState s, Settings cfg, Outputs out) {
        Trip trip = s.trip;
        if (trip == null) {
            return;
        }
        if (trip.endedAt == null) {
            trip.endedAt = trip.lastT;
            emitTrip(s, cfg, false, out);
        }
        s.trip = null;
    }

    /**
     * @param restore writing the state of a checkpoint back: remove what this state says does not exist, even if
     *                the state does not remember having written it (later positions may have)
     */
    private static void emitTrip(EngineState s, Settings cfg, boolean restore, Outputs out) {
        Trip trip = s.trip;
        boolean closed = trip.endedAt != null;
        long end = closed ? trip.endedAt : trip.lastT;
        double plausible = MAX_PLAUSIBLE_KMH / 3.6 * (end - trip.start) / 1000.0 + 1_000;
        long metres;
        String source;
        if (trip.canStart != null && trip.canLast != null && plausible(trip.canLast - trip.canStart, plausible)) {
            metres = trip.canLast - trip.canStart;
            source = "CAN";
        } else if (trip.odoStart != null && trip.odoLast != null && plausible(trip.odoLast - trip.odoStart, plausible)) {
            metres = trip.odoLast - trip.odoStart;
            source = "ODOMETER";
        } else {
            metres = Math.round(trip.gpsM);
            source = "GPS";
        }
        boolean tooShort = closed && (metres < cfg.minDistanceM() || end - trip.start < cfg.minDurationMs());
        if (tooShort) {
            if (trip.written || restore) {
                out.removeTrip(trip.start);
                trip.written = false;
            }
        } else {
            out.trip(new TripRow(s.tenantId, s.vehicleId, trip.start, end, trip.startLat, trip.startLon, trip.endLat,
                    trip.endLon, (int) Math.min(metres, Integer.MAX_VALUE), source, round1(trip.maxSpeed),
                    (int) (trip.idleMs / 1000), closed ? "CLOSED" : "OPEN", trip.tag));
            trip.written = true;
        }
        boolean noTag = closed && !tooShort && cfg.requiresDriverTag() && trip.tag == null;
        if (noTag) {
            Map<String, Object> payload = Outputs.payload();
            payload.put("tripStart", Instant.ofEpochMilli(trip.start).toString());
            out.event(new EventRow(s.tenantId, s.vehicleId, NO_DRIVER_TAG, trip.start, end, trip.startLat,
                    trip.startLon, null, payload, null, false));
            trip.noTagEvent = true;
        } else if (trip.noTagEvent || restore) {
            out.removeEvent(NO_DRIVER_TAG, trip.start);
            trip.noTagEvent = false;
        }
    }

    private static boolean plausible(long metres, double most) {
        return metres >= 0 && metres <= most;
    }

    // --------------------------------------------------------------------------------------------- overspeed

    private static void overspeed(EngineState s, Pos p, long t, boolean on, Settings cfg, Outputs out) {
        boolean serverChanged = false;
        boolean deviceChanged = false;

        // Server-side: two records in a row above the limit open an event that starts at the first of them; it
        // closes below 97 % of the limit. Records without a fix say nothing about speed.
        Episode over = s.over;
        if (over != null && over.open()) {
            over.last = t;
            if (p.fixValid()) {
                over.maxSpeed = Math.max(over.maxSpeed, p.speedKmh());
                if (p.speedKmh() < CLOSE_FACTOR * over.limit) {
                    close(over, t, p.lat(), p.lon(), p.speedKmh());
                }
            }
            if (over.open() && !on) {
                close(over, t, lat(p, s), lon(p, s), null);
            }
            serverChanged = true;
        } else if (p.fixValid() && on) {
            if (p.speedKmh() > cfg.speedLimitKmh()) {
                if (s.overCandidate == null) {
                    s.overCandidate = new Fix(p.lat(), p.lon(), t);
                    s.overCandidateSpeed = p.speedKmh();
                } else {
                    over = s.over = new Episode();
                    over.start = s.overCandidate.t;
                    over.lat = s.overCandidate.lat;
                    over.lon = s.overCandidate.lon;
                    over.startSpeed = s.overCandidateSpeed;
                    over.maxSpeed = Math.max(s.overCandidateSpeed, p.speedKmh());
                    over.last = t;
                    over.limit = cfg.speedLimitKmh();
                    over.tag = s.tag;
                    s.overCandidate = null;
                    s.overCandidateSpeed = null;
                    serverChanged = true;
                }
            } else {
                s.overCandidate = null;
                s.overCandidateSpeed = null;
            }
        } else if (!on) {
            s.overCandidate = null;
            s.overCandidateSpeed = null;
        }

        // Tracker-side: the tracker sends one event record (AVL 255) when its own overspeed starts and one when it
        // ends. They are paired in order; ignition off or a long silence closes one left open.
        Episode device = s.deviceOver;
        if (p.eventIoId() == IO_OVERSPEED) {
            double speed = p.overspeedKmh() != null ? p.overspeedKmh() : p.speedKmh();
            if (device == null || !device.open()) {
                device = s.deviceOver = new Episode();
                device.start = t;
                device.last = t;
                device.lat = lat(p, s);
                device.lon = lon(p, s);
                device.startSpeed = speed;
                device.maxSpeed = speed;
                device.tag = s.tag;
            } else {
                device.maxSpeed = Math.max(device.maxSpeed, speed);
                close(device, t, lat(p, s), lon(p, s), speed);
            }
            deviceChanged = true;
        } else if (device != null && device.open()) {
            device.last = t;
            if (!on) {
                close(device, t, lat(p, s), lon(p, s), null);
                deviceChanged = true;
            }
        }

        if (!serverChanged && !deviceChanged) {
            return;
        }
        boolean together = link(s);
        if (serverChanged || together) {
            emitOver(s, out);
        }
        if (deviceChanged || together) {
            emitDeviceOver(s, out);
        }
    }

    private static void close(Episode episode, long t, Double lat, Double lon, Double speed) {
        episode.end = t;
        episode.last = t;
        episode.endLat = lat;
        episode.endLon = lon;
        episode.endSpeed = speed;
    }

    /**
     * Joins the current tracker-reported and server-detected episodes when they overlap; each episode joins at
     * most one of the other kind. Returns true when the two are joined to each other.
     */
    private static boolean link(EngineState s) {
        Episode over = s.over;
        Episode device = s.deviceOver;
        if (over == null || device == null) {
            return false;
        }
        if (over.linked == null && device.linked == null) {
            long overEnd = over.end != null ? over.end : over.last;
            long deviceEnd = device.end != null ? device.end : device.last;
            if (over.start <= deviceEnd + LINK_TOLERANCE_MS && device.start <= overEnd + LINK_TOLERANCE_MS) {
                over.linked = device.start;
                device.linked = over.start;
            }
        }
        boolean together = over.linked != null && over.linked == device.start
                && device.linked != null && device.linked == over.start;
        if (together) {
            over.devStart = device.start;
            over.devEnd = device.end;
            over.devStartSpeed = device.startSpeed;
            over.devEndSpeed = device.endSpeed;
        }
        return together;
    }

    /** Closes whatever is open at {@code at}: a silence or a change of owner. */
    private static void closeEpisodes(EngineState s, long at, boolean unplugToo, Outputs out) {
        s.overCandidate = null;
        s.overCandidateSpeed = null;
        Double lat = s.lastFix == null ? null : s.lastFix.lat;
        Double lon = s.lastFix == null ? null : s.lastFix.lon;
        boolean server = s.over != null && s.over.open();
        boolean device = s.deviceOver != null && s.deviceOver.open();
        if (server) {
            close(s.over, at, lat, lon, null);
        }
        if (device) {
            close(s.deviceOver, at, lat, lon, null);
        }
        if (server || device) {
            boolean together = link(s);
            if (server || together) {
                emitOver(s, out);
            }
            if (device || together) {
                emitDeviceOver(s, out);
            }
        }
        if (unplugToo && s.unplug != null) {
            close(s.unplug, at, lat, lon, null);
            emitUnplug(s, out);
            s.unplug = null;
        }
    }

    private static void emitOver(EngineState s, Outputs out) {
        Episode over = s.over;
        if (over == null) {
            return;
        }
        Map<String, Object> payload = Outputs.payload();
        payload.put("limitKmh", over.limit);
        payload.put("maxSpeedKmh", round1(over.maxSpeed));
        payload.put("durationS", ((over.end != null ? over.end : over.last) - over.start) / 1000);
        if (over.endLat != null) {
            payload.put("endLat", over.endLat);
            payload.put("endLon", over.endLon);
        }
        if (over.devStart != null) {
            Map<String, Object> reported = Outputs.payload();
            reported.put("startTime", Instant.ofEpochMilli(over.devStart).toString());
            if (over.devEnd != null) {
                reported.put("endTime", Instant.ofEpochMilli(over.devEnd).toString());
            }
            reported.put("startSpeedKmh", round1(over.devStartSpeed));
            if (over.devEndSpeed != null) {
                reported.put("endSpeedKmh", round1(over.devEndSpeed));
            }
            payload.put("deviceReported", reported);
        }
        out.event(new EventRow(s.tenantId, s.vehicleId, OVERSPEED, over.start, over.end, over.lat, over.lon, over.tag,
                payload, null, false));
    }

    private static void emitDeviceOver(EngineState s, Outputs out) {
        Episode device = s.deviceOver;
        if (device == null) {
            return;
        }
        Map<String, Object> payload = Outputs.payload();
        payload.put("startSpeedKmh", round1(device.startSpeed));
        if (device.endSpeed != null) {
            payload.put("endSpeedKmh", round1(device.endSpeed));
        }
        payload.put("durationS", ((device.end != null ? device.end : device.last) - device.start) / 1000);
        out.event(new EventRow(s.tenantId, s.vehicleId, DEVICE_OVERSPEED, device.start, device.end, device.lat,
                device.lon, device.tag, payload, device.linked, false));
    }

    // -------------------------------------------------------------------------------- harsh driving, power

    private static void harsh(EngineState s, Pos p, long t, Outputs out) {
        if (p.harshType() == null) {
            return;
        }
        String type = switch (p.harshType()) {
            case 1 -> HARSH_ACCELERATION;
            case 2 -> HARSH_BRAKING;
            case 3 -> HARSH_CORNERING;
            default -> null;
        };
        if (type == null) {
            return;
        }
        Map<String, Object> payload = Outputs.payload();
        if (p.harshValue() != null) {
            payload.put("value", p.harshValue());
        }
        if (p.fixValid()) {
            payload.put("speedKmh", round1(p.speedKmh()));
        }
        out.event(new EventRow(s.tenantId, s.vehicleId, type, t, t, lat(p, s), lon(p, s), s.tag, payload, null, false));
    }

    private static void unplug(EngineState s, Pos p, long t, Outputs out) {
        if (p.unplug() == null) {
            return;
        }
        if (p.unplug() && s.unplug == null) {
            Episode unplug = s.unplug = new Episode();
            unplug.start = t;
            unplug.last = t;
            unplug.lat = lat(p, s);
            unplug.lon = lon(p, s);
            unplug.tag = s.tag;
            emitUnplug(s, out);
        } else if (!p.unplug() && s.unplug != null) {
            close(s.unplug, t, lat(p, s), lon(p, s), null);
            emitUnplug(s, out);
            s.unplug = null;
        }
    }

    private static void emitUnplug(EngineState s, Outputs out) {
        Episode unplug = s.unplug;
        out.event(new EventRow(s.tenantId, s.vehicleId, POWER_UNPLUG, unplug.start, unplug.end, unplug.lat, unplug.lon,
                unplug.tag, Outputs.payload(), null, false));
    }

    // ------------------------------------------------------------------------------------------------- sites

    /**
     * Stays at the client's sites. Two fixes in a row inside a site start a stay at the first of them; two in a
     * row clear of it (outside by more than the margin) end it at the first of those. One stray fix, in or out,
     * changes nothing. Silence does not end a stay: a truck parked in the depot over a weekend is still there.
     */
    private static void sites(EngineState s, Pos p, long t, Settings cfg, Outputs out) {
        boolean staying = s.stays != null && !s.stays.isEmpty();
        if (cfg.zones().isEmpty() && !staying) {
            s.stayCandidates = null;
            return;
        }
        if (staying) {
            // A site that was removed (or is unknown to these settings) ends the stay when it stopped being in force.
            for (Iterator<Map.Entry<Long, Stay>> it = s.stays.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Long, Stay> entry = it.next();
                Zone zone = zone(cfg, entry.getKey());
                if (zone == null || t >= zone.untilMs()) {
                    long start = entry.getValue().start;
                    long end = zone == null ? Math.max(start, s.lastTime) : Math.max(start, zone.untilMs());
                    out.visit(new VisitRow(s.tenantId, s.vehicleId, entry.getKey(), start, end));
                    it.remove();
                }
            }
        }
        if (!p.fixValid()) {
            return;
        }
        for (Zone zone : cfg.zones()) {
            if (!zone.activeAt(t)) {
                if (s.stayCandidates != null) {
                    s.stayCandidates.remove(zone.id());
                }
                continue;
            }
            Stay stay = s.stays == null ? null : s.stays.get(zone.id());
            boolean inside = zone.contains(p.lat(), p.lon());
            if (stay == null) {
                Long first = s.stayCandidates == null ? null : s.stayCandidates.get(zone.id());
                if (!inside) {
                    if (first != null) {
                        s.stayCandidates.remove(zone.id());
                    }
                } else if (first == null) {
                    if (s.stayCandidates == null) {
                        s.stayCandidates = new TreeMap<>();
                    }
                    s.stayCandidates.put(zone.id(), t);
                } else {
                    s.stayCandidates.remove(zone.id());
                    if (s.stays == null) {
                        s.stays = new TreeMap<>();
                    }
                    s.stays.put(zone.id(), new Stay(first));
                    out.visit(new VisitRow(s.tenantId, s.vehicleId, zone.id(), first, null));
                }
            } else if (inside || !zone.clearOf(p.lat(), p.lon(), SITE_EXIT_MARGIN_M)) {
                stay.out = null;
            } else if (stay.out == null) {
                stay.out = t;
            } else {
                out.visit(new VisitRow(s.tenantId, s.vehicleId, zone.id(), stay.start, stay.out));
                s.stays.remove(zone.id());
            }
        }
        if (s.stays != null && s.stays.isEmpty()) {
            s.stays = null;
        }
        if (s.stayCandidates != null && s.stayCandidates.isEmpty()) {
            s.stayCandidates = null;
        }
    }

    private static Zone zone(Settings cfg, long id) {
        for (Zone zone : cfg.zones()) {
            if (zone.id() == id) {
                return zone;
            }
        }
        return null;
    }

    /** Ends every stay at {@code at}: the vehicle now belongs to someone else. */
    private static void endStays(EngineState s, long at, Outputs out) {
        if (s.stays != null) {
            s.stays.forEach((zone, stay) ->
                    out.visit(new VisitRow(s.tenantId, s.vehicleId, zone, stay.start, Math.max(stay.start, at))));
        }
        s.stays = null;
        s.stayCandidates = null;
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private static void reset(EngineState s) {
        s.lastTime = 0;
        s.ignition = false;
        s.ignitionSeen = false;
        s.moving = false;
        s.lastFix = null;
        s.noFixSince = null;
        s.tag = null;
        s.trip = null;
        s.overCandidate = null;
        s.overCandidateSpeed = null;
        s.over = null;
        s.deviceOver = null;
        s.unplug = null;
        s.status = null;
        s.statusSince = 0;
        s.stays = null;
        s.stayCandidates = null;
    }

    /** This record's position, else the last known one. */
    private static Double lat(Pos p, EngineState s) {
        return p.fixValid() ? p.lat() : s.lastFix == null ? null : (Double) s.lastFix.lat;
    }

    private static Double lon(Pos p, EngineState s) {
        return p.fixValid() ? p.lon() : s.lastFix == null ? null : (Double) s.lastFix.lon;
    }

    static double round1(double value) {
        return Math.round(value * 10) / 10.0;
    }

    /** Great-circle distance in metres. */
    public static double haversineM(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * 6_371_008.8 * Math.asin(Math.min(1, Math.sqrt(a)));
    }
}
