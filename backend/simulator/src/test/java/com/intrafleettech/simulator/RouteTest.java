package com.intrafleettech.simulator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class RouteTest {

    @Test
    void harareBeitbridgeHasPlausibleLengthAndEnds() {
        Route route = Route.classpath("harare-beitbridge");

        // About 580 km by road.
        assertThat(route.lengthMeters()).isBetween(570_000.0, 600_000.0);
        // Starts on a street in central Harare and ends on one in Beitbridge.
        Route.Point first = route.at(0);
        assertThat(Route.haversine(first.lat(), first.lon(), -17.8292, 31.0522)).isLessThan(200.0);
        Route.Point last = route.at(route.lengthMeters());
        assertThat(Route.haversine(last.lat(), last.lon(), -22.2167, 30.0000)).isLessThan(200.0);
        // Out of Harare the Masvingo road runs south-west; on the open road to Chivhu it runs south.
        assertThat(route.at(10_000).headingDeg()).isBetween(180.0, 250.0);
        assertThat(route.at(100_000).headingDeg()).isBetween(140.0, 220.0);
    }

    @ParameterizedTest
    @MethodSource("bundled")
    void bundledRoutesFollowTheRoad(String name) {
        Route route = Route.classpath(name);
        // A road has a vertex at every bend: hundreds of them, and never a sharp reversal.
        assertThat(route.size()).isGreaterThan(500);
        for (int i = 1; i < route.size() - 1; i++) {
            double turn = Math.abs((route.vertex(i).headingDeg() - route.vertex(i - 1).headingDeg() + 540) % 360 - 180);
            assertThat(turn).as("turn at vertex %d of %s", i, name).isLessThan(150.0);
        }
    }

    @Test
    void clampsAndInterpolates() {
        Route route = Route.classpath("harare-mutare");
        assertThat(route.at(-100)).isEqualTo(route.at(0));
        assertThat(route.at(route.lengthMeters() + 5_000)).isEqualTo(route.at(route.lengthMeters()));

        double d = 10_000;
        Route.Point p = route.at(d);
        Route.Point start = route.at(0);
        // Ten kilometres along a road that bends is a little less than ten as the crow flies.
        assertThat(Route.haversine(start.lat(), start.lon(), p.lat(), p.lon())).isBetween(8_000.0, d);
        // Harare to Marondera runs east-south-east.
        assertThat(p.headingDeg()).isBetween(110.0, 140.0);

        // Halfway along a segment lies halfway between its two ends.
        Route.Point a = route.vertex(0);
        Route.Point b = route.vertex(1);
        double segment = Route.haversine(a.lat(), a.lon(), b.lat(), b.lon());
        Route.Point half = route.at(segment / 2);
        assertThat(half.lat()).isCloseTo((a.lat() + b.lat()) / 2, within(1e-9));
        assertThat(half.lon()).isCloseTo((a.lon() + b.lon()) / 2, within(1e-9));
        assertThat(half.headingDeg()).isEqualTo(a.headingDeg());
    }

    static List<String> bundled() {
        return Route.BUNDLED;
    }

    @ParameterizedTest
    @MethodSource("bundled")
    void bundledRoutesLoadWithShortSegments(String name) {
        Route route = Route.classpath(name);
        assertThat(route.lengthMeters()).isBetween(150_000.0, 700_000.0);
        // The longest dead-straight stretch of road is under 10 km.
        for (int i = 1; i < route.size(); i++) {
            Route.Point a = route.vertex(i - 1);
            Route.Point b = route.vertex(i);
            assertThat(Route.haversine(a.lat(), a.lon(), b.lat(), b.lon())).isLessThanOrEqualTo(12_000.0);
        }
        assertThat(Route.resolve(name).lengthMeters()).isEqualTo(route.lengthMeters());
    }

    @Test
    void readsFeatureAndBareLineString() {
        String feature = """
                {"type":"Feature","properties":{},"geometry":{"type":"LineString",
                 "coordinates":[[31.0,-17.0],[31.0,-17.1],[31.1,-17.1]]}}""";
        Route route = Route.fromGeoJson(new ByteArrayInputStream(feature.getBytes(StandardCharsets.UTF_8)));
        assertThat(route.size()).isEqualTo(3);
        assertThat(route.at(0).headingDeg()).isCloseTo(180.0, within(0.01));
        assertThat(route.at(route.lengthMeters()).headingDeg()).isCloseTo(90.0, within(0.1));

        String bare = """
                {"type":"LineString","coordinates":[[31.0,-17.0,1500],[31.0,-17.0],[31.0,-17.1]]}""";
        Route line = Route.fromGeoJson(new ByteArrayInputStream(bare.getBytes(StandardCharsets.UTF_8)));
        assertThat(line.size()).isEqualTo(2); // consecutive duplicate dropped
        assertThat(line.lengthMeters()).isCloseTo(11_120, within(20.0));
    }

    @Test
    void rejectsGeoJsonWithoutLineString() {
        String point = """
                {"type":"Feature","geometry":{"type":"Point","coordinates":[31.0,-17.0]}}""";
        assertThatThrownBy(() -> Route.fromGeoJson(new ByteArrayInputStream(point.getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Route.classpath("nowhere")).isInstanceOf(IllegalArgumentException.class);
    }
}
