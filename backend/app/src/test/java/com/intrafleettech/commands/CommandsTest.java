package com.intrafleettech.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intrafleettech.gateway.TraccarClient;
import com.intrafleettech.ingest.TraccarForwardController;
import com.intrafleettech.support.IntegrationTest;
import com.intrafleettech.support.TestDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Commands to trackers (P5-5) with the gateway mocked: queueing, expiry, one in flight per tracker, matching replies,
 * and who may send what. The real path through Traccar to a tracker is in TraccarGatewayTest.
 */
class CommandsTest extends IntegrationTest {

    private static final long TRACCAR_ID = 4242L; // what the mocked gateway returns on activation

    @Autowired
    private CommandService commands;

    private record Tracker(long id, String imei, String staff) {
    }

    private Tracker activeTracker() throws Exception {
        String staff = platformToken();
        String imei = newImei();
        long id = body(perform(post("/api/v1/platform/devices"), staff, Map.of("imei", imei, "model", "FMC150"))).get("id").asLong();
        body(perform(post("/api/v1/platform/devices/" + id + "/activate"), staff));
        return new Tracker(id, imei, staff);
    }

    private String path(Tracker tracker) {
        return "/api/v1/platform/devices/" + tracker.id() + "/commands";
    }

    private JsonNode send(Tracker tracker, String command) throws Exception {
        return body(perform(post(path(tracker)), tracker.staff(), Map.of("command", command)));
    }

    private JsonNode command(Tracker tracker, long id) throws Exception {
        for (JsonNode command : body(perform(get(path(tracker)), tracker.staff())).get("commands")) {
            if (command.get("id").asLong() == id) {
                return command;
            }
        }
        throw new AssertionError("command " + id + " is not in the tracker's list");
    }

