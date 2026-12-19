package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.TestParams;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-22 review item 29: the proposer must not build a beacon every
 * verifier defers or rejects.
 *
 * <p>A reference whose block or evaluation row is missing makes the verifier
 * defer, and a partial previous-epoch walk can re-reward a block (a permanent
 * rejection). The proposer now filters unresolvable references and fails
 * closed when the previous reward walk cannot be read.
 */
class SlotReferenceResolvabilityTest {

    private static final long S = 32L;

    private TestParams params;
    private BlockStoreInterface store;

    @BeforeEach
    void setUp() throws Exception {
        params = new TestParams();
        store = mock(BlockStoreInterface.class);
        when(store.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);
    }

    @Test
    void aReferenceWithoutABlockOrEvaluationRowIsDropped() throws Exception {
        Sha256Hash withBoth = Sha256Hash.of("both".getBytes());
        Sha256Hash withoutBlock = Sha256Hash.of("no-block".getBytes());
        Sha256Hash withoutEvaluation = Sha256Hash.of("no-eval".getBytes());

        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        when(store.get(withBoth)).thenReturn(block);
        when(store.getBlockEvaluationsByhashs(withBoth)).thenReturn(mock(BlockEvaluation.class));
        when(store.get(withoutBlock)).thenReturn(null);
        when(store.get(withoutEvaluation)).thenReturn(block);
        when(store.getBlockEvaluationsByhashs(withoutEvaluation)).thenReturn(null);

        List<Sha256Hash> kept = SlotService.resolvableReferences(
                List.of(withBoth, withoutBlock, withoutEvaluation), store);

        assertEquals(List.of(withBoth), kept,
                "only a reference with both the block and its evaluation row is provable");
    }

    @Test
    void anUnreadablePreviousRewardHeaderFailsClosed() throws Exception {
        Block prev = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction bad = new Transaction(params);
        bad.setData(new byte[] { 1, 2, 3 });
        prev.addTransaction(bad);
        when(store.get(prev.getHash())).thenReturn(prev);

        assertThrows(BlockStoreException.class,
                () -> SlotService.previousEpochRewarded(prev.getHash(), store, S),
                "an unreadable predecessor must not yield a partial re-reward set");
    }

    @Test
    void aMissingUnprunedPreviousBeaconFailsClosed() throws Exception {
        Sha256Hash missing = Sha256Hash.of("missing".getBytes());
        when(store.get(missing)).thenReturn(null);

        assertThrows(BlockStoreException.class,
                () -> SlotService.previousEpochRewarded(missing, store, S));
    }

    @Test
    void aReadableEpochStartBeaconContributesItsRewards() throws Exception {
        Sha256Hash rewarded = Sha256Hash.of("rewarded".getBytes());
        Block prev = epochStartBeacon(rewarded);
        when(store.get(prev.getHash())).thenReturn(prev);
        when(store.getPosState(org.mockito.ArgumentMatchers.eq("refout"),
                org.mockito.ArgumentMatchers.eq("sum|" + net.bigtai.core.Utils.HEX.encode(
                        prev.getHash().getBytes()))))
                .thenReturn(net.bigtai.server.service.base.ReferenceVerdicts.frameSummary(
                        "B|1\nA|" + rewarded + "\n"));

        Set<Sha256Hash> set = SlotService.previousEpochRewarded(prev.getHash(), store, S);

        assertEquals(Set.of(rewarded), set);
    }

    @Test
    void aVetoedPreviousReferenceIsNotTreatedAsAlreadyRewarded() throws Exception {
        Sha256Hash accepted = Sha256Hash.of("accepted".getBytes());
        Sha256Hash vetoed = Sha256Hash.of("vetoed".getBytes());
        Block prev = epochStartBeacon(accepted, vetoed);
        when(store.get(prev.getHash())).thenReturn(prev);
        when(store.getPosState(org.mockito.ArgumentMatchers.eq("refout"),
                org.mockito.ArgumentMatchers.eq("sum|" + net.bigtai.core.Utils.HEX.encode(
                        prev.getHash().getBytes()))))
                .thenReturn(net.bigtai.server.service.base.ReferenceVerdicts.frameSummary(
                        "B|1\nA|" + accepted + "\nL|" + vetoed + "\n"));

        Set<Sha256Hash> set = SlotService.previousEpochRewarded(prev.getHash(), store, S);

        assertEquals(Set.of(accepted), set,
                "a declared-but-vetoed reference must remain eligible for reward");
    }

    @Test
    void aMissingPreviousBranchSummaryDefersInsteadOfAssumingNoVetoes() throws Exception {
        Sha256Hash rewarded = Sha256Hash.of("rewarded-missing-summary".getBytes());
        Block prev = epochStartBeacon(rewarded);
        when(store.get(prev.getHash())).thenReturn(prev);

        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> SlotService.previousEpochRewarded(prev.getHash(), store, S),
                "missing summary is missing state, not an empty veto set");
    }

    private Block epochStartBeacon(Sha256Hash... rewarded) throws Exception {
        Block b = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(0L);
        ri.setPrevRewardHash(Sha256Hash.ZERO_HASH);
        ri.setBlocks(new HashSet<>(Set.of(rewarded)));
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(0L, 0L, 0, Sha256Hash.ZERO_HASH);
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return b;
    }
}
