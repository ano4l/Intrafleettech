package za.co.fourthpillar.fleet.dashboard;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import za.co.fourthpillar.fleet.vehicle.FleetService;

@RestController
@RequestMapping("/api/v1/fleet")
public class DashboardController {

    private final FleetService fleetService;

    public DashboardController(FleetService fleetService) {
        this.fleetService = fleetService;
    }

    @GetMapping("/summary")
    public FleetSnapshot summary() {
        return fleetService.snapshot();
    }
}

