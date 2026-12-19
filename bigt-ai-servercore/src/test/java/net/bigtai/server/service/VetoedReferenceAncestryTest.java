package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.SettlementReferences;

/**
 * A declared reference that the shared verdict vetoed at confirmation is not a
 * confirmed block. Raw RewardInfo membership alone treated it as confirmed on
 * the branch, so a later beacon could be rejected for a conflict with a block
 * that never confirmed (and only on nodes that still held its body).
 */
class VetoedReferenceAncestryTest {

    @Test
    void anAncestryReaderIgnoresADeclaredButVetoedReference() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);

        Sha256Hash accepted = Sha256Hash.of("accepted-reference".getBytes(StandardCharsets.UTF_8));
        Sha256Hash vetoed = Sha256Hash.of("vetoed-reference".getBytes(StandardCharsets.UTF_8));
        Block beacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L,
                Set.of(accepted, vetoed));
        store.putBlock(beacon, 1L, true);
        String summaryKey = "sum|" + Utils.HEX.encode(beacon.getHash().getBytes());
        store.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey),
                ReferenceVerdicts.frameSummary(
                        "B|1\nA|" + accepted + "\nL|" + vetoed + "\n"));

        Set<Sha256Hash> confirmed = SettlementReferences.confirmedBlocksOnAncestry(
                beacon.getHash(), store.proxy(), 10);
        assertTrue(confirmed.contains(accepted), "accepted reference is confirmed on the branch");
        assertFalse(confirmed.contains(vetoed),
                "a vetoed reference must not read as confirmed from raw RewardInfo membership");
        assertEquals(-1L, SettlementReferences.confirmationChainlengthOnAncestry(
                vetoed, beacon.getHash(), store.proxy()),
                "a vetoed reference has no confirmation position on this ancestry");
        assertEquals(1L, SettlementReferences.confirmationChainlengthOnAncestry(
                accepted, beacon.getHash(), store.proxy()));

        Set<Sha256Hash> folded = AncestryFold.walk(beacon.getHash(), -1L, store.proxy(), params)
                .confirmedBlocks().keySet();
        assertTrue(folded.contains(accepted));
        assertFalse(folded.contains(vetoed),
                "the ancestry fold must not record a vetoed reference as a confirmed lifecycle block");
    }

    @Test
    void aConfirmedBranchFactStoresOnlyAcceptedReferences() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        Block acceptedBlock = net.bigtai.core.Block.setBlock7(params, genesis.getHash(),
                genesis.getHash(), net.bigtai.core.BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Block vetoedBlock = net.bigtai.core.Block.setBlock7(params, genesis.getHash(),
                genesis.getHash(), net.bigtai.core.BlockType.BLOCKTYPE_TRANSFER.name(), 5, 5);
        Block beacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L,
                Set.of(acceptedBlock.getHash(), vetoedBlock.getHash()));
        store.putBlock(beacon, 1L, true);
        BranchFactTestSupport.recordConfirmed(beacon, List.of(acceptedBlock), store.proxy());

        Set<Sha256Hash> folded = AncestryFold.walk(beacon.getHash(), -1L, store.proxy(), params)
                .confirmedBlocks().keySet();
        assertTrue(folded.contains(acceptedBlock.getHash()),
                "accepted reference is part of the confirmed branch fact");
        assertFalse(folded.contains(vetoedBlock.getHash()),
                "a vetoed reference must not be stored as an accepted fact reference");
    }

    @Test
    void unwindingABeaconDropsItsReferenceOutcomeSummary() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        Block beacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L, Set.of());
        store.putBlock(beacon, 1L, true);
        String beaconHex = Utils.HEX.encode(beacon.getHash().getBytes());
        String summaryKey = "sum|" + beaconHex;
        String outcomeKey = beaconHex + "|L|abc|" + Sha256Hash.of("x".getBytes());
        store.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey),
                new byte[] { 'L', '|', 'x' });
        store.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, outcomeKey),
                new byte[] { 1 });

        StakeService.clearBranchEffectFactsForBeacon(beacon.getHash(), store.proxy());

        assertFalse(store.pos.containsKey(BranchTestStore.key(
                ReferenceVerdicts.OUTCOME_SERVICE, summaryKey)),
                "an unwound beacon's branch summary must be removed");
        assertFalse(store.pos.containsKey(BranchTestStore.key(
                ReferenceVerdicts.OUTCOME_SERVICE, outcomeKey)),
                "an unwound beacon's per-reference outcome rows must be removed");
    }
}
