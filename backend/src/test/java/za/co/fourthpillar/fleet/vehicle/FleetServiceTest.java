package za.co.fourthpillar.fleet.vehicle;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FleetServiceTest {

    private final FleetService service = new FleetService();

    @Test
    void filtersVehiclesByStatusAndSearchText() {
        var results = service.findVehicles("Thabo", VehicleStatus.ON_ROUTE);

        assertThat(results).singleElement()
                .extracting(VehicleSummary::id)
                .isEqualTo("FP-2847");
    }

    @Test
    void returnsDetailedOperationalContext() {
        var vehicle = service.findVehicle("fp-2847");

        assertThat(vehicle.vehicle().registration()).isEqualTo("YR 34 DF GP");
        assertThat(vehicle.stops()).hasSize(4);
        assertThat(vehicle.recentEvents()).isNotEmpty();
    }

    @Test
    void rejectsUnknownVehicleIds() {
        assertThatThrownBy(() -> service.findVehicle("missing"))
                .isInstanceOf(VehicleNotFoundException.class);
    }
}

