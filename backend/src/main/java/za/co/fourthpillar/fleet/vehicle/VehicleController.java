package za.co.fourthpillar.fleet.vehicle;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/vehicles")
public class VehicleController {

    private final FleetService fleetService;

    public VehicleController(FleetService fleetService) {
        this.fleetService = fleetService;
    }

    @GetMapping
    public List<VehicleSummary> vehicles(
            @RequestParam(required = false) String query,
            @RequestParam(required = false) VehicleStatus status
    ) {
        return fleetService.findVehicles(query, status);
    }

    @GetMapping("/{id}")
    public VehicleDetail vehicle(@PathVariable String id) {
        return fleetService.findVehicle(id);
    }

    @ExceptionHandler(VehicleNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Map<String, String> notFound(VehicleNotFoundException exception) {
        return Map.of("message", exception.getMessage());
    }
}

