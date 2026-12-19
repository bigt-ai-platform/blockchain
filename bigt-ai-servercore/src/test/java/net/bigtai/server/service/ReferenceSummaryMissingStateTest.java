package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.SettlementReferences;

/**
 * Missing or corrupt reference-outcome side state is missing chain state and
 * must defer. Only an explicitly selected legacy mode may treat an absent
 * summary as "no vetoes".
 */
class ReferenceSummaryMissingStateTest {

    @Test
    void missingSummaryDefersEveryAncestryReaderInsteadOfAcceptingAllDeclared() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);

        Sha256Hash accepted = Sha256Hash.of("accepted".getBytes(StandardCharsets.UTF_8));
        Sha256Hash vetoed = Sha256Hash.of("vetoed".getBytes(StandardCharsets.UTF_8));
        Block beacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L,
                Set.of(accepted, vetoed));
        store.putBlock(beacon, 1L, true);
        String summaryKey = "sum|" + Utils.HEX.encode(beacon.getHash().getBytes());
        store.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey),
                ReferenceVerdicts.frameSummary(
                        "B|1\nA|" + accepted + "\nL|" + vetoed + "\n"));

        // Sanity: with the explicit summary, the veto is honoured.
        assertEquals(Set.of(accepted), ReferenceVerdicts.acceptedReferencesOnBeacon(
                store.proxy(), beacon.getHash(), List.of(accepted, vetoed)));

        // Remove the confirmed beacon's side row.
        store.pos.remove(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey));

        assertThrows(VerificationException.MissingDependencyException.class,
                () -> ReferenceVerdicts.acceptedReferencesOnBeacon(
                        store.proxy(), beacon.getHash(), List.of(accepted, vetoed)),
                "missing summary must defer, never return every declared reference");
        assertThrows(VerificationException.class,
                () -> SettlementReferences.confirmedBlocksOnAncestry(
                        beacon.getHash(), store.proxy(), 10),
                "confirmed-ancestry membership must defer on missing summary");
        assertThrows(VerificationException.class,
                () -> SettlementReferences.confirmationChainlengthOnAncestry(
                        vetoed, beacon.getHash(), store.proxy()),
                "confirmation position must defer on missing summary");
        assertThrows(VerificationException.class,
                () -> AncestryFold.walk(beacon.getHash(), -1L, store.proxy(), params),
                "the ancestry fold must defer on missing summary");

        // Legacy behavior is selectable explicitly and never inferred.
        assertEquals(Set.of(accepted, vetoed), ReferenceVerdicts.acceptedReferencesOnBeaconLegacy(
                store.proxy(), beacon.getHash(), List.of(accepted, vetoed)));
    }

    @Test
    void corruptSummaryDefersInsteadOfDroppingTheLosingEntry() throws Exception {
        BranchTestStore store = new BranchTestStore(TestParams.get());
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(TestParams.get());
        store.putBlock(genesis, 0L, true);
        Sha256Hash ref = Sha256Hash.of("ref".getBytes(StandardCharsets.UTF_8));
        Block beacon = BranchFactTestSupport.beacon(TestParams.get(), genesis, genesis.getHash(), 1L,
                Set.of(ref));
        store.putBlock(beacon, 1L, true);
        String summaryKey = "sum|" + Utils.HEX.encode(beacon.getHash().getBytes());
        store.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey),
                ReferenceVerdicts.frameSummary("B|1\nL|not-a-hash\n"));

        assertThrows(TransientCheckException.class,
                () -> ReferenceVerdicts.acceptedReferencesOnBeacon(
                        store.proxy(), beacon.getHash(), List.of(ref)),
                "a malformed losing line must not silently turn the veto into acceptance");
    }

    @Test
    void zeroByteSummaryDefersEveryAncestryReader() throws Exception {
        assertCorruptSummaryDefers(new byte[0]);
    }

    @Test
    void summaryTruncatedAfterAcceptedLineDefersEveryAncestryReader() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = baseStore(params);
        Block beacon = lastBeacon(store);
        String summaryKey = "sum|" + Utils.HEX.encode(beacon.getHash().getBytes());
        String accepted = Sha256Hash.of("accepted".getBytes(StandardCharsets.UTF_8)).toString();
        String vetoed = Sha256Hash.of("vetoed".getBytes(StandardCharsets.UTF_8)).toString();
        byte[] truncated = ("B|1\nA|" + accepted + "\n")
                .getBytes(StandardCharsets.UTF_8);
        assertCorruptSummaryDefers(truncated, store, params, summaryKey);
    }

    @Test
    void aLineBoundaryTruncatedSummaryDefersChildVerificationAndOutcomeRecording() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        Sha256Hash winner = Sha256Hash.of("winner".getBytes(StandardCharsets.UTF_8));
        Sha256Hash vetoed = Sha256Hash.of("vetoed".getBytes(StandardCharsets.UTF_8));
        Sha256Hash conflictKey = Sha256Hash.of("conflict".getBytes(StandardCharsets.UTF_8));
        Block parent = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L,
                Set.of(winner, vetoed));
        store.putBlock(parent, 1L, true);
        Block child = BranchFactTestSupport.beacon(params, parent, parent.getHash(), 2L,
                Set.of(vetoed));
        store.putBlock(child, 2L, false);
        String parentKey = "sum|" + Utils.HEX.encode(parent.getHash().getBytes());
        String body = "B|1\n" + "W|ck|" + winner + "\n" + "A|" + winner + "\n"
                + "F|" + winner + "|7\n" + "L|" + vetoed + "\n";

        // Sanity: the complete framed summary honours the inherited veto.
        store.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, parentKey),
                ReferenceVerdicts.frameSummary(body));
        ReferenceVerdicts.Result healthy = ReferenceVerdicts.evaluate(2L, List.of(vetoed),
                store.proxy(), null, parent.getHash(), parent.getHash());
        assertEquals(Set.of(), healthy.accepted());
        assertEquals(Set.of(vetoed), healthy.vetoed());

        // Every line-boundary prefix that drops the terminal sentinel (or
        // drops later losing entries) must defer instead of accepting the
        // previously vetoed reference.
        String[] prefixes = new String[] {
                "B|1\n",
                "B|1\nW|ck|" + winner + "\n",
                "B|1\nW|ck|" + winner + "\nA|" + winner + "\n",
                "B|1\nW|ck|" + winner + "\nA|" + winner + "\nF|" + winner + "|7\n",
                body
        };
        for (String prefix : prefixes) {
            store.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, parentKey),
                    prefix.getBytes(StandardCharsets.UTF_8));
            assertThrows(TransientCheckException.class,
                    () -> ReferenceVerdicts.evaluate(2L, List.of(vetoed), store.proxy(), null,
                            parent.getHash(), parent.getHash()),
                    "a summary truncated at a line boundary must defer child verification");
            String childKey = "sum|" + Utils.HEX.encode(child.getHash().getBytes());
            store.pos.remove(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, childKey));
            ReferenceVerdicts.Result empty = ReferenceVerdicts.evaluate(2L, List.of(),
                    store.proxy(), null, parent.getHash(), parent.getHash());
            assertThrows(TransientCheckException.class,
                    () -> ReferenceVerdicts.recordOutcomes(store.proxy(), child.getHash(),
                            parent.getHash(), empty),
                    "recording a child must also reject the truncated parent summary");
            assertThrows(TransientCheckException.class,
                    () -> ReferenceVerdicts.acceptedReferencesOnBeacon(
                            store.proxy(), parent.getHash(), List.of(winner, vetoed)),
                    "ancestry readers must defer on the truncated parent summary");
        }
    }

    private BranchTestStore baseStore(NetworkParameters params) throws Exception {
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        Sha256Hash accepted = Sha256Hash.of("accepted".getBytes(StandardCharsets.UTF_8));
        Sha256Hash vetoed = Sha256Hash.of("vetoed".getBytes(StandardCharsets.UTF_8));
        Block beacon = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L,
                Set.of(accepted, vetoed));
        store.putBlock(beacon, 1L, true);
        return store;
    }

    private Block lastBeacon(BranchTestStore store) {
        for (Block b : store.blocks.values()) {
            if (b.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_BEACON) {
                return b;
            }
        }
        throw new AssertionError("no beacon in fixture");
    }

    private void assertCorruptSummaryDefers(byte[] payload) throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = baseStore(params);
        Block beacon = lastBeacon(store);
        String summaryKey = "sum|" + Utils.HEX.encode(beacon.getHash().getBytes());
        assertCorruptSummaryDefers(payload, store, params, summaryKey);
    }

    private void assertCorruptSummaryDefers(byte[] payload, BranchTestStore store,
            NetworkParameters params, String summaryKey) throws Exception {
        Block beacon = lastBeacon(store);
        Sha256Hash accepted = Sha256Hash.of("accepted".getBytes(StandardCharsets.UTF_8));
        Sha256Hash vetoed = Sha256Hash.of("vetoed".getBytes(StandardCharsets.UTF_8));
        store.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey), payload);

        assertThrows(TransientCheckException.class,
                () -> ReferenceVerdicts.acceptedReferencesOnBeacon(
                        store.proxy(), beacon.getHash(), List.of(accepted, vetoed)),
                "an empty or cleanly truncated summary must not read as all references accepted");
        assertThrows(TransientCheckException.class,
                () -> SettlementReferences.confirmedBlocksOnAncestry(
                        beacon.getHash(), store.proxy(), 10),
                "confirmed-ancestry membership must defer on an incomplete summary");
        assertThrows(TransientCheckException.class,
                () -> SettlementReferences.confirmationChainlengthOnAncestry(
                        vetoed, beacon.getHash(), store.proxy()),
                "confirmation position must defer on an incomplete summary");
        assertThrows(TransientCheckException.class,
                () -> AncestryFold.walk(beacon.getHash(), -1L, store.proxy(), params),
                "the ancestry fold must defer on an incomplete summary");
    }
}
