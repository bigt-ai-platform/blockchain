package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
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

    /**
     * A lockobject mock backed by a real row map: release verifies it still
     * owns the stored lease token, so select must reflect insert/delete.
     */
    private static BlockStoreInterface lockStore(Map<String, LockObject> rows) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.selectLockobject(anyString()))
                .thenAnswer(invocation -> rows.get(invocation.getArgument(0)));
        doAnswer(invocation -> {
            LockObject row = invocation.getArgument(0);
            rows.put(row.getLockobjectid(), row);
            return null;
        }).when(store).insertLockobject(any());
        doAnswer(invocation -> {
            rows.remove((String) invocation.getArgument(0));
            return null;
        }).when(store).deleteLockobject(anyString());
        // R4: stale takeover is a compare-and-swap on the row's token.
        when(store.updateLockobject(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong())).thenAnswer(invocation -> {
                    String id = invocation.getArgument(0);
                    long expected = invocation.getArgument(1);
                    long updated = invocation.getArgument(2);
                    LockObject row = rows.get(id);
                    if (row == null || row.getLocktime() == null || row.getLocktime() != expected) {
                        return false;
                    }
                    rows.put(id, new LockObject(id, updated));
                    return true;
                });
        return store;
    }

    @Test
    void theLockIsReleasedWhenTheActionThrowsAnError() throws Exception {
        BlockStoreInterface store = lockStore(new HashMap<>());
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
        Map<String, LockObject> rows = new HashMap<>();
        rows.put("chain", new LockObject("chain", System.currentTimeMillis()));
        BlockStoreInterface store = lockStore(rows);
        AtomicBoolean ran = new AtomicBoolean(false);

        BlockStoreService.runWithChainLock(store, "chain", 1_000_000L, () -> ran.set(true));

        assertFalse(ran.get(), "a live lock owned by another driver skips the pass");
        verify(store, never()).deleteLockobject("chain");
    }

    @Test
    void aStaleLockIsReplacedAndReleased() throws Exception {
        Map<String, LockObject> rows = new HashMap<>();
        rows.put("chain", new LockObject("chain", System.currentTimeMillis() - 2_000_000L));
        BlockStoreInterface store = lockStore(rows);
        AtomicBoolean ran = new AtomicBoolean(false);

        BlockStoreService.runWithChainLock(store, "chain", 1_000_000L, () -> ran.set(true));

        assertTrue(ran.get(), "a stale lock is replaced by this driver");
        // The takeover is a CAS now; the only delete is the finally release.
        verify(store, org.mockito.Mockito.times(1)).deleteLockobject("chain");
        assertFalse(rows.containsKey("chain"), "the replaced lock is released");
    }
}
