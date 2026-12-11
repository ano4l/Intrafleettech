package com.intrafleettech.support;

import com.intrafleettech.gateway.TraccarClient;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Full application against a real database, with Traccar's REST API mocked. Background jobs (the tailer, the
 * gateway sync, processing) are off; tests call them directly when needed.
 */
@SpringBootTest(properties = {
        "ift.ingest.tailer.enabled=false",
        "ift.gateway.sync-enabled=false",
        "ift.processing.enabled=false",
        "ift.commands.dispatch-enabled=false",
        "ift.alerts.enabled=false",
        "ift.reports.rollup-enabled=false",
        // Alerts are matched by hand; scenario data is "yesterday", which the default age limit would call old news.
        "ift.notify.enabled=false",
        "ift.notify.max-age=3d",
        // A live stream looks for changes five times a second and ends after two seconds, so a test can read one whole.
        "ift.stream.interval=200ms",
        "ift.stream.max-duration=2s",
        "ift.auth.login-attempts-per-minute=100000"
})
@AutoConfigureMockMvc
public abstract class IntegrationTest extends ApiTestSupport {

    @MockitoBean
    protected TraccarClient traccar;

    @BeforeEach
    void traccarDefaults() {
        when(traccar.ensureRegistered(anyString(), anyString())).thenReturn(4242L);
    }
}
