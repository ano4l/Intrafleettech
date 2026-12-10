package com.intrafleettech.fleet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intrafleettech.api.ApiException;
import com.intrafleettech.config.DataSourceConfig.TenantDb;
import com.intrafleettech.tenancy.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Engine readings of a vehicle (progress.md P3-6). Every reading is optional: what a vehicle delivers depends on
 * its make, its wiring and the tracker model, so each reading is reported with its value and source, or as not
 * available. Nothing is derived here (no fuel analytics in the pilot).
 */
@RestController
@RequestMapping("/api/v1/vehicles/{vehicleId}/telemetry")
public class EngineDataController {

    private final EngineData engineData;

    public EngineDataController(EngineData engineData) {
        this.engineData = engineData;
    }

    /**
     * @param source which of the tracker's readings supplied the value (its semantic key); null when not available
     * @param seenAt when the tracker last delivered that reading (refreshed at most every ten minutes)
     */
    public record Reading(String name, String unit, boolean available, Object value, String source,
                          OffsetDateTime seenAt) {
    }

    /**
     * @param deviceId   the tracker fitted now; null when the vehicle has none
     * @param recordTime time of the tracker's newest record
     */
    public record Telemetry(long vehicleId, Long deviceId, String model, OffsetDateTime recordTime,
                            List<Reading> readings) {
    }

    @GetMapping
    public Telemetry get(@PathVariable long vehicleId) {
        return engineData.forVehicle(vehicleId);
    }

    @Service
    @Transactional(readOnly = true)
    public static class EngineData {

        /** A reading and the tracker readings that can supply it, most trusted first. */
        private record Definition(String name, String unit, List<String> sources) {
        }

        private static final List<Definition> DEFINITIONS = List.of(
                // Engine mileage from the vehicle (AVL 87), else counted by the tracker (105), else its GPS odometer (16).
                new Definition("mileage", "m", List.of("can_mileage_m", "can_mileage_counted_m", "odometer_m")),
                new Definition("engineTime", "min", List.of("can_engine_minutes", "can_engine_minutes_counted")),
                new Definition("fuelLevel", "l", List.of("can_fuel_level_l")),
                new Definition("fuelLevelPercent", "%", List.of("can_fuel_level_pct")),
                new Definition("fuelUsed", "l", List.of("can_fuel_used_l", "can_fuel_used_counted_l")),
                new Definition("fuelRate", "l/h", List.of("can_fuel_rate_lph")),
                new Definition("engineSpeed", "rpm", List.of("can_rpm")),
                new Definition("vehicleSpeed", "km/h", List.of("can_speed_kmh")),
                new Definition("acceleratorPedal", "%", List.of("can_pedal_pct")),
                new Definition("coolantTemperature", "C", List.of("can_coolant_c")),
                new Definition("supplyVoltage", "mV", List.of("ext_voltage_mv")));

        private record Fitted(long deviceId, String model) {
        }

        private record Seen(String semanticKey, OffsetDateTime lastSeen, String sampleValue) {
        }

        private record Live(OffsetDateTime deviceTime, String readings) {
        }

        private final TenantDb db;
        private final ObjectMapper json;

        public EngineData(TenantDb db, ObjectMapper json) {
            this.db = db;
            this.json = json;
        }

        public Telemetry forVehicle(long vehicleId) {
            long tenant = TenantContext.requireTenantId();
            boolean exists = db.jdbc().sql("SELECT EXISTS (SELECT 1 FROM vehicle WHERE tenant_id = :t AND id = :v)")
                    .param("t", tenant).param("v", vehicleId).query(Boolean.class).single();
            if (!exists) {
                throw ApiException.notFound("Vehicle");
            }
            Fitted fitted = db.jdbc().sql("""
                            SELECT id AS device_id, model FROM device
                            WHERE tenant_id = :t AND vehicle_id = :v AND status <> 'RETIRED'""")
                    .param("t", tenant).param("v", vehicleId).query(Fitted.class).optional().orElse(null);
            Map<String, Seen> seen = new HashMap<>();
            Live live = null;
            if (fitted != null) {
                db.jdbc().sql("""
                                SELECT semantic_key, last_seen, sample_value::text AS sample_value FROM device_io_seen
                                WHERE tenant_id = :t AND device_id = :d""")
                        .param("t", tenant).param("d", fitted.deviceId()).query(Seen.class).list()
                        .forEach(row -> seen.put(row.semanticKey(), row));
                live = db.jdbc().sql("""
                                SELECT device_time, readings::text AS readings FROM device_latest
                                WHERE tenant_id = :t AND device_id = :d""")
                        .param("t", tenant).param("d", fitted.deviceId()).query(Live.class).optional().orElse(null);
            }
            JsonNode latest = tree(live == null ? null : live.readings());
            List<Reading> readings = new ArrayList<>();
            for (Definition definition : DEFINITIONS) {
                Reading reading = new Reading(definition.name(), definition.unit(), false, null, null, null);
                for (String source : definition.sources()) {
                    Seen row = seen.get(source);
                    if (row == null) {
                        continue;
                    }
                    // The live row has the newest value; the seen-list has a sample at most ten minutes old.
                    JsonNode value = latest.has(source) ? latest.get(source) : tree(row.sampleValue());
                    reading = new Reading(definition.name(), definition.unit(), true, plain(value), source, row.lastSeen());
                    break;
                }
                readings.add(reading);
            }
            return new Telemetry(vehicleId, fitted == null ? null : fitted.deviceId(), fitted == null ? null : fitted.model(),
                    live == null ? null : live.deviceTime(), readings);
        }

        private JsonNode tree(String text) {
            try {
                return text == null ? json.createObjectNode() : json.readTree(text);
            } catch (Exception e) {
                return json.createObjectNode();
            }
        }

        private static Object plain(JsonNode value) {
            if (value == null || value.isNull() || value.isMissingNode()) {
                return null;
            }
            return value.isNumber() ? value.numberValue() : value.isBoolean() ? (Object) value.asBoolean() : value.asText();
        }
    }
}
