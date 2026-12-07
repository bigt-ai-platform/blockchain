package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-N15 (2026-12-13 review): a slash/exit recorded by a confirming beacon
 * takes effect at the beacon's PARENT position ({@code L - 1}), not at the
 * container's own submitter-chosen parent and not at the beacon itself. The
 * confirmed position is authoritative for both the branch ledger and the legacy
 * per-pubkey row.
 */
class ConfirmationParentPositionTest {

    @Test
    void theEffectivePositionIsOneBelowTheConfirmingBeacon() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = Block.createBlock(params, genesis, genesis);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        BlockEvaluation eval = new BlockEvaluation();
        eval.setChainlength(641);
        when(store.getBlockEvaluationsByhashs(eq(beacon.getHash()))).thenReturn(eval);

        assertEquals(640L, PosTransitionService.confirmationParentPosition(beacon, store),
                "the confirming beacon at 641 makes the slash effective at 640");
        assertEquals(-1L, PosTransitionService.confirmationParentPosition(null, store),
                "no confirming beacon is not position 0");
    }

    @Test
    void aGenesisOrUnreadablePositionDefersRatherThanBecomingEpochZero() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        BlockEvaluation zero = new BlockEvaluation();
        zero.setChainlength(0);
        when(store.getBlockEvaluationsByhashs(eq(genesis.getHash()))).thenReturn(zero);
        assertEquals(-1L, PosTransitionService.confirmationParentPosition(genesis, store));

        Block unreadable = Block.createBlock(params, genesis, genesis);
        when(store.getBlockEvaluationsByhashs(eq(unreadable.getHash())))
                .thenThrow(new BlockStoreException("position unavailable"));
        assertThrows(TransientCheckException.class,
                () -> PosTransitionService.confirmationParentPosition(unreadable, store),
                "a read failure is missing state, not a silent -1");
    }

    @Test
    void theConfirmedPositionOverwritesTheSaveTimeContainerPosition() throws Exception {
        Map<String, byte[]> posState = new HashMap<>();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString()))
                .thenAnswer(inv -> posState.get(inv.getArgument(0) + "/" + inv.getArgument(1)));
        doAnswer(inv -> {
            posState.put(inv.getArgument(0) + "/" + inv.getArgument(1), inv.getArgument(2));
            return null;
        }).when(store).savePosState(anyString(), anyString(), any());

        byte[] pubkey = new byte[] { 7, 7, 7 };
        Sha256Hash beacon = Sha256Hash.of("confirming-beacon".getBytes());
        Sha256Hash generation = Sha256Hash.of("generation".getBytes());
        StakeRecord row = new StakeRecord(pubkey, java.math.BigInteger.ONE, null);
        row.setBlockHash(generation);
        when(store.getStakeDeposit(eq(pubkey))).thenReturn(row);
        String legacy = StakeService.SLASH_LEDGER_SERVICE + "/" + net.bigtai.core.Utils.HEX.encode(pubkey);
        // The save-time write used the container's chosen parent (0).
        posState.put(legacy, "0".getBytes());

        StakeService.recordSlashConfirmedAt(pubkey, 640L, beacon, store);

        String expected = "640:" + generation;
        assertEquals(expected, new String(posState.get(legacy)),
                "the legacy row must be overwritten with the confirming parent position");
        assertEquals(expected, new String(posState.get(
                        StakeService.SLASH_LEDGER_SERVICE + "/" + net.bigtai.core.Utils.HEX.encode(pubkey)
                                + ":" + beacon)),
                "the branch-keyed row carries the same confirmed position");
    }
}
