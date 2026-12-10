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

        assertThat(route.lengthMeters()).isBetween(500_000.0, 700_000.0);
        Route.Point first = route.at(0);
        assertThat(first.lat()).isCloseTo(-17.8292, within(1e-9));
        assertThat(first.lon()).isCloseTo(31.0522, within(1e-9));
        Route.Point last = route.at(route.lengthMeters());
        assertThat(last.lat()).isCloseTo(-22.2167, within(1e-9));
        assertThat(last.lon()).isCloseTo(30.0000, within(1e-9));
        // Harare to Chivhu runs roughly south.
        assertThat(first.headingDeg()).isBetween(160.0, 200.0);
        // Rutenga to Beitbridge runs south-west.
        assertThat(last.headingDeg()).isBetween(200.0, 250.0);
    }

    @Test
    void clampsAndInterpolates() {
        Route route = Route.classpath("harare-mutare");
        assertThat(route.at(-100)).isEqualTo(route.at(0));
        assertThat(route.at(route.lengthMeters() + 5_000)).isEqualTo(route.at(route.lengthMeters()));

        double d = 10_000;
        Route.Point p = route.at(d);
        Route.Point start = route.at(0);
        assertThat(Route.haversine(start.lat(), start.lon(), p.lat(), p.lon())).isCloseTo(d, within(50.0));
        // Harare to Marondera runs east-south-east.
        assertThat(p.headingDeg()).isBetween(110.0, 140.0);
    }

    static List<String> bundled() {
        return Route.BUNDLED;
    }

    @ParameterizedTest
    @MethodSource("bundled")
    void bundledRoutesLoadWithShortSegments(String name) {
        Route route = Route.classpath(name);
        assertThat(route.size()).isGreaterThan(3);
        assertThat(route.lengthMeters()).isBetween(150_000.0, 700_000.0);
        for (int i = 1; i < route.size(); i++) {
            Route.Point a = route.vertex(i - 1);
            Route.Point b = route.vertex(i);
            assertThat(Route.haversine(a.lat(), a.lon(), b.lat(), b.lon())).isLessThanOrEqualTo(40_000.0);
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
