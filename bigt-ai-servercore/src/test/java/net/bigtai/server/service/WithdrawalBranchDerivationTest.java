package net.bigtai.server.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-3 (review 2026-12-05): withdrawal release read the tip-state row, so a
 * slash confirmed only on a losing branch moved the withdrawable epoch on one
 * node and not another. With a finalized anchor, the release must come from the
 * branch ledgers: an EXIT/SLASH confirmed outside that ancestry does not release.
 */
class WithdrawalBranchDerivationTest {

    @Test
    void anEventConfirmedOnlyOffTheFinalizedBranchDoesNotRelease() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = Block.createBlock(params, genesis, genesis);
        anchor.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        rtx.setData(new RewardInfo(genesis.getHash(), new java.util.HashSet<>(),
                4 * params.getSlotsPerEpoch()).toByteArray());
        anchor.addTransaction(rtx);

        byte[] pubkey = PQKey.createNew().getPubKey();
        StakeRecord row = new StakeRecord(pubkey, BigInteger.valueOf(40_000_000_000L), null);
        row.setWithdrawableEpoch(5); // locally applied; must not be trusted
        row.setActivatedEpoch(0);

        Block foreign = Block.createBlock(params, genesis, genesis);
        foreign.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction frtx = new Transaction(params);
        frtx.setData(new RewardInfo(genesis.getHash(), new java.util.HashSet<>(),
                5 * params.getSlotsPerEpoch()).toByteArray());
        foreign.addTransaction(frtx);
        Sha256Hash foreignBeacon = foreign.getHash();
        Map<String, byte[]> exitLedger = new HashMap<>();
        exitLedger.put(Utils.HEX.encode(pubkey) + ":" + foreignBeacon,
                "4".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getAllStakeDeposits()).thenReturn(List.of(row));
        when(store.get(anchor.getHash())).thenReturn(anchor);
        when(store.get(genesis.getHash())).thenReturn(genesis);
        when(store.get(foreignBeacon)).thenReturn(foreign);
        when(store.getRewardChainLength(foreignBeacon)).thenReturn(5L * params.getSlotsPerEpoch());
        when(store.getRewardChainLength(anchor.getHash())).thenReturn(4L * params.getSlotsPerEpoch());
        when(store.getPosStateByServicePrefix(eq(StakeService.EXIT_LEDGER_SERVICE), anyString()))
                .thenReturn(exitLedger);
        when(store.getPosStateByServicePrefix(eq(StakeService.SLASH_LEDGER_SERVICE), anyString()))
                .thenReturn(new HashMap<>());
        when(store.getPosStateByServicePrefix(eq(StakeService.WITHDRAW_SERVICE), anyString()))
                .thenReturn(new HashMap<>());
        when(store.getPosState(anyString(), anyString())).thenReturn(null);

        StakeService service = new StakeService();
        set(service, "networkParameters", params);
        service.processWithdrawals(5L, anchor.getHash(), store);

        verify(store, never()).deleteStakeDeposit(any());
    }

    /**
     * Review of d843bc856: a slashing-refund lock is not a validator deposit.
     * Skipping it on the branch-derived path left the lock row (and the
     * mempool's refund-spend refusal) forever. It must still be released at its
     * stored withdrawable epoch.
     */
    @Test
    void aRefundLockIsStillReleasedOnTheBranchDerivedPath() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = Block.createBlock(params, genesis, genesis);
        anchor.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        rtx.setData(new RewardInfo(genesis.getHash(), new java.util.HashSet<>(),
                4 * params.getSlotsPerEpoch()).toByteArray());
        anchor.addTransaction(rtx);

        StakeRecord lock = new StakeRecord(new byte[] { 9, 9, 9 }, BigInteger.valueOf(1000), null);
        lock.setRefundLock(true);
        lock.setWithdrawableEpoch(3);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getAllStakeDeposits()).thenReturn(List.of(lock));
        when(store.get(anchor.getHash())).thenReturn(anchor);
        when(store.getRewardChainLength(anchor.getHash())).thenReturn(4L * params.getSlotsPerEpoch());
        when(store.getPosStateByServicePrefix(anyString(), anyString())).thenReturn(new HashMap<>());
        when(store.getPosState(anyString(), anyString())).thenReturn(null);

        StakeService service = new StakeService();
        set(service, "networkParameters", params);
        service.processWithdrawals(5L, anchor.getHash(), store);

        verify(store).deleteStakeDeposit(lock.getPubkey());
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
