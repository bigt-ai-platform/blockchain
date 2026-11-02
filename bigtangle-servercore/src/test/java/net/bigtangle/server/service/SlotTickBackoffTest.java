package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import net.bigtangle.server.config.ScheduleConfiguration;
import net.bigtangle.server.config.ServerConfiguration;
import net.bigtangle.server.service.schedule.SlotTickService;
import net.bigtangle.store.BlockStoreInterface;

class SlotTickBackoffTest {
    private static Object field(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        if (value != null) {
            field.set(target, value);
        }
        return field.get(target);
    }

    private SlotTickService readyTicker() throws Exception {
        SlotTickService ticker = new SlotTickService();
        field(ticker, "scheduleConfiguration", new ScheduleConfiguration() {
            @Override
            public boolean isChainlength_active() { return true; }
        });
        field(ticker, "serverConfiguration", new ServerConfiguration() {
            @Override
            public Boolean checkService() { return true; }
        });
        return ticker;
    }

    @Test
    void dutyResumesAfterTenBackoffTicks() throws Exception {
        SlotTickService ticker = readyTicker();
        AtomicInteger calls = new AtomicInteger();
        field(ticker, "validatorDutyService", new ValidatorDutyService() {
            @Override
            public void performDuty() { calls.incrementAndGet(); }
        });
        ((AtomicLong) field(ticker, "consecutiveFailures", null)).set(5);
        for (int tick = 0; tick < 10; tick++) {
            ticker.tick();
        }
        assertEquals(0, calls.get());
        ticker.tick();
        assertEquals(1, calls.get());
    }

    @Test
    void epochResumesAfterTenBackoffTicks() throws Exception {
        SlotTickService ticker = readyTicker();
        AtomicInteger calls = new AtomicInteger();
        field(ticker, "storeService", new StoreService() {
            @Override
            public BlockStoreInterface getStore() {
                calls.incrementAndGet();
                throw new IllegalStateException("store unavailable");
            }
        });
        ((AtomicLong) field(ticker, "epochConsecutiveFailures", null)).set(5);
        for (int tick = 0; tick < 10; tick++) {
            ticker.epochTick();
        }
        assertEquals(0, calls.get());
        ticker.epochTick();
        assertEquals(1, calls.get());
    }
}