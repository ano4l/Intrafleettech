package com.intrafleettech.platform;

import com.intrafleettech.api.ApiException;
import com.intrafleettech.auth.CurrentUser;
import com.intrafleettech.commands.CommandPolicy;
import com.intrafleettech.commands.CommandService;
import com.intrafleettech.config.DataSourceConfig.SystemDb;
import com.intrafleettech.gateway.TraccarClient;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;

/**
 * Intrafleettech staff: text commands to a tracker and what it answered (progress.md P5-5). Reading commands and
 * configuration only; nothing here can switch an output or control a vehicle.
 */
@RestController
@RequestMapping("/api/v1/platform/devices/{deviceId}/commands")
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
public class PlatformCommandController {

    private final CommandService commands;
    private final SystemDb db;
    private final TraccarClient traccar;

    public PlatformCommandController(CommandService commands, SystemDb db, TraccarClient traccar) {
        this.commands = commands;
        this.db = db;
        this.traccar = traccar;
    }

    /**
     * @param expiresInMinutes        how long the command may wait for the tracker to connect; default one hour
     * @param confirmConnectionChange needed for a setparam that changes the tracker's network or server settings
     */
    public record SendRequest(
            @NotBlank @Size(max = CommandPolicy.MAX_LENGTH) String command,
            @Min(1) @Max(1440) Integer expiresInMinutes,
            Boolean confirmConnectionChange
    ) {
    }

    /**
     * @param connection the gateway's view of the tracker's connection: online, offline, unknown (no data for a
     *                   while; the connection may still be open), or unavailable (not active, or the gateway did
     *                   not answer)
     * @param allowed    the command words that may be sent
     */
    public record CommandList(String connection, List<String> allowed, List<CommandService.Command> commands) {
    }

    @GetMapping
    public CommandList list(@PathVariable long deviceId) {
        Long traccarDevice = db.jdbc().sql("SELECT traccar_device_id FROM device WHERE id = :d AND status = 'ACTIVE'")
                .param("d", deviceId).query(Long.class).optional().orElse(null);
        if (traccarDevice == null && db.jdbc().sql("SELECT count(*) FROM device WHERE id = :d").param("d", deviceId)
                .query(Long.class).single() == 0) {
            throw ApiException.notFound("Device");
        }
        String connection = "unavailable";
        if (traccarDevice != null) {
            try {
                connection = traccar.connectionStatus(traccarDevice);
            } catch (TraccarClient.TraccarException e) {
                connection = "unavailable";
            }
        }
        return new CommandList(connection, commands.allowedWords(), commands.list(deviceId, 50));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CommandService.Command send(@PathVariable long deviceId, @Valid @RequestBody SendRequest request) {
        try {
            return commands.queue(deviceId, CurrentUser.get().userId(), request.command(),
                    Boolean.TRUE.equals(request.confirmConnectionChange()),
                    request.expiresInMinutes() == null ? null : Duration.ofMinutes(request.expiresInMinutes()));
        } catch (CommandPolicy.Refused e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    @DeleteMapping("/{commandId}")
    public CommandService.Command cancel(@PathVariable long deviceId, @PathVariable long commandId) {
        return commands.cancel(deviceId, commandId, CurrentUser.get().email());
    }
}
