package com.intrafleettech.processing;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * What a run of the engine wants written, by natural key. A later write for the same key replaces an earlier one,
 * so a run costs one statement per trip or event it touched, not one per position.
 */
public final class Outputs {

    public record TripRow(long tenantId, Long vehicleId, long startMs, long endMs, Double startLat, Double startLon,
                          Double endLat, Double endLon, int distanceM, String distanceSource, double maxSpeedKmh,
                          int idleS, String status, String driverTag) {
    }

    /**
     * @param mergedIntoMs     for a tracker-reported overspeed: start of the OVERSPEED event that represents it
     * @param onlyIfTagUnknown write the event only while the tag has no driver (UNKNOWN_TAG)
     */
    public record EventRow(long tenantId, Long vehicleId, String type, long startMs, Long endMs, Double lat,
                           Double lon, String driverTag, Map<String, Object> payload, Long mergedIntoMs,
                           boolean onlyIfTagUnknown) {
    }

    /** @param exitMs null while the vehicle is still at the site */
    public record VisitRow(long tenantId, Long vehicleId, long zoneId, long enterMs, Long exitMs) {
    }

    public record VisitKey(long zoneId, long enterMs) implements Comparable<VisitKey> {
        @Override
        public int compareTo(VisitKey other) {
            int byTime = Long.compare(enterMs, other.enterMs);
            return byTime != 0 ? byTime : Long.compare(zoneId, other.zoneId);
        }
    }

    public record EventKey(String type, long startMs) implements Comparable<EventKey> {
        @Override
        public int compareTo(EventKey other) {
            int byTime = Long.compare(startMs, other.startMs);
            return byTime != 0 ? byTime : type.compareTo(other.type);
        }
    }

    public record TagKey(long tenantId, String tag) implements Comparable<TagKey> {
        @Override
        public int compareTo(TagKey other) {
            int byTenant = Long.compare(tenantId, other.tenantId);
            return byTenant != 0 ? byTenant : tag.compareTo(other.tag);
        }
    }

    public record TagSeen(long firstMs, long lastMs) {
    }

    /** By start time; a null value means "remove the trip". */
    private final Map<Long, TripRow> trips = new TreeMap<>();
    /** A null value means "remove the event". */
    private final Map<EventKey, EventRow> events = new TreeMap<>();
    private final Map<TagKey, TagSeen> tags = new TreeMap<>();
    /** A null value means "remove the visit". */
    private final Map<VisitKey, VisitRow> visits = new TreeMap<>();

    public void trip(TripRow row) {
        trips.put(row.startMs(), row);
    }

    public void removeTrip(long startMs) {
        trips.put(startMs, null);
    }

    public void event(EventRow row) {
        events.put(new EventKey(row.type(), row.startMs()), row);
    }

    public void removeEvent(String type, long startMs) {
        events.put(new EventKey(type, startMs), null);
    }

    public void visit(VisitRow row) {
        visits.put(new VisitKey(row.zoneId(), row.enterMs()), row);
    }

    public void removeVisit(long zoneId, long enterMs) {
        visits.put(new VisitKey(zoneId, enterMs), null);
    }

    public void tagSeen(long tenantId, String tag, long timeMs) {
        tags.merge(new TagKey(tenantId, tag), new TagSeen(timeMs, timeMs),
                (a, b) -> new TagSeen(Math.min(a.firstMs(), b.firstMs()), Math.max(a.lastMs(), b.lastMs())));
    }

    public Map<Long, TripRow> trips() {
        return trips;
    }

    public Map<EventKey, EventRow> events() {
        return events;
    }

    public Map<TagKey, TagSeen> tags() {
        return tags;
    }

    public Map<VisitKey, VisitRow> visits() {
        return visits;
    }

    public boolean isEmpty() {
        return trips.isEmpty() && events.isEmpty() && tags.isEmpty() && visits.isEmpty();
    }

    /** Payload maps keep insertion order so the stored JSON is the same on every replay. */
    public static Map<String, Object> payload() {
        return new LinkedHashMap<>();
    }
}
