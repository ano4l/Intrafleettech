package com.intrafleettech.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A polyline of WGS84 points that a simulated vehicle drives along. Distances use the haversine formula;
 * positions between vertices are interpolated linearly (segments are short: the bundled routes follow the road,
 * with a vertex wherever it bends by more than about 4 m, so the longest straight is under 10 km).
 *
 * <p>Immutable and thread-safe.
 */
public final class Route {

    /** Mean Earth radius in metres (IUGG). */
    static final double EARTH_RADIUS_M = 6_371_008.8;

    /** A position on the route with the heading of the segment it lies on (0 = north, clockwise). */
    public record Point(double lat, double lon, double headingDeg) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String name;
    private final double[] lats;
    private final double[] lons;
    /** cumulative[i] = distance from the first vertex to vertex i, metres. */
    private final double[] cumulative;

    private Route(String name, List<double[]> latLons) {
        List<double[]> points = new ArrayList<>();
        for (double[] p : latLons) {
            if (points.isEmpty() || !Arrays.equals(points.get(points.size() - 1), p)) {
                points.add(p);
            }
        }
        if (points.size() < 2) {
            throw new IllegalArgumentException("A route needs at least two distinct points");
        }
        this.name = name;
        int n = points.size();
        lats = new double[n];
        lons = new double[n];
        cumulative = new double[n];
        for (int i = 0; i < n; i++) {
            lats[i] = points.get(i)[0];
            lons[i] = points.get(i)[1];
            if (i > 0) {
                cumulative[i] = cumulative[i - 1] + haversine(lats[i - 1], lons[i - 1], lats[i], lons[i]);
            }
        }
    }

    /** Builds a route from {@code [lat, lon]} pairs (note: latitude first, unlike GeoJSON). */
    public static Route of(String name, List<double[]> latLonPairs) {
        return new Route(name, latLonPairs);
    }

    /**
     * Reads a GeoJSON Feature, FeatureCollection or bare LineString geometry. The first LineString found is used;
     * its coordinates are {@code [lon, lat]} (any third value, altitude, is ignored). Does not close the stream.
     */
    public static Route fromGeoJson(InputStream in) {
        return fromGeoJson("route", in);
    }

    static Route fromGeoJson(String name, InputStream in) {
        JsonNode root;
        try {
            root = MAPPER.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read GeoJSON", e);
        }
        if (root == null) {
            throw new IllegalArgumentException("Empty GeoJSON");
        }
        JsonNode line = findLineString(root);
        if (line == null) {
            throw new IllegalArgumentException("GeoJSON contains no LineString geometry");
        }
        JsonNode properties = root.path("features").path(0).path("properties");
        if (properties.isMissingNode()) {
            properties = root.path("properties");
        }
        String routeName = properties.path("name").asText(name);
        List<double[]> points = new ArrayList<>();
        for (JsonNode coordinate : line.path("coordinates")) {
            if (!coordinate.isArray() || coordinate.size() < 2) {
                throw new IllegalArgumentException("Bad coordinate " + coordinate);
            }
            double lon = coordinate.get(0).asDouble();
            double lat = coordinate.get(1).asDouble();
            if (Math.abs(lat) > 90 || Math.abs(lon) > 180) {
                throw new IllegalArgumentException("Coordinate out of range " + coordinate);
            }
            points.add(new double[] {lat, lon});
        }
        return new Route(routeName, points);
    }

    private static JsonNode findLineString(JsonNode node) {
        String type = node.path("type").asText();
        switch (type) {
            case "LineString":
                return node;
            case "Feature":
                return node.hasNonNull("geometry") ? findLineString(node.get("geometry")) : null;
            case "FeatureCollection":
                for (JsonNode feature : node.path("features")) {
                    JsonNode found = findLineString(feature);
                    if (found != null) {
                        return found;
                    }
                }
                return null;
            case "GeometryCollection":
                for (JsonNode geometry : node.path("geometries")) {
                    JsonNode found = findLineString(geometry);
                    if (found != null) {
                        return found;
                    }
                }
                return null;
            default:
                return null;
        }
    }

