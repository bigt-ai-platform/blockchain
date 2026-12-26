package net.bigtai.params;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.bigtai.core.BridgeGenesisLock;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;

/**
 * C1 (2026-12-26 review), Phase 0 reproduction: the pre-reset L1 lock list is
 * consensus input. It must be loaded from the configured CSV, included in the
 * genesis hash and reject malformed rows instead of silently dropping them.
 */
class BridgeGenesisLockGenesisTest {

    private static final Sha256Hash LOCK_BLOCK =
            Sha256Hash.of("c1-genesis-lock-block".getBytes());
    private static final String TOKEN =
            "abababababababababababababababababababababababababababababababab";

    @AfterEach
    void clearProperty() {
        System.clearProperty(NetworkParameters.L1_BRIDGE_LOCKS_PROPERTY);
        System.clearProperty(NetworkParameters.L1_BRIDGE_LOCKS_ENV);
    }

    @Test
    void anUnsetLockListKeepsTheHistoricalGenesis() {
        TestParams base = new TestParams();
        TestParams other = new TestParams();
        assertEquals("", base.bridgeGenesisLocksDigest());
        assertEquals(UtilGeneseBlock.createGenesis(base).getHash(),
                UtilGeneseBlock.createGenesis(other).getHash());
    }

    @Test
    void aLockedRowChangesTheGenesisHash() {
        TestParams base = new TestParams();
        TestParams withLock = new TestParams();
        withLock.setBridgeGenesisLocks(List.of(new BridgeGenesisLock(LOCK_BLOCK, 0, 1000L,
                TOKEN, BridgeGenesisLock.Status.CARRIED)));
        assertNotEquals(UtilGeneseBlock.createGenesis(base).getHash(),
                UtilGeneseBlock.createGenesis(withLock).getHash(),
                "a carried lock row must be committed by the L1 genesis hash");
    }

    @Test
    void statusAndAmountArePartOfTheCommitment() {
        TestParams carried = new TestParams();
        TestParams consumed = new TestParams();
        TestParams otherAmount = new TestParams();
        carried.setBridgeGenesisLocks(List.of(new BridgeGenesisLock(LOCK_BLOCK, 0, 1000L,
                TOKEN, BridgeGenesisLock.Status.CARRIED)));
        consumed.setBridgeGenesisLocks(List.of(new BridgeGenesisLock(LOCK_BLOCK, 0, 1000L,
                TOKEN, BridgeGenesisLock.Status.CONSUMED)));
        otherAmount.setBridgeGenesisLocks(List.of(new BridgeGenesisLock(LOCK_BLOCK, 0, 1001L,
                TOKEN, BridgeGenesisLock.Status.CARRIED)));
        assertNotEquals(carried.bridgeGenesisLocksDigest(),
                consumed.bridgeGenesisLocksDigest());
        assertNotEquals(carried.bridgeGenesisLocksDigest(),
                otherAmount.bridgeGenesisLocksDigest());
        assertNotEquals(UtilGeneseBlock.createGenesis(carried).getHash(),
                UtilGeneseBlock.createGenesis(consumed).getHash());
    }

    @Test
    void twoNodesWithTheSameRowsInDifferentOrderAgree() {
        TestParams a = new TestParams();
        TestParams b = new TestParams();
        BridgeGenesisLock one = new BridgeGenesisLock(LOCK_BLOCK, 0, 1000L, TOKEN,
                BridgeGenesisLock.Status.CARRIED);
        BridgeGenesisLock two = new BridgeGenesisLock(LOCK_BLOCK, 1, 2000L, TOKEN,
                BridgeGenesisLock.Status.CONSUMED);
        a.setBridgeGenesisLocks(List.of(one, two));
        b.setBridgeGenesisLocks(List.of(two, one));
        assertEquals(a.bridgeGenesisLocksDigest(), b.bridgeGenesisLocksDigest());
        assertEquals(UtilGeneseBlock.createGenesis(a).getHash(),
                UtilGeneseBlock.createGenesis(b).getHash());
    }

    @Test
    void csvIsLoadedFromTheConfiguredPath(@TempDir Path dir) throws Exception {
        Path csv = dir.resolve("bridge-locks.csv");
        Files.writeString(csv, "outpoint,amount,token,status\n"
                + LOCK_BLOCK + ":0,1000," + TOKEN + ",carried\n"
                + "# a comment\n"
                + LOCK_BLOCK + ":1,2000," + TOKEN + ",consumed\n");
        System.setProperty(NetworkParameters.L1_BRIDGE_LOCKS_PROPERTY, csv.toString());
        TestParams params = new TestParams();
        assertEquals(2, params.getBridgeGenesisLocks().size());
        BridgeGenesisLock carried = params.getBridgeGenesisLock(LOCK_BLOCK, 0);
        assertEquals(1000L, carried.getAmount());
        assertEquals(TOKEN, carried.getTokenIdHex());
        assertEquals(BridgeGenesisLock.Status.CARRIED, carried.getStatus());
        assertEquals(BridgeGenesisLock.Status.CONSUMED,
                params.getBridgeGenesisLock(LOCK_BLOCK, 1).getStatus());
    }

    @Test
    void malformedCsvFailsStartup(@TempDir Path dir) throws Exception {
        Path bad = dir.resolve("bad-locks.csv");
        Files.writeString(bad, LOCK_BLOCK + ":0,1000," + TOKEN + ",melted\n");
        System.setProperty(NetworkParameters.L1_BRIDGE_LOCKS_PROPERTY, bad.toString());
        assertThrows(IllegalArgumentException.class, TestParams::new,
                "a malformed lock status must fail startup, never drop the row");
    }

    @Test
    void duplicateOutpointFailsStartup(@TempDir Path dir) throws Exception {
        Path dup = dir.resolve("dup-locks.csv");
        Files.writeString(dup, LOCK_BLOCK + ":0,1000," + TOKEN + ",carried\n"
                + LOCK_BLOCK + ":0,1000," + TOKEN + ",consumed\n");
        System.setProperty(NetworkParameters.L1_BRIDGE_LOCKS_PROPERTY, dup.toString());
        assertThrows(IllegalArgumentException.class, TestParams::new);
    }
}
