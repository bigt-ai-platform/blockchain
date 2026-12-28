package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotVoteCodec;
import net.bigtai.state.SnapshotVoteGuardRecord;
import net.bigtai.store.BlockStoreInterface;

/** R25/A.12 snapshot vote duty guard tests. */
class SnapshotVoteGuardTest {

    private static BlockStoreInterface store(Map<String, byte[]> rows) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString())).thenAnswer(inv -> {
            if (!"duty".equals(inv.getArgument(0))) {
                return null;
            }
            return rows.get(inv.getArgument(1));
        });
        org.mockito.Mockito.doAnswer(inv -> {
            rows.put(inv.getArgument(1), inv.getArgument(2));
            return null;
        }).when(store).savePosState(anyString(), anyString(), org.mockito.ArgumentMatchers.any());
        return store;
    }

    private static byte[] pubkey() {
        return new byte[2592];
    }

    private static byte[] hash(int b) {
        byte[] h = new byte[32];
        h[0] = (byte) b;
        return h;
    }

    @Test
    void firstClaimWritesAndIdenticalResignIsIdempotent() throws Exception {
        Map<String, byte[]> rows = new HashMap<>();
        BlockStoreInterface store = store(rows);
        byte[] commitment = hash(10);
        assertEquals(SnapshotVoteGuard.Claim.NEW,
                SnapshotVoteGuard.claim(store, pubkey(), 7, hash(1), commitment, false));
        assertEquals(1, rows.size());
        String key = SnapshotVoteGuardRecord.key(pubkey(), 7);
        SnapshotVoteGuardRecord.Guard stored =
                SnapshotVoteGuardRecord.Guard.decode(rows.get(key));
        assertEquals(7, stored.checkpointEpoch());
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                SnapshotVoteCodec.snapshotVoteDigest(commitment), stored.snapshotVoteDigest());

        assertEquals(SnapshotVoteGuard.Claim.IDENTICAL,
                SnapshotVoteGuard.claim(store, pubkey(), 7, hash(1), commitment, false));
    }

    @Test
    void conflictingDigestRefusesAndKeepsTheOriginalGuard() throws Exception {
        Map<String, byte[]> rows = new HashMap<>();
        BlockStoreInterface store = store(rows);
        SnapshotVoteGuard.claim(store, pubkey(), 7, hash(1), hash(10), false);
        byte[] before = rows.get(SnapshotVoteGuardRecord.key(pubkey(), 7)).clone();

        assertThrows(SnapshotVoteGuard.GuardConflictException.class,
                () -> SnapshotVoteGuard.claim(store, pubkey(), 7, hash(1), hash(11), false));
        assertThrows(SnapshotVoteGuard.GuardConflictException.class,
                () -> SnapshotVoteGuard.claim(store, pubkey(), 7, hash(2), hash(10), false));
        org.junit.jupiter.api.Assertions.assertArrayEquals(before,
                rows.get(SnapshotVoteGuardRecord.key(pubkey(), 7)));
    }

    @Test
    void corruptOrUnreadableGuardFailsClosed() throws Exception {
        Map<String, byte[]> rows = new HashMap<>();
        rows.put(SnapshotVoteGuardRecord.key(pubkey(), 7), new byte[] {1, 2, 3});
        BlockStoreInterface store = store(rows);
        assertThrows(TransientCheckException.class,
                () -> SnapshotVoteGuard.claim(store, pubkey(), 7, hash(1), hash(10), false));

        BlockStoreInterface failing = mock(BlockStoreInterface.class);
        when(failing.getPosState(anyString(), anyString()))
                .thenThrow(new net.bigtai.exception.BlockStoreException("store down"));
        assertThrows(TransientCheckException.class,
                () -> SnapshotVoteGuard.claim(failing, pubkey(), 7, hash(1), hash(10), false));
    }

    @Test
    void restoredValidatorMustImportGuardOutOfBand() throws Exception {
        Map<String, byte[]> rows = new HashMap<>();
        BlockStoreInterface store = store(rows);
        assertThrows(SnapshotVoteGuard.RestoredValidatorException.class,
                () -> SnapshotVoteGuard.claim(store, pubkey(), 7, hash(1), hash(10), true));
        assertEquals(0, rows.size());
    }

    @Test
    void guardSurvivesARestartBecauseItIsDurable() throws Exception {
        Map<String, byte[]> rows = new HashMap<>();
        SnapshotVoteGuard.claim(store(rows), pubkey(), 9, hash(3), hash(12), false);
        // A new store view over the same durable rows sees the guard.
        assertEquals(SnapshotVoteGuard.Claim.IDENTICAL,
                SnapshotVoteGuard.claim(store(rows), pubkey(), 9, hash(3), hash(12), false));
        assertThrows(SnapshotVoteGuard.GuardConflictException.class,
                () -> SnapshotVoteGuard.claim(store(rows), pubkey(), 9, hash(3), hash(13), false));
    }
}
