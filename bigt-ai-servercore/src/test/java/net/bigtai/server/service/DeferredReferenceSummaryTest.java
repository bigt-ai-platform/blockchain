package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ReferenceVerdicts;

/**
 * A declared-but-deferred reference is recorded in the branch summary for
 * completeness, but it is never a veto: a later beacon can select and accept
 * the same reference once its funding was confirmed earlier.
 */
class DeferredReferenceSummaryTest {

    @Test
    void aDeferredOutcomeOccupiesTheSummaryWithoutVetoingLaterSelection() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);

        Block funding = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        funding.invalidateTransactionHashes();
        store.putBlock(funding, 0L, false);
        Block order = Block.setBlock7(params, funding.getHash(), funding.getHash(),
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        order.invalidateTransactionHashes();
        store.putBlock(order, 0L, false);

        Block b1 = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L,
                Set.of(funding.getHash(), order.getHash()));
        store.putBlock(b1, 1L, true);
        ReferenceVerdicts.Result empty = ReferenceVerdicts.evaluate(1L, List.of(),
                store.proxy(), null, genesis.getHash(), genesis.getHash());
        ReferenceVerdicts.Result deferred = ReferenceVerdicts.withUnexaminedDeclaredDeferred(
                empty, List.of(funding.getHash(), order.getHash()));
        assertTrue(deferred.isDeferred(order.getHash()));
        assertFalse(deferred.isVetoed(order.getHash()));
        assertTrue(deferred.branchVetoed().isEmpty());
        ReferenceVerdicts.recordOutcomes(store.proxy(), b1.getHash(), genesis.getHash(), deferred);

        String summary = new String(store.pos.get(BranchTestStore.key(
                ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(b1.getHash().getBytes()))),
                StandardCharsets.UTF_8);
        assertTrue(summary.contains("D|" + order.getHash() + "\n"),
                "the summary must carry an explicit deferred entry");

        ReferenceVerdicts.BranchRecorded atB1 = ReferenceVerdicts.recordedOnBranch(
                store.proxy(), b1.getHash());
        assertTrue(atB1.isDeferred(order.getHash()));
        assertFalse(atB1.isVetoed(order.getHash()));
        assertFalse(atB1.isAccepted(order.getHash()));
        assertTrue(ReferenceVerdicts.acceptedReferencesOnBeacon(
                store.proxy(), b1.getHash(), List.of(funding.getHash(), order.getHash())).isEmpty(),
                "a deferred reference is not accepted and completeness does not defer");

        Block b2 = BranchFactTestSupport.beacon(params, b1, b1.getHash(), 2L,
                Set.of(order.getHash()));
        store.putBlock(b2, 2L, false);
        ReferenceVerdicts.Result accepted = ReferenceVerdicts.evaluate(2L, List.of(order.getHash()),
                store.proxy(), null, b1.getHash(), b1.getHash());
        assertEquals(Set.of(order.getHash()), accepted.accepted(),
                "a deferred reference can be selected and accepted by a later beacon");
        assertTrue(accepted.vetoed().isEmpty());
        assertTrue(accepted.branchVetoed().isEmpty());
        ReferenceVerdicts.recordOutcomes(store.proxy(), b2.getHash(), b1.getHash(), accepted);

        ReferenceVerdicts.BranchRecorded atB2 = ReferenceVerdicts.recordedOnBranch(
                store.proxy(), b2.getHash());
        assertTrue(atB2.isAccepted(order.getHash()));
        assertFalse(atB2.isDeferred(order.getHash()), "acceptance must resolve the deferral");
        assertFalse(atB2.isVetoed(order.getHash()));
        assertEquals(Set.of(order.getHash()), ReferenceVerdicts.acceptedReferencesOnBeacon(
                store.proxy(), b2.getHash(), List.of(order.getHash())));
    }
}