    /** Loads {@code /routes/<name>.geojson} from the classpath, e.g. {@code classpath("harare-beitbridge")}. */
    public static Route classpath(String name) {
        String resource = "/routes/" + name + ".geojson";
        try (InputStream in = Route.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalArgumentException("No such route on the classpath: " + resource);
            }
            return fromGeoJson(name, in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A bundled route name (see {@link #BUNDLED}) or a path to a GeoJSON file. */
    public static Route resolve(String nameOrPath) {
        if (BUNDLED.contains(nameOrPath)) {
            return classpath(nameOrPath);
        }
        Path path = Path.of(nameOrPath);
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("Unknown route '" + nameOrPath + "': not a bundled route " + BUNDLED
                    + " and not a file");
        }
        try (InputStream in = Files.newInputStream(path)) {
            return fromGeoJson(path.getFileName().toString(), in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Names of the routes bundled under {@code /routes}. */
    public static final List<String> BUNDLED = List.of(
            "harare-beitbridge", "harare-mutare", "harare-chirundu", "harare-bulawayo", "bulawayo-victoria-falls");

    public String name() {
        return name;
    }

    public double lengthMeters() {
        return cumulative[cumulative.length - 1];
    }

    /** Number of vertices (after dropping consecutive duplicates). */
    public int size() {
        return lats.length;
    }

    /** Vertex {@code i} with the heading of the segment leaving it (the last vertex uses the incoming segment). */
    public Point vertex(int i) {
        int segment = Math.min(i, lats.length - 2);
        return new Point(lats[i], lons[i], bearing(segment));
    }

    /**
     * The point {@code distanceMeters} along the route, clamped to [0, length]. The heading is the initial bearing
     * of the segment the point lies on.
     */
    public Point at(double distanceMeters) {
        double length = lengthMeters();
        if (!(distanceMeters > 0)) { // also catches NaN
            return vertex(0);
        }
        if (distanceMeters >= length) {
            return vertex(lats.length - 1);
        }
        int index = Arrays.binarySearch(cumulative, distanceMeters);
        int segment = index >= 0 ? Math.min(index, lats.length - 2) : -index - 2;
        double segmentLength = cumulative[segment + 1] - cumulative[segment];
        double f = segmentLength == 0 ? 0 : (distanceMeters - cumulative[segment]) / segmentLength;
        double lat = lats[segment] + (lats[segment + 1] - lats[segment]) * f;
        double lon = lons[segment] + (lons[segment + 1] - lons[segment]) * f;
        return new Point(lat, lon, bearing(segment));
    }

    private double bearing(int segment) {
        return bearing(lats[segment], lons[segment], lats[segment + 1], lons[segment + 1]);
    }

    /** Great-circle distance in metres. */
    public static double haversine(double lat1, double lon1, double lat2, double lon2) {
        double phi1 = Math.toRadians(lat1);
        double phi2 = Math.toRadians(lat2);
        double dPhi = phi2 - phi1;
        double dLambda = Math.toRadians(lon2 - lon1);
        double h = Math.sin(dPhi / 2) * Math.sin(dPhi / 2)
                + Math.cos(phi1) * Math.cos(phi2) * Math.sin(dLambda / 2) * Math.sin(dLambda / 2);
        return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    /** Initial great-circle bearing from point 1 to point 2, degrees in [0, 360). */
    public static double bearing(double lat1, double lon1, double lat2, double lon2) {
        double phi1 = Math.toRadians(lat1);
        double phi2 = Math.toRadians(lat2);
        double dLambda = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dLambda) * Math.cos(phi2);
        double x = Math.cos(phi1) * Math.sin(phi2) - Math.sin(phi1) * Math.cos(phi2) * Math.cos(dLambda);
        double degrees = Math.toDegrees(Math.atan2(y, x));
        return (degrees + 360) % 360;
    }

    @Override
    public String toString() {
        return "Route[" + name + ", " + lats.length + " points, " + Math.round(lengthMeters() / 1000) + " km]";
    }
}
