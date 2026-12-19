package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * The stake-confirmation ledger row and its activation fact must converge on a
 * retry after a crash at either write. A crash leaving the confirmation row
 * without the activation fact must not become permanent through the earliest-
 * position early return.
 */
class StakeConfirmationRecoveryTest {

    @Test
    void crashAfterActivationWriteRetriesToTheSameConfirmationAndActivation() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        PQKey key = PQKey.createNew();
        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, key,
                StakeService.MIN_STAKE, 1L);
        store.putBlock(stake, 1L, true);
        Block confirming = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 2L,
                Set.of(stake.getHash()));
        store.putBlock(confirming, 2L, true);
        BranchFactTestSupport.materializeSummary(confirming, store.proxy());

        // Baseline uninterrupted node.
        BranchTestStore healthy = cloneFixture(params, genesis, stake, confirming);
        StakeService.recordStakeConfirmation(stake, confirming, 2L, healthy.proxy());
        String stakeHash = stake.getHash().toString();
        String branchKey = stakeHash + ":" + confirming.getHash();
        byte[] expectedActivation = healthy.pos.get(BranchTestStore.key(
                StakeService.STAKE_ACTIVATION_SERVICE, branchKey));
        assertNotNull(expectedActivation, "precondition: a real activation fact is recorded");

        // Crash when the confirmation ledger row is written, AFTER activation
        // facts have been persisted.
        BlockStoreInterface base = store.proxy();
        BlockStoreInterface crashAtConfirmation = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if ("savePosState".equals(method.getName())
                            && StakeService.STAKE_CONFIRMATION_SERVICE.equals(args[0])) {
                        throw new TransientCheckException("injected crash at confirmation row");
                    }
                    try {
                        return method.invoke(base, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        assertThrows(TransientCheckException.class,
                () -> StakeService.recordStakeConfirmation(stake, confirming, 2L,
                        crashAtConfirmation));
        String confirmationKey = BranchTestStore.key(
                StakeService.STAKE_CONFIRMATION_SERVICE, branchKey);
        String activationKey = BranchTestStore.key(
                StakeService.STAKE_ACTIVATION_SERVICE, branchKey);
        assertFalse(store.pos.containsKey(confirmationKey),
                "a crash before the confirmation row leaves it absent");
        assertNotNull(store.pos.get(activationKey),
                "the activation fact is harmless and retried identically");

        StakeService.recordStakeConfirmation(stake, confirming, 2L, store.proxy());
        assertNotNull(store.pos.get(confirmationKey), "retry writes the confirmation row");
        assertEquals(new String(expectedActivation, StandardCharsets.UTF_8),
                new String(store.pos.get(activationKey), StandardCharsets.UTF_8),
                "retry reproduces the uninterrupted activation value");
    }

    @Test
    void anExistingConfirmationRowWithoutActivationIsRepairedOnRetry() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        PQKey key = PQKey.createNew();
        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, key,
                StakeService.MIN_STAKE, 1L);
        store.putBlock(stake, 1L, true);
        Block confirming = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 2L,
                Set.of(stake.getHash()));
        store.putBlock(confirming, 2L, true);
        BranchFactTestSupport.materializeSummary(confirming, store.proxy());

        String stakeHash = stake.getHash().toString();
        String branchKey = stakeHash + ":" + confirming.getHash();
        // Simulate a pre-fix partial write: confirmation row present, activation
        // fact absent.
        store.pos.put(BranchTestStore.key(StakeService.STAKE_CONFIRMATION_SERVICE, branchKey),
                "2".getBytes(StandardCharsets.UTF_8));

        StakeService.recordStakeConfirmation(stake, confirming, 2L, store.proxy());

        assertTrue(store.pos.containsKey(BranchTestStore.key(
                        StakeService.STAKE_ACTIVATION_SERVICE, branchKey)),
                "retry must repair the missing activation fact instead of returning early");
        assertEquals("2", new String(store.pos.get(BranchTestStore.key(
                        StakeService.STAKE_CONFIRMATION_SERVICE, branchKey)),
                        StandardCharsets.UTF_8));
    }

    private BranchTestStore cloneFixture(NetworkParameters params, Block genesis, Block stake,
            Block confirming) {
        BranchTestStore copy = new BranchTestStore(params);
        copy.putBlock(genesis, 0L, true);
        copy.putBlock(stake, 1L, true);
        copy.putBlock(confirming, 2L, true);
        BranchFactTestSupport.materializeSummary(confirming, copy.proxy());
        return copy;
    }
}