    /** What Traccar forwards when a tracker answers a command: a "position" with a result and the last known place. */
    private int forwardReply(Tracker tracker, String text, Instant receivedAt) throws Exception {
        ObjectNode payload = json.createObjectNode();
        ObjectNode position = payload.putObject("position");
        position.put("id", 0);
        position.put("deviceTime", receivedAt.toString());
        position.put("serverTime", receivedAt.toString());
        position.put("fixTime", receivedAt.minusSeconds(600).toString());
        position.put("outdated", true);
        position.put("valid", true);
        position.put("latitude", -17.8292);
        position.put("longitude", 31.0522);
        position.put("speed", 43.2);
        position.putObject("attributes").put("result", text);
        payload.putObject("device").put("uniqueId", tracker.imei());
        return status(mvc.perform(post(TraccarForwardController.PATH).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(payload))
                .header(TraccarForwardController.SECRET_HEADER, TestDatabase.INGEST_SECRET)).andReturn());
    }

    private void online() {
        when(traccar.connectionStatus(TRACCAR_ID)).thenReturn("online");
        when(traccar.sendCommand(anyLong(), anyString())).thenReturn(TraccarClient.Delivery.SENT);
    }

    private long positions(Tracker tracker) {
        return systemDb.jdbc().sql("SELECT count(*) FROM position WHERE device_id = :d").param("d", tracker.id())
                .query(Long.class).single();
    }

    @Test
    void aConnectedTrackerGetsTheCommandAndItsReplyIsStoredOnce() throws Exception {
        Tracker tracker = activeTracker();
        online();

        JsonNode first = send(tracker, "  GetVer ");
        assertThat(first.get("status").asText()).isEqualTo("SENT");
        assertThat(first.get("command").asText()).isEqualTo("getver");
        assertThat(first.get("sentBy").asText()).isEqualTo(TestDatabase.ADMIN_EMAIL);
        verify(traccar).sendCommand(TRACCAR_ID, "getver");

        // The tracker never answers the first one: after the reply time it is given up and the next may go.
        systemDb.jdbc().sql("UPDATE command_log SET sent_at = now() - interval '2 minutes' WHERE id = :id")
                .param("id", first.get("id").asLong()).update();
        JsonNode second = send(tracker, "getinfo");
        assertThat(second.get("status").asText()).isEqualTo("SENT");
        assertThat(command(tracker, first.get("id").asLong()).get("status").asText()).isEqualTo("NO_REPLY");

        Instant received = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS); // Traccar's precision
        assertThat(forwardReply(tracker, "INI:2026/12/10 18:42 RTC:2026/12/10 18:43 RST:1 ERR:0 SR:0\r\n", received)).isEqualTo(200);
        JsonNode answered = command(tracker, second.get("id").asLong());
        assertThat(answered.get("status").asText()).isEqualTo("ANSWERED");
        assertThat(answered.get("response").asText()).isEqualTo("INI:2026/12/10 18:42 RTC:2026/12/10 18:43 RST:1 ERR:0 SR:0");
        assertThat(Instant.parse(answered.get("respondedAt").asText())).isEqualTo(received);
        // A reply is not a position: stored as one it would put the vehicle at an old place at a new time.
        assertThat(positions(tracker)).isZero();

        // The same reply read again (the tailer after the forwarder) must not be taken for the first command's answer.
        assertThat(forwardReply(tracker, "INI:2026/12/10 18:42 RTC:2026/12/10 18:43 RST:1 ERR:0 SR:0\r\n", received)).isEqualTo(200);
        assertThat(commands.recordReply(tracker.imei(), "INI:2026/12/10 18:42 RTC:2026/12/10 18:43 RST:1 ERR:0 SR:0", received)).isFalse();
        assertThat(command(tracker, first.get("id").asLong()).get("status").asText()).isEqualTo("NO_REPLY");

        // A late answer to the first command (a different reply, later) is still stored against it.
        assertThat(forwardReply(tracker, "Ver:03.28.07_00 GPS:AXN_5.1.9", received.plusSeconds(3))).isEqualTo(200);
        JsonNode late = command(tracker, first.get("id").asLong());
        assertThat(late.get("status").asText()).isEqualTo("ANSWERED");
        assertThat(late.get("response").asText()).startsWith("Ver:03.28.07");

        // A reply nobody asked for is dropped quietly.
        assertThat(forwardReply(tracker, "unsolicited", received.plusSeconds(9))).isEqualTo(200);
        assertThat(positions(tracker)).isZero();
    }

    @Test
    void aCommandWaitsForItsTrackerToConnectAndExpiresIfItNeverDoes() throws Exception {
        Tracker tracker = activeTracker();
        when(traccar.connectionStatus(TRACCAR_ID)).thenReturn("offline");

        // Command texts no other test uses: dispatchDue serves every tracker in the shared test database.
        JsonNode first = send(tracker, "getparam 11111");
        assertThat(first.get("status").asText()).isEqualTo("QUEUED");
        assertThat(first.get("note").asText()).contains("not connected");
        JsonNode second = body(perform(post(path(tracker)), tracker.staff(), Map.of("command", "getparam 22222", "expiresInMinutes", 5)));
        assertThat(second.get("status").asText()).isEqualTo("QUEUED");
        verify(traccar, never()).sendCommand(anyLong(), anyString());
        assertThat(body(perform(get(path(tracker)), tracker.staff())).get("connection").asText()).isEqualTo("offline");

        // Traccar has had no data for a while ("unknown") and the connection turns out to be closed.
        when(traccar.connectionStatus(TRACCAR_ID)).thenReturn("unknown");
        when(traccar.sendCommand(anyLong(), anyString())).thenReturn(TraccarClient.Delivery.NOT_CONNECTED);
        commands.dispatchDue();
        assertThat(command(tracker, first.get("id").asLong()).get("status").asText()).isEqualTo("QUEUED");
        assertThat(command(tracker, first.get("id").asLong()).get("sentAt").isNull()).isTrue();

        // The gateway is down: nothing is lost.
        when(traccar.connectionStatus(TRACCAR_ID)).thenThrow(new TraccarClient.TraccarException("Traccar unreachable", null));
        commands.dispatchDue();
        assertThat(command(tracker, first.get("id").asLong()).get("status").asText()).isEqualTo("QUEUED");
        assertThat(command(tracker, first.get("id").asLong()).get("note").asText()).contains("gateway");

        // The tracker connects: the oldest goes out, and only that one, until it is answered.
        org.mockito.Mockito.reset(traccar);
        online();
        commands.dispatchDue();
        commands.dispatchDue();
        assertThat(command(tracker, first.get("id").asLong()).get("status").asText()).isEqualTo("SENT");
        assertThat(command(tracker, second.get("id").asLong()).get("status").asText()).isEqualTo("QUEUED");
        verify(traccar, times(1)).sendCommand(TRACCAR_ID, "getparam 11111");
        verify(traccar, never()).sendCommand(TRACCAR_ID, "getparam 22222");

        // The second one runs out of time while waiting.
        systemDb.jdbc().sql("UPDATE command_log SET expires_at = now() - interval '1 second' WHERE id = :id")
                .param("id", second.get("id").asLong()).update();
        commands.dispatchDue();
        JsonNode expired = command(tracker, second.get("id").asLong());
        assertThat(expired.get("status").asText()).isEqualTo("EXPIRED");
        verify(traccar, never()).sendCommand(TRACCAR_ID, "getparam 22222");

        // Once the first is answered there is nothing left to send.
        assertThat(forwardReply(tracker, "OK", Instant.now())).isEqualTo(200);
        commands.dispatchDue();
        assertThat(command(tracker, first.get("id").asLong()).get("status").asText()).isEqualTo("ANSWERED");
        verify(traccar, times(1)).sendCommand(TRACCAR_ID, "getparam 11111");
        verify(traccar, never()).sendCommand(TRACCAR_ID, "getparam 22222");
    }

    @Test
    void aWaitingCommandCanBeCancelledAndARetiredTrackerGetsNone() throws Exception {
        Tracker tracker = activeTracker();
        Tracker other = activeTracker();
        when(traccar.connectionStatus(TRACCAR_ID)).thenReturn("offline");

        long first = send(tracker, "getinfo").get("id").asLong();
        long second = send(tracker, "getparam 33333").get("id").asLong();
        // Not through another tracker's address.
        assertThat(status(perform(delete(path(other) + "/" + first), tracker.staff()))).isEqualTo(404);
        JsonNode cancelled = body(perform(delete(path(tracker) + "/" + first), tracker.staff()));
        assertThat(cancelled.get("status").asText()).isEqualTo("CANCELLED");
        assertThat(cancelled.get("note").asText()).contains(TestDatabase.ADMIN_EMAIL);
        assertThat(status(perform(delete(path(tracker) + "/" + first), tracker.staff()))).isEqualTo(409);
        assertThat(status(perform(delete(path(tracker) + "/999999999"), tracker.staff()))).isEqualTo(404);

        // Retired with a command still waiting: it is withdrawn, never sent, and no new one is accepted.
        body(perform(post("/api/v1/platform/devices/" + tracker.id() + "/retire"), tracker.staff()));
        online();
        commands.dispatchDue();
        assertThat(command(tracker, second).get("status").asText()).isEqualTo("CANCELLED");
        assertThat(command(tracker, second).get("note").asText()).contains("no longer active");
        verify(traccar, never()).sendCommand(TRACCAR_ID, "getparam 33333");
        assertThat(status(perform(post(path(tracker)), tracker.staff(), Map.of("command", "getinfo")))).isEqualTo(409);
        assertThat(body(perform(get(path(tracker)), tracker.staff())).get("connection").asText()).isEqualTo("unavailable");

        // A tracker still in stock (never activated) cannot connect, so it takes no commands either.
        long stock = body(perform(post("/api/v1/platform/devices"), tracker.staff(), Map.of("imei", newImei(), "model", "FMC920"))).get("id").asLong();
        assertThat(status(perform(post("/api/v1/platform/devices/" + stock + "/commands"), tracker.staff(), Map.of("command", "getinfo")))).isEqualTo(409);
        assertThat(status(perform(get("/api/v1/platform/devices/999999999/commands"), tracker.staff()))).isEqualTo(404);
        assertThat(status(perform(post("/api/v1/platform/devices/999999999/commands"), tracker.staff(), Map.of("command", "getinfo")))).isEqualTo(404);
    }

    @Test
    void onlyStaffSendCommandsAndOnlyTheAllowedOnes() throws Exception {
        Tracker tracker = activeTracker();
        when(traccar.connectionStatus(TRACCAR_ID)).thenReturn("offline");

        // Nothing that switches an output or controls the vehicle; nothing Traccar would send as raw bytes.
        for (String refused : new String[]{"setdigout 1", "lvcanblockengine", "deleterecords", "cpureset", "deadbeef",
                "getparam", "setparam", "setparam 10005", "getinfo\r\nsetdigout 1", "getïnfo"}) {
            var result = perform(post(path(tracker)), tracker.staff(), Map.of("command", refused));
            assertThat(status(result)).as(refused).isEqualTo(400);
        }
        // The tracker's own connection settings only with a confirmation.
        var unconfirmed = perform(post(path(tracker)), tracker.staff(), Map.of("command", "setparam 10005:120;2004:tracker.example.org"));
        assertThat(status(unconfirmed)).isEqualTo(400);
        assertThat(unconfirmed.getResponse().getContentAsString()).contains("2004");
        assertThat(status(perform(post(path(tracker)), tracker.staff(),
                Map.of("command", "setparam 2004:tracker.example.org", "confirmConnectionChange", true)))).isEqualTo(201);
        assertThat(status(perform(post(path(tracker)), tracker.staff(), Map.of("command", "setparam 10005:120;10055:60")))).isEqualTo(201);
        assertThat(status(perform(post(path(tracker)), tracker.staff(), Map.of("command", "getparam 2004;2005")))).isEqualTo(201);
        assertThat(status(perform(post(path(tracker)), tracker.staff(), Map.of("command", "getinfo", "expiresInMinutes", 0)))).isEqualTo(400);
        assertThat(status(perform(post(path(tracker)), tracker.staff(), Map.of("command", "getinfo", "expiresInMinutes", 100000)))).isEqualTo(400);
        JsonNode list = body(perform(get(path(tracker)), tracker.staff()));
        assertThat(list.get("commands")).hasSize(3);
        assertThat(list.get("allowed").toString()).contains("getinfo").doesNotContain("setdigout");

        // A client, whatever the role, has no part in this: not even for a tracker fitted to its own vehicle.
        TenantFixture client = newTenant("Commands");
        for (String token : new String[]{client.adminToken(), newUserToken(client, "DISPATCHER"), newUserToken(client, "VIEWER")}) {
            assertThat(status(perform(get(path(tracker)), token))).isEqualTo(403);
            assertThat(status(perform(post(path(tracker)), token, Map.of("command", "getinfo")))).isEqualTo(403);
            assertThat(status(perform(delete(path(tracker) + "/1"), token))).isEqualTo(403);
        }
        assertThat(status(perform(get(path(tracker)), null))).isEqualTo(401);

        // No more than the limit may wait for one tracker.
        for (int i = 3; i < 20; i++) {
            assertThat(status(perform(post(path(tracker)), tracker.staff(), Map.of("command", "getinfo")))).isEqualTo(201);
        }
        assertThat(status(perform(post(path(tracker)), tracker.staff(), Map.of("command", "getinfo")))).isEqualTo(409);
    }
}
