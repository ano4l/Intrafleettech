package za.co.fourthpillar.fleet.vehicle;

public record VehicleSummary(
        String id,
        String registration,
        String description,
        VehicleStatus status,
        String driver,
        String route,
        int fuelPercent,
        int loadPercent,
        String eta,
        String lastUpdated
) {
}

