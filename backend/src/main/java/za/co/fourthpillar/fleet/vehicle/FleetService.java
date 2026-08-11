package za.co.fourthpillar.fleet.vehicle;

import org.springframework.stereotype.Service;
import za.co.fourthpillar.fleet.dashboard.FleetSnapshot;

import java.util.List;
import java.util.Locale;

@Service
public class FleetService {

    private final List<VehicleSummary> vehicles = List.of(
            new VehicleSummary("FP-2847", "YR 34 DF GP", "Volvo FH 540", VehicleStatus.ON_ROUTE,
                    "Thabo Mokoena", "Johannesburg → Durban", 74, 82, "14:35", "Just now"),
            new VehicleSummary("FP-1932", "JN 82 LK GP", "Mercedes-Benz Actros", VehicleStatus.IDLE,
                    "Naledi Khumalo", "Midrand depot", 91, 0, "—", "4 min ago"),
            new VehicleSummary("FP-4106", "ND 47 PW GP", "Scania R500", VehicleStatus.NEEDS_ATTENTION,
                    "Sipho Dlamini", "Pretoria → Polokwane", 32, 68, "16:10", "2 min ago"),
            new VehicleSummary("FP-3381", "CA 91 TZ GP", "MAN TGX", VehicleStatus.IN_SERVICE,
                    "Unassigned", "Jet Park workshop", 46, 0, "Tomorrow", "18 min ago"),
            new VehicleSummary("FP-5214", "KZN 228 L", "Isuzu F-Series", VehicleStatus.ON_ROUTE,
                    "Lerato Molefe", "Durban → Pietermaritzburg", 63, 54, "13:50", "1 min ago")
    );

    public FleetSnapshot snapshot() {
        return new FleetSnapshot(48, 42, 31, 3, 87, 6);
    }

    public List<VehicleSummary> findVehicles(String query, VehicleStatus status) {
        String normalizedQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        return vehicles.stream()
                .filter(vehicle -> status == null || vehicle.status() == status)
                .filter(vehicle -> normalizedQuery.isBlank()
                        || vehicle.id().toLowerCase(Locale.ROOT).contains(normalizedQuery)
                        || vehicle.registration().toLowerCase(Locale.ROOT).contains(normalizedQuery)
                        || vehicle.driver().toLowerCase(Locale.ROOT).contains(normalizedQuery))
                .toList();
    }

    public VehicleDetail findVehicle(String id) {
        VehicleSummary vehicle = vehicles.stream()
                .filter(candidate -> candidate.id().equalsIgnoreCase(id))
                .findFirst()
                .orElseThrow(() -> new VehicleNotFoundException(id));

        return new VehicleDetail(
                vehicle,
                "WMA06XZZ7KP142847",
                82,
                88,
                386_421.7,
                new VehicleDetail.Coordinates(-26.4751, 28.3606),
                List.of(
                        new VehicleDetail.RouteStop("City Deep depot", "07:10", "completed"),
                        new VehicleDetail.RouteStop("Heidelberg checkpoint", "08:42", "completed"),
                        new VehicleDetail.RouteStop("Harrismith fuel stop", "11:55", "active"),
                        new VehicleDetail.RouteStop("Durban distribution centre", "14:35", "upcoming")
                ),
                List.of(
                        new VehicleDetail.VehicleEvent("10:18", "Route progressing normally", "No delays detected on the N3 corridor.", "info"),
                        new VehicleDetail.VehicleEvent("09:44", "Harsh braking detected", "Single event near Villiers; driver score remains healthy.", "warning"),
                        new VehicleDetail.VehicleEvent("08:42", "Checkpoint completed", "Heidelberg geofence exited on schedule.", "success")
                )
        );
    }
}

