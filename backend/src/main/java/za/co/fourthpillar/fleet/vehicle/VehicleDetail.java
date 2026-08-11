package za.co.fourthpillar.fleet.vehicle;

import java.util.List;

public record VehicleDetail(
        VehicleSummary vehicle,
        String vin,
        int speedKph,
        int engineTemperatureCelsius,
        double odometerKilometres,
        Coordinates position,
        List<RouteStop> stops,
        List<VehicleEvent> recentEvents
) {
    public record Coordinates(double latitude, double longitude) {
    }

    public record RouteStop(String name, String time, String state) {
    }

    public record VehicleEvent(String time, String title, String detail, String severity) {
    }
}

