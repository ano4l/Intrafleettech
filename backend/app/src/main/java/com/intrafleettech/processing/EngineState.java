package com.intrafleettech.processing;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.TreeMap;

/**
 * Everything the engine carries from one position to the next for one tracker. Stored as JSON in
 * {@code device_state} and in checkpoints; times are epoch milliseconds.
 *
 * <p>Change {@link #VERSION} whenever a stored state would be read wrongly by new code: every tracker is then
 * derived again from its positions instead of continuing from an incompatible state.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public final class EngineState {

    public static final int VERSION = 1;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Fix {
        public double lat;
        public double lon;
        public long t;

        public Fix() {
        }

        public Fix(double lat, double lon, long t) {
            this.lat = lat;
            this.lon = lon;
            this.t = t;
        }
    }

    /** A trip that is running, or that ended when ignition went off and may still resume (a flicker). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Trip {
        public long start;
        public Double startLat;
        public Double startLon;
        public Double endLat;
        public Double endLon;
        /** Time of the last record that belonged to the running trip. */
        public long lastT;
        /** Set when ignition went off: the trip's end unless ignition comes back within the delay. */
        public Long endedAt;
        /** Straight-line metres between accepted fixes. */
        public double gpsM;
        /** The last accepted fix. */
        public Fix fix;
        /** Fixes in a row refused as jumps; after three the new place is believed. */
        public int rejected;
        /** Engine mileage and GPS odometer at the first record; null when that record did not carry them. */
        public Long canStart;
        public Long canLast;
        public Long odoStart;
        public Long odoLast;
        public double maxSpeed;
        public long idleMs;
        public String tag;
        /** A trip row exists (it must be removed if the trip turns out too short). */
        public boolean written;
        /** A NO_DRIVER_TAG event exists for this trip. */
        public boolean noTagEvent;
    }

    /** An overspeed (server-detected or tracker-reported) or power-unplug episode, open or the last one closed. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Episode {
        public long start;
        public Long end;
        /** Time of the last record seen while open. */
        public long last;
        public Double lat;
        public Double lon;
        public Double endLat;
        public Double endLon;
        public double startSpeed;
        public double maxSpeed;
        public Double endSpeed;
        public int limit;
        public String tag;
        /** Start of the episode of the other kind (server or tracker) that describes the same overspeed. */
        public Long linked;
        /** For a server episode: what the tracker reported about it. */
        public Long devStart;
        public Long devEnd;
        public Double devStartSpeed;
        public Double devEndSpeed;

        public boolean open() {
            return end == null;
        }
    }

    /** A stay at a site that is going on. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Stay {
        /** Time of the first fix inside. */
        public long start;
        /** Time of the first fix clear of the site, waiting for a second one before the stay ends. */
        public Long out;

        public Stay() {
        }

        public Stay(long start) {
            this.start = start;
        }
    }

    public long tenantId;
    public Long vehicleId;
    /** Time of the last position folded; 0 when none. */
    public long lastTime;
    public boolean ignition;
    /** The tracker has delivered the ignition reading at least once. */
    public boolean ignitionSeen;
    public boolean moving;
    public Fix lastFix;
    /** Time of the first record without a fix since the last fix. */
    public Long noFixSince;
    /** The tag currently presented. */
    public String tag;
    public Trip trip;
    /** First record over the limit, waiting for a second one. */
    public Fix overCandidate;
    public Double overCandidateSpeed;
    public Episode over;
    public Episode deviceOver;
    public Episode unplug;
    public String status;
    public long statusSince;
    /** Sites the vehicle is at, by site id. Null in states stored before sites existed: at none. */
    public TreeMap<Long, Stay> stays;
    /** Sites one fix has been seen inside, waiting for a second one: site id to the time of that fix. */
    public TreeMap<Long, Long> stayCandidates;
}
