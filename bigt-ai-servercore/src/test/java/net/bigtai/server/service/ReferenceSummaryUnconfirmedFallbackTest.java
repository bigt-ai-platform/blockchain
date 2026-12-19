package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.SettlementReferences;

/**
 * A confirmed beacon with a missing outcome summary is missing chain state and
 * defers. An unconfirmed beacon with declared references has not materialized
 * its accepted/vetoed/deferred outcomes either: its raw declared set is never
 * treated as confirmed by ancestry/active-set readers. Such a reader must
 * obtain the parent's authoritative summary or defer, so two nodes cannot
 * derive different active sets or reward splits depending on parent status.
 */
class ReferenceSummaryUnconfirmedFallbackTest {

    @Test
    void anUnconfirmedBeaconWithDeclaredReferencesDefersAncestryReaders() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);

        Sha256Hash accepted = Sha256Hash.of("candidate-accepted".getBytes(StandardCharsets.UTF_8));
        Sha256Hash vetoed = Sha256Hash.of("candidate-vetoed".getBytes(StandardCharsets.UTF_8));
        Block parent = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L,
                Set.of(accepted, vetoed));
        // Pre-adoption: block bytes exist, but the beacon is not confirmed and has
        // no refout summary row yet.
        store.putBlock(parent, 1L, false);

        assertThrows(VerificationException.MissingDependencyException.class,
                () -> ReferenceVerdicts.acceptedReferencesOnBranch(
                        store.proxy(), parent.getHash(), List.of(accepted, vetoed)),
                "an unconfirmed beacon with declared references has no authoritative summary yet");
        assertThrows(VerificationException.MissingDependencyException.class,
                () -> ReferenceVerdicts.acceptedReferencesOnBeacon(
                        store.proxy(), parent.getHash(), List.of(accepted, vetoed)),
                "the strict confirmed-beacon reader also defers without a summary");

        // The cumulative branch position at an unconfirmed parent with its own
        // declared references is NOT authoritative: its accepted/vetoed/
        // deferred/fee outcomes are not materialized yet, so reading it defers.
        assertThrows(VerificationException.MissingDependencyException.class,
                () -> ReferenceVerdicts.recordedOnBranch(store.proxy(), parent.getHash()),
                "an unconfirmed parent with declared references must not be skipped");

        // Evaluating or recording a child on that parent likewise defers
        // instead of silently dropping the parent's own reference outcomes.
        Block child = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        child.invalidateTransactionHashes();
        store.putBlock(child, 0L, false);
        assertThrows(VerificationException.MissingDependencyException.class,
                () -> ReferenceVerdicts.evaluate(2L, List.of(child.getHash()),
                        store.proxy(), null, parent.getHash(), parent.getHash()),
                "a child reference cannot be evaluated past an unsettled parent");
        ReferenceVerdicts.Result empty = ReferenceVerdicts.evaluate(2L, List.of(),
                store.proxy(), null, parent.getHash(), parent.getHash());
        assertThrows(TransientCheckException.class,
                () -> ReferenceVerdicts.recordOutcomes(store.proxy(), BranchFactTestSupport.beacon(
                        params, parent, parent.getHash(), 2L, Set.of(child.getHash())).getHash(),
                        parent.getHash(), empty),
                "recording a child summary cannot skip the parent's own outcomes");

        // Ancestry readers must not read the unconfirmed parent's raw declared
        // references as confirmed membership: they defer until its summary is
        // materialized.
        assertThrows(VerificationException.MissingDependencyException.class,
                () -> SettlementReferences.confirmedBlocksOnAncestry(
                        parent.getHash(), store.proxy(), 10),
                "confirmed-ancestry readers must defer on an unsettled unconfirmed parent");

        // An unconfirmed parent that declared NO references contributes no
        // outcomes, so child evaluation/recording still works without waiting.
        Block emptyParent = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 2L, Set.of());
        store.putBlock(emptyParent, 2L, false);
        Block childOnEmpty = BranchFactTestSupport.beacon(params, emptyParent, emptyParent.getHash(), 3L,
                Set.of(child.getHash()));
        store.putBlock(childOnEmpty, 3L, false);
        ReferenceVerdicts.Result verdict = ReferenceVerdicts.evaluate(3L, List.of(child.getHash()),
                store.proxy(), null, emptyParent.getHash(), emptyParent.getHash());
        assertTrue(verdict.accepted().contains(child.getHash()),
                "a child reference can be evaluated on an unconfirmed empty parent");
        ReferenceVerdicts.recordOutcomes(store.proxy(), childOnEmpty.getHash(),
                emptyParent.getHash(), verdict);
    }

    @Test
    void aConfirmedBeaconWithMissingSummaryStillDefersEvenWithBranchFallbackEnabled() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        Sha256Hash ref = Sha256Hash.of("confirmed-ref".getBytes(StandardCharsets.UTF_8));
        Block confirmed = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L,
                Set.of(ref));
        store.putBlock(confirmed, 1L, true);

        assertThrows(VerificationException.MissingDependencyException.class,
                () -> ReferenceVerdicts.acceptedReferencesOnBranch(
                        store.proxy(), confirmed.getHash(), List.of(ref)),
                "a CONFIRMED beacon missing its summary must never fail open");
    }
}
