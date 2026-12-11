package com.intrafleettech.processing;

/**
 * A client's site as the engine tests positions against it: a circle or a polygon, and the period it is in force.
 * Pure geometry on plain numbers; sites are at most tens of kilometres across, so the ground is treated as flat
 * around the point being tested.
 *
 * @param ring    polygon corners as lat0, lon0, lat1, lon1, ... (not closed); null for a circle
 * @param fromMs  positions before this time are not tested against the site
 * @param untilMs positions from this time on are not tested against it; {@link Long#MAX_VALUE} while it exists
 */
public record Zone(long id, double lat, double lon, double radiusM, double[] ring,
                   double minLat, double maxLat, double minLon, double maxLon, long fromMs, long untilMs) {

    /** Metres per degree of latitude; close enough for longitude too once scaled by the cosine of the latitude. */
    static final double M_PER_DEG = 111_320;

    public static final int MIN_CORNERS = 3;
    public static final int MAX_CORNERS = 200;

    public static Zone circle(long id, double lat, double lon, double radiusM, long fromMs, Long untilMs) {
        double dLat = radiusM / M_PER_DEG;
        double dLon = radiusM / (M_PER_DEG * Math.max(0.01, Math.cos(Math.toRadians(lat))));
        return new Zone(id, lat, lon, radiusM, null, lat - dLat, lat + dLat, lon - dLon, lon + dLon, fromMs,
                untilMs == null ? Long.MAX_VALUE : untilMs);
    }

    /** @param ring lat0, lon0, lat1, lon1, ... with at least three corners */
    public static Zone polygon(long id, double[] ring, long fromMs, Long untilMs) {
        if (ring.length < 2 * MIN_CORNERS || ring.length % 2 != 0) {
            throw new IllegalArgumentException("A polygon needs at least three corners");
        }
        double minLat = Double.MAX_VALUE;
        double maxLat = -Double.MAX_VALUE;
        double minLon = Double.MAX_VALUE;
        double maxLon = -Double.MAX_VALUE;
        for (int i = 0; i < ring.length; i += 2) {
            minLat = Math.min(minLat, ring[i]);
            maxLat = Math.max(maxLat, ring[i]);
            minLon = Math.min(minLon, ring[i + 1]);
            maxLon = Math.max(maxLon, ring[i + 1]);
        }
        return new Zone(id, 0, 0, 0, ring.clone(), minLat, maxLat, minLon, maxLon, fromMs,
                untilMs == null ? Long.MAX_VALUE : untilMs);
    }

    public boolean isCircle() {
        return ring == null;
    }

    public boolean activeAt(long timeMs) {
        return timeMs >= fromMs && timeMs < untilMs;
    }

    /** Whether the point is inside the site (on the edge counts as inside for a circle). */
    public boolean contains(double pLat, double pLon) {
        if (pLat < minLat || pLat > maxLat || pLon < minLon || pLon > maxLon) {
            return false;
        }
        if (isCircle()) {
            return Engine.haversineM(lat, lon, pLat, pLon) <= radiusM;
        }
        // Ray casting: count the edges a ray from the point towards +longitude crosses.
        boolean inside = false;
        int n = ring.length / 2;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            double latI = ring[2 * i];
            double lonI = ring[2 * i + 1];
            double latJ = ring[2 * j];
            double lonJ = ring[2 * j + 1];
            if ((latI > pLat) != (latJ > pLat) && pLon < (lonJ - lonI) * (pLat - latI) / (latJ - latI) + lonI) {
                inside = !inside;
            }
        }
        return inside;
    }

    /**
     * Whether the point is outside the site by more than {@code marginM}. A vehicle parked at the fence, whose
     * fixes wander a few metres either way, is neither {@link #contains inside} nor clear: it has not left.
     */
    public boolean clearOf(double pLat, double pLon, double marginM) {
        if (isCircle()) {
            return Engine.haversineM(lat, lon, pLat, pLon) > radiusM + marginM;
        }
        if (contains(pLat, pLon)) {
            return false;
        }
        double scaleLon = M_PER_DEG * Math.cos(Math.toRadians(pLat));
        int n = ring.length / 2;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            double ax = (ring[2 * j + 1] - pLon) * scaleLon;
            double ay = (ring[2 * j] - pLat) * M_PER_DEG;
            double bx = (ring[2 * i + 1] - pLon) * scaleLon;
            double by = (ring[2 * i] - pLat) * M_PER_DEG;
            if (distanceToSegment(ax, ay, bx, by) <= marginM) {
                return false;
            }
        }
        return true;
    }

    /** Distance from the origin to the segment a-b, all in metres. */
    private static double distanceToSegment(double ax, double ay, double bx, double by) {
        double dx = bx - ax;
        double dy = by - ay;
        double length2 = dx * dx + dy * dy;
        double t = length2 == 0 ? 0 : Math.max(0, Math.min(1, -(ax * dx + ay * dy) / length2));
        return Math.hypot(ax + t * dx, ay + t * dy);
    }

    /** Ground area in square metres: the smaller of two overlapping sites names a place more exactly. */
    public double areaM2() {
        if (isCircle()) {
            return Math.PI * radiusM * radiusM;
        }
        double scaleLon = M_PER_DEG * Math.cos(Math.toRadians((minLat + maxLat) / 2));
        double twice = 0;
        int n = ring.length / 2;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            twice += (ring[2 * j + 1] * scaleLon) * (ring[2 * i] * M_PER_DEG) - (ring[2 * i + 1] * scaleLon) * (ring[2 * j] * M_PER_DEG);
        }
        return Math.abs(twice) / 2;
    }
}
