package za.co.fourthpillar.fleet.vehicle;

public class VehicleNotFoundException extends RuntimeException {

    public VehicleNotFoundException(String id) {
        super("Vehicle not found: " + id);
    }
}

