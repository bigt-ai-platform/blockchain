package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import net.bigtai.server.data.LockObject;

/**
 * H-1: the chain lock is released in a {@code finally}. A connect pass that
 * throws (even an {@link Error}) must not leave the persisted {@code chain}
 * row behind for {@code LockTime} while the queue keeps growing; a driver that
 * did NOT acquire the lock must never delete the owner's row.
 */
class ChainLockReleaseTest {

    @Test
    void theLockIsReleasedWhenTheActionThrowsAnError() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.selectLockobject("chain")).thenReturn(null);
        AtomicBoolean ran = new AtomicBoolean(false);

        assertThrows(AssertionError.class, () -> BlockStoreService.runWithChainLock(store,
                "chain", 1_000_000L, () -> {
                    ran.set(true);
                    throw new AssertionError("connect pass failed");
                }));

        assertTrue(ran.get(), "the action ran under the acquired lock");
        verify(store).insertLockobject(any());
        verify(store).deleteLockobject("chain");
    }

    @Test
    void aDriverThatDidNotAcquireTheLockNeverReleasesIt() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.selectLockobject("chain"))
                .thenReturn(new LockObject("chain", System.currentTimeMillis()));
        AtomicBoolean ran = new AtomicBoolean(false);

        BlockStoreService.runWithChainLock(store, "chain", 1_000_000L, () -> ran.set(true));

        assertFalse(ran.get(), "a live lock owned by another driver skips the pass");
        verify(store, never()).deleteLockobject("chain");
    }

    @Test
    void aStaleLockIsReplacedAndReleased() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.selectLockobject("chain"))
                .thenReturn(new LockObject("chain", System.currentTimeMillis() - 2_000_000L));
        AtomicBoolean ran = new AtomicBoolean(false);

        BlockStoreService.runWithChainLock(store, "chain", 1_000_000L, () -> ran.set(true));

        assertTrue(ran.get(), "a stale lock is replaced by this driver");
        // Once to replace the stale row, once in the finally to release our own.
        verify(store, org.mockito.Mockito.times(2)).deleteLockobject("chain");
    }
}
