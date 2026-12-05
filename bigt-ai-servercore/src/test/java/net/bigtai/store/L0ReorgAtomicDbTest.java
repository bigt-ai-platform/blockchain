package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ServiceVerifyReward;

/**
 * H-1 against a REAL PostgreSQL store: the L0 reorg owns a batch, so a failed
 * reconnect (the old branch was unwound, the winner could not reconnect) must
 * leave the old head and its rows EXACTLY as they were.
 *
 * <p>Before H-1 the non-ORDER path ran with {@code atomicReconnect=false} and
 * no owned batch: the unwind was committed and the caller returned
 * RECONNECT_FAILED, collapsing the confirmed chain. The verifier here performs
 * the unwind's writes (it removes the old checkpoint row and records a partial
 * winner row) and reports the reconnect failure; the store must roll all of it
 * back.
 */
public class L0ReorgAtomicDbTest {

    private static final String DB = "bigtangle_l0_reorg_atomic";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        params = TestParams.get();
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        store = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() {
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    @Test
    public void aFailedReorgLeavesTheTipUnchangedAndTheRetryConfirmsOnlyTheNewBranch() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        Sha256Hash oldHead = Sha256Hash.of("old-head".getBytes());
        Sha256Hash newHead = Sha256Hash.of("new-head".getBytes());
        store.insertReward(oldHead, genesis.getHash(), 1L);
        store.updateRewardConfirmed(oldHead, true);
        store.insertReward(newHead, genesis.getHash(), 1L);

        TXReward before = store.getMaxConfirmedReward();
        assertNotNull(before);
        assertEquals(oldHead.toString(), before.getBlockHash().toString());

        java.util.concurrent.atomic.AtomicInteger calls =
                new java.util.concurrent.atomic.AtomicInteger();
        ServiceVerifyReward verifier = mock(ServiceVerifyReward.class);
        when(verifier.handleNewBestChainAttempt(any(), any(), any(), anyBoolean())).thenAnswer(inv -> {
            BlockStoreInterface target = inv.getArgument(1);
            // A reorg writes both sides in one batch: old unconfirmed, new
            // confirmed. The first attempt then reports a retryable failure.
            target.updateRewardConfirmed(oldHead, false);
            target.updateRewardConfirmed(newHead, true);
            if (calls.incrementAndGet() == 1) {
                return new ServiceVerifyReward.ReorgOutcome(newHead,
                        ServiceVerifyReward.ReorgStatus.RECONNECT_FAILED);
            }
            return new ServiceVerifyReward.ReorgOutcome(null,
                    ServiceVerifyReward.ReorgStatus.ADOPTED);
        });

        assertThrows(BlockStoreService.ReorgAbortedException.class,
                () -> BlockStoreService.adoptBranchInOwnedBatch(store, params, verifier, genesis,
                        List.of()));

        // R1: the aborted batch must not leave the cached/read tip on a row the
        // database rolled back.
        TXReward afterFailure = store.getMaxConfirmedReward();
        assertNotNull(afterFailure);
        assertEquals(before.getBlockHash().toString(), afterFailure.getBlockHash().toString(),
                "an aborted reorg must keep the confirmed tip where it was");
        assertEquals(true, store.getRewardConfirmed(oldHead));
        assertEquals(false, store.getRewardConfirmed(newHead));

        ServiceVerifyReward.ReorgOutcome retried = BlockStoreService.adoptBranchInOwnedBatch(
                store, params, verifier, genesis, List.of());
        assertEquals(true, retried.adopted());
        assertEquals(newHead.toString(),
                String.valueOf(store.getMaxConfirmedReward().getBlockHash()),
                "the retry must confirm the new branch exactly once");
        assertEquals(false, store.getRewardConfirmed(oldHead),
                "the old branch is unconfirmed only after the new branch commits");
        assertEquals(true, store.getRewardConfirmed(newHead));
    }

    @Test
    public void aFailedReconnectLeavesTheOldHeadAndItsRowsUnchanged() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        // The old head's rows: a checkpoint and a confirmation marker.
        store.savePosState("casper", "ckpt_0", "old-head,true,true".getBytes(StandardCharsets.UTF_8));
        store.savePosState("postx", "applied_old", new byte[] { 1 });
        String oldTip = store.getMaxConfirmedReward() == null ? null
                : store.getMaxConfirmedReward().getBlockHash().toString();
        boolean oldGenesisPresent = store.get(genesis.getHash()) != null;

        ServiceVerifyReward verifier = mock(ServiceVerifyReward.class);
        when(verifier.handleNewBestChainAttempt(any(), any(), any(), anyBoolean())).thenAnswer(inv -> {
            BlockStoreInterface target = inv.getArgument(1);
            // The unwind: reset the old head's row and record a partial winner.
            target.deletePosState("casper", "ckpt_0");
            target.deletePosState("postx", "applied_old");
            target.savePosState("postx", "applied_winner", new byte[] { 1 });
            target.savePosState("casper", "ckpt_1", "winner,false,false".getBytes(StandardCharsets.UTF_8));
            return new ServiceVerifyReward.ReorgOutcome(genesis.getHash(),
                    ServiceVerifyReward.ReorgStatus.RECONNECT_FAILED);
        });

        assertThrows(BlockStoreService.ReorgAbortedException.class,
                () -> BlockStoreService.adoptBranchInOwnedBatch(store, params, verifier, genesis, List.of()));

        assertNotNull(store.getPosState("casper", "ckpt_0"),
                "the old head's checkpoint row must survive a failed L0 reconnect");
        assertEquals("old-head,true,true",
                new String(store.getPosState("casper", "ckpt_0"), StandardCharsets.UTF_8));
        assertNotNull(store.getPosState("postx", "applied_old"),
                "the old branch's applied-transition marker must survive");
        assertNull(store.getPosState("postx", "applied_winner"),
                "a partial reconnect write must be rolled back");
        assertNull(store.getPosState("casper", "ckpt_1"),
                "a winner checkpoint recorded during the failed attempt must be rolled back");
        assertEquals(oldGenesisPresent, store.get(genesis.getHash()) != null,
                "the confirmed head block itself is unchanged");
        TXReward after = store.getMaxConfirmedReward();
        String afterTip = after == null ? null : after.getBlockHash().toString();
        assertEquals(oldTip, afterTip, "the confirmed tip pointer is unchanged");
    }
}
