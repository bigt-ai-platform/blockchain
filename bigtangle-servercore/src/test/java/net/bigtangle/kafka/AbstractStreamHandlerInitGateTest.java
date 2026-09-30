package net.bigtangle.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;

import org.apache.kafka.streams.kstream.KStream;
import org.junit.jupiter.api.Test;
import org.springframework.context.event.EventListener;

import net.bigtangle.server.config.ScheduleConfiguration;

/**
 * Stream consumers must not start while the node's one-time init sync is
 * running.
 *
 * <p>Run concurrently, a consumer ingests blocks into {@code chainblockqueue}
 * while {@code SyncBlockService.requestMissingReferenced} walks it; the walk's
 * {@code queuedLocal} snapshot then treats the freshly-queued (but not yet
 * stored) referenced blocks as already present, so it materializes nothing and
 * every connect pass defers — the cold node wedges at its starting chainlength
 * (socialeu2, 2026-09-30). The hermetic init-sync test starts no consumer, which
 * is why it never reproduced the fault.
 */
public class AbstractStreamHandlerInitGateTest {

    /** Counts {@code runStream()} calls: the gate must keep this at zero during init. */
    static class Probe extends AbstractStreamHandler {
        int runCount;

        @Override
        protected String topic() {
            return "probe";
        }

        @Override
        protected void process(KStream<String, byte[]> stream) {
        }

        @Override
        public void runStream() {
            runCount++;
        }
    }

    @Test
    public void consumersHeldOffDuringInitSync() {
        Probe probe = new Probe();
        probe.scheduleConfiguration = new ScheduleConfiguration();

        probe.scheduleConfiguration.setInitSyncRunning(true);
        probe.ensureStarted();
        assertEquals(0, probe.runCount, "no consumer may start while init sync is running");

        probe.scheduleConfiguration.setInitSyncRunning(false);
        probe.ensureStarted();
        assertEquals(1, probe.runCount, "consumer starts once the init-sync window closes");
    }

    @Test
    public void flagDefaultsOffSoModulesWithoutInitServiceStillStart() {
        assertFalse(new ScheduleConfiguration().isInitSyncRunning(),
                "initSyncRunning must default to false so modules with no init service still start");
    }

    /**
     * The start must not be a {@code @PostConstruct}: that runs during context
     * refresh and can beat {@code AbstractScheduleInitService}'s own
     * {@code @PostConstruct} that opens the init-sync window, so the first
     * consumer starts mid-window (observed on socialeu2 with the first cut of
     * this fix). {@code ApplicationReadyEvent} fires only after every bean is
     * constructed, so the window is always open first.
     */
    @Test
    public void startWaitsForApplicationReadyNotPostConstruct() throws Exception {
        Method start = AbstractStreamHandler.class.getMethod("startWhenReady");
        assertFalse(start.isAnnotationPresent(jakarta.annotation.PostConstruct.class),
                "starting Kafka at @PostConstruct races the init-sync window open");
        assertTrue(start.isAnnotationPresent(EventListener.class),
                "stream start must wait for ApplicationReadyEvent so the init window is already open");
    }
}
