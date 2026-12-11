package com.intrafleettech.geofence;

import com.intrafleettech.geofence.GeofenceController.Geofence;
import com.intrafleettech.geofence.GeofenceController.Geofences;
import com.intrafleettech.processing.Zone;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Names places by the client's own sites: where a trip started and ended, where an overspeed happened. Names are
 * looked up when a list is read, so renaming or adding a site shows on past trips at once and nothing is stored.
 * There is no street-address lookup: that needs an outside service.
 */
@Service
public class Places {

    /** The current client's sites, smallest first, so the most exact of two overlapping sites names the place. */
    public static final class Resolver {

        private record Named(String name, Zone zone) {
        }

        private final List<Named> sites = new ArrayList<>();

        private Resolver(List<Geofence> geofences) {
            for (Geofence site : geofences) {
                Zone zone;
                if ("CIRCLE".equals(site.shape())) {
                    zone = Zone.circle(site.id(), site.centerLat(), site.centerLon(), site.radiusM(), 0, null);
                } else {
                    double[] ring = new double[site.points().size() * 2];
                    for (int i = 0; i < site.points().size(); i++) {
                        ring[2 * i] = site.points().get(i).get(0);
                        ring[2 * i + 1] = site.points().get(i).get(1);
                    }
                    zone = Zone.polygon(site.id(), ring, 0, null);
                }
                sites.add(new Named(site.name(), zone));
            }
            sites.sort(Comparator.comparingDouble(named -> named.zone().areaM2()));
        }

        /** The site the point is in, or null when it is in none (or the point is unknown). */
        public String at(Double lat, Double lon) {
            if (lat == null || lon == null) {
                return null;
            }
            for (Named site : sites) {
                if (site.zone().contains(lat, lon)) {
                    return site.name();
                }
            }
            return null;
        }

        public boolean isEmpty() {
            return sites.isEmpty();
        }
    }

    private final Geofences geofences;

    public Places(Geofences geofences) {
        this.geofences = geofences;
    }

    /** One query for the client's sites; use the result for every row of a list. */
    @Transactional(readOnly = true)
    public Resolver current() {
        return new Resolver(geofences.list());
    }
}
