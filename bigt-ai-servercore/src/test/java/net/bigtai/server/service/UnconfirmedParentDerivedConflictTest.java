package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.SettlementReferences;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.utils.Json;

/**
 * 2026-12-23 latest review item 1: an unconfirmed parent's declared reference
 * outcome must be derived from its chainlength and confirmed ancestry, so a
 * child naming a conflicting reference is vetoed on both the node where the
 * parent is still unconfirmed and the node where it is already confirmed.
 */
class UnconfirmedParentDerivedConflictTest {

    private static final class ConflictKeyHandler implements BlockTypeHandler {
        @Override
        public String referenceConflictKey(Block block) {
            if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()
                    || block.getTransactions().get(0) == null
                    || block.getTransactions().get(0).getData() == null) {
                return null;
            }
            return "conflict:" + new String(block.getTransactions().get(0).getData(),
                    StandardCharsets.UTF_8);
        }

        @Override
        public SolidityState checkFull(SolidityContext ctx) {
            return SolidityState.getSuccessState();
        }

        @Override
        public SolidityState checkFormal(SolidityContext ctx) {
            return SolidityState.getSuccessState();
        }
    }

    @Test
    void unconfirmedParentConflictOutcomeMatchesConfirmedParentSummary() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore storeX = new BranchTestStore(params);
        BranchTestStore storeY = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);

        Block r1 = conflictBlock(params, genesis, "same-conflict-key", 1L);
        Block r2 = conflictBlock(params, genesis, "same-conflict-key", 2L);
        assertFalse(r1.getHash().equals(r2.getHash()));
        Block parent = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L,
                Set.of(r1.getHash()));
        Block child = BranchFactTestSupport.beacon(params, parent, parent.getHash(), 2L,
                Set.of(r2.getHash()));

        for (BranchTestStore store : List.of(storeX, storeY)) {
            store.putBlock(genesis, 0L, true);
            store.putBlock(r1, 0L, false);
            store.putBlock(r2, 0L, false);
            store.putBlock(parent, 1L, false);
            store.putBlock(child, 2L, false);
            store.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE,
                    "sum|" + net.bigtai.core.Utils.HEX.encode(genesis.getHash().getBytes())),
                    ReferenceVerdicts.frameSummary("B|1\n"));
        }

        ServiceBaseCheck base = new ServiceBaseCheck(mock(ServerConfiguration.class), params,
                null, Json.jsonmapper());
        base.handlerRegistry().register(BlockType.BLOCKTYPE_CROSSTANGLE, new ConflictKeyHandler());

        // Node Y has the parent confirmed with its authoritative summary:
        // R1 accepted with its conflict key.
        String keyHash = Sha256Hash.of("conflict:same-conflict-key".getBytes(StandardCharsets.UTF_8))
                .toString();
        storeY.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + net.bigtai.core.Utils.HEX.encode(parent.getHash().getBytes())),
                ReferenceVerdicts.frameSummary("B|1\nW|" + keyHash + "|" + r1.getHash()
                        + "\nA|" + r1.getHash() + "\n"));
        storeY.rewardConfirmed.add(parent.getHash());

        ReferenceVerdicts.Result confirmedParent = ReferenceVerdicts.evaluateForValidation(2L,
                List.of(r2.getHash()), storeY.proxy(), base, parent.getHash(), parent.getHash());
        assertTrue(confirmedParent.isVetoed(r2.getHash()),
                "a confirmed parent's accepted reference vetoes the conflicting child reference");
        assertTrue(confirmedParent.accepted().isEmpty());

        // Node X has the parent unconfirmed and no summary yet. Derivation of
        // the parent's declared references must produce the same veto.
        ReferenceVerdicts.BranchRecorded derived =
                ReferenceVerdicts.recordedOnBranchForValidation(storeX.proxy(), parent.getHash(), base);
        assertTrue(derived.isAccepted(r1.getHash()),
                "the unconfirmed parent's accepted reference must be derived");
        ReferenceVerdicts.Result unconfirmedParent = ReferenceVerdicts.evaluateForValidation(2L,
                List.of(r2.getHash()), storeX.proxy(), base, parent.getHash(), parent.getHash());
        assertTrue(unconfirmedParent.isVetoed(r2.getHash()),
                "the derived unconfirmed parent outcome vetoes the conflicting child reference");
        assertTrue(unconfirmedParent.accepted().isEmpty());
        assertEquals(confirmedParent.accepted(), unconfirmedParent.accepted());
        assertEquals(confirmedParent.vetoed(), unconfirmedParent.vetoed());

        // The shared validation resolution (used by reward validation and
        // solidify selection) must also veto R2 and mark it unaccepted.
        SettlementReferences.BeaconSettlement settlement =
                SettlementReferences.resolveForValidation(Set.of(r2.getHash()), false, 2L,
                        parent.getHash(), storeX.proxy(), base, null);
        assertTrue(settlement.verdict().isVetoed(r2.getHash()));
        assertFalse(settlement.verdict().isAccepted(r2.getHash()));
    }

    private static Block conflictBlock(NetworkParameters params, Block parent, String conflictKey,
            long timeOffset) throws Exception {
        Block block = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), parent.getTimeSeconds() + timeOffset, 0);
        block.setHeight(1L);
        Transaction tx = new Transaction(params);
        tx.setData(conflictKey.getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        Transaction nonceTx = new Transaction(params);
        nonceTx.setData(("nonce:" + timeOffset).getBytes(StandardCharsets.UTF_8));
        block.addTransaction(nonceTx);
        block.invalidateTransactionHashes();
        return block;
    }
}
