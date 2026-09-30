package net.bigtangle.server.service.schedule;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtangle.server.config.ScheduleConfiguration;
import net.bigtangle.server.config.ServerConfiguration;

/**
 * {@code initializeService()} must bracket the whole init-sync window with the
 * {@code initSyncRunning} signal the Kafka stream starter waits on, and must
 * clear it even when the chainlength pre-sync is disabled or fails — otherwise
 * the consumers either run during the init sync (the wedge) or never start.
 */
public class AbstractScheduleInitServiceTest {

    static class RecordingScheduleConfiguration extends ScheduleConfiguration {
        final List<Boolean> running = new ArrayList<>();

        @Override
        public void setInitSyncRunning(boolean value) {
            running.add(value);
            super.setInitSyncRunning(value);
        }
    }

    static class ProbeInitService extends AbstractScheduleInitService {
        private final Logger log = LoggerFactory.getLogger(ProbeInitService.class);

        @Override
        protected Logger getLogger() {
            return log;
        }
    }

    @Test
    public void bracketsInitWindowAndClearsIt() {
        ProbeInitService service = new ProbeInitService();
        RecordingScheduleConfiguration schedule = new RecordingScheduleConfiguration();
        // Skip the chainlength pre-sync: this test only asserts the bracket.
        schedule.setChainlength_active(false);
        service.scheduleConfiguration = schedule;
        service.serverConfiguration = new ServerConfiguration();

        service.initializeService();

        assertFalse(schedule.isInitSyncRunning(), "initSyncRunning must be cleared after initializeService");
        assertTrue(schedule.running.contains(Boolean.TRUE), "initSyncRunning must be set while initializing");
        assertTrue(schedule.running.contains(Boolean.FALSE), "initSyncRunning must be cleared while initializing");
        assertFalse(schedule.isInitSync(), "initSync must be handed over to the periodic scheduler");
    }

    @Test
    public void startupOpensWindowOnlyWhenInitSyncConfigured() {
        ProbeInitService service = new ProbeInitService();
        RecordingScheduleConfiguration schedule = new RecordingScheduleConfiguration();
        service.scheduleConfiguration = schedule;
        service.serverConfiguration = new ServerConfiguration();

        schedule.setInitSync(true);
        service.openInitSyncWindow();
        assertTrue(schedule.isInitSyncRunning(),
                "window must be open at context startup so consumers cannot start during init sync");

        RecordingScheduleConfiguration off = new RecordingScheduleConfiguration();
        ProbeInitService noInit = new ProbeInitService();
        noInit.scheduleConfiguration = off;
        off.setInitSync(false);
        noInit.openInitSyncWindow();
        assertFalse(off.isInitSyncRunning(),
                "window must stay closed when no init sync is configured");
    }
}
