package com.intrafleettech.processing;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/** The geometry sites are tested with: pure numbers, no database. */
class ZoneTest {

    private static final double LAT = -17.80;
    private static final double LON = 31.05;
    private static final double M = 1 / Zone.M_PER_DEG;

    @Test
    void aCircleContainsWhatIsWithinItsRadius() {
        Zone depot = Zone.circle(1, LAT, LON, 200, 0, null);
        assertThat(depot.contains(LAT, LON)).isTrue();
        assertThat(depot.contains(LAT + 190 * M, LON)).isTrue();
        assertThat(depot.contains(LAT + 210 * M, LON)).isFalse();
        assertThat(depot.contains(LAT, LON + 190 * M / Math.cos(Math.toRadians(LAT)))).isTrue();
        assertThat(depot.contains(LAT, LON + 215 * M / Math.cos(Math.toRadians(LAT)))).isFalse();
    }

    @Test
    void aVehicleJustOutsideACircleIsNotClearOfIt() {
        Zone depot = Zone.circle(1, LAT, LON, 200, 0, null);
        assertThat(depot.clearOf(LAT + 215 * M, LON, 30)).as("15 m outside, margin 30 m").isFalse();
        assertThat(depot.clearOf(LAT + 240 * M, LON, 30)).as("40 m outside").isTrue();
        assertThat(depot.clearOf(LAT, LON, 30)).isFalse();
    }

    /** A yard shaped like an L: the notch is outside although it is inside the box around the shape. */
    @Test
    void aPolygonContainsItsInsideOnly() {
        double s = 100 * M;
        Zone yard = Zone.polygon(2, new double[]{
                LAT, LON, LAT, LON + 2 * s, LAT + s, LON + 2 * s, LAT + s, LON + s, LAT + 2 * s, LON + s, LAT + 2 * s, LON
        }, 0, null);
        assertThat(yard.contains(LAT + 0.5 * s, LON + 0.5 * s)).isTrue();
        assertThat(yard.contains(LAT + 0.5 * s, LON + 1.5 * s)).isTrue();
        assertThat(yard.contains(LAT + 1.5 * s, LON + 0.5 * s)).isTrue();
        assertThat(yard.contains(LAT + 1.5 * s, LON + 1.5 * s)).as("the notch").isFalse();
        assertThat(yard.contains(LAT - 0.1 * s, LON + 0.5 * s)).isFalse();
        assertThat(yard.contains(LAT + 3 * s, LON + 3 * s)).as("outside the box").isFalse();
    }

    @Test
    void clearOfAPolygonMeansFurtherFromEveryEdgeThanTheMargin() {
        double s = 100 * M;
        Zone yard = Zone.polygon(2, new double[]{LAT, LON, LAT, LON + s, LAT + s, LON + s, LAT + s, LON}, 0, null);
        assertThat(yard.clearOf(LAT + 0.5 * s, LON + 0.5 * s, 30)).as("inside").isFalse();
        assertThat(yard.clearOf(LAT - 20 * M, LON + 0.5 * s, 30)).as("20 m south of the south edge").isFalse();
        assertThat(yard.clearOf(LAT - 45 * M, LON + 0.5 * s, 30)).as("45 m south").isTrue();
        // Past a corner the nearest point is the corner itself.
        assertThat(yard.clearOf(LAT - 20 * M, LON - 20 * M, 30)).as("28 m from the corner").isFalse();
        assertThat(yard.clearOf(LAT - 30 * M, LON - 30 * M, 30)).as("42 m from the corner").isTrue();
    }

    @Test
    void areaIsInSquareMetres() {
        double s = 100 * M;
        Zone square = Zone.polygon(2, new double[]{LAT, LON, LAT, LON + s / Math.cos(Math.toRadians(LAT)), LAT + s,
                LON + s / Math.cos(Math.toRadians(LAT)), LAT + s, LON}, 0, null);
        assertThat(square.areaM2()).isCloseTo(10_000, within(50.0));
        assertThat(Zone.circle(1, LAT, LON, 100, 0, null).areaM2()).isCloseTo(31_416, within(1.0));
    }

    @Test
    void aSiteIsInForceFromItsStartUntilItIsRemoved() {
        Zone site = Zone.circle(1, LAT, LON, 100, 1_000, 5_000L);
        assertThat(site.activeAt(999)).isFalse();
        assertThat(site.activeAt(1_000)).isTrue();
        assertThat(site.activeAt(4_999)).isTrue();
        assertThat(site.activeAt(5_000)).isFalse();
        assertThat(Zone.circle(1, LAT, LON, 100, 1_000, null).activeAt(Long.MAX_VALUE - 1)).isTrue();
    }

    @Test
    void aPolygonNeedsThreeCorners() {
        assertThatThrownBy(() -> Zone.polygon(1, new double[]{LAT, LON, LAT, LON + 0.001}, 0, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
