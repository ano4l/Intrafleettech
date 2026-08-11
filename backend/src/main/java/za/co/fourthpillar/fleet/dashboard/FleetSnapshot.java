package za.co.fourthpillar.fleet.dashboard;

public record FleetSnapshot(
        int totalVehicles,
        int activeVehicles,
        int inTransit,
        int attentionRequired,
        int utilizationPercent,
        int maintenanceDue
) {
}

