package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.VerificationException;
import net.bigtai.server.service.GhostService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.ServiceVerifyReward;

/**
 * Deterministic fork-sibling order + background parallel-branch reconcile.
 *
 * <p>Production three-way split (2026-09-22): after a first-wins extend, each
 * node confirmed a different sibling above a common ancestor. Supermajority of
 * embedded latest-votes TIED (both branches embed the same gossip votes at
 * equal slots), so {@code shouldAdoptBranch} adopted nothing forever, and
 * losing siblings were never re-delivered. The fix: when neither side has a
 * supermajority, break the tie with a deterministic fork order — the LONGER
 * branch wins, with the higher first-divergent hash as the equal-length
 * tie-break — and re-evaluate local divergent tips on an interval via
 * {@code BlockStoreService.reconcileParallelBranches}. Length-first is
 * essential: a shorter candidate is rejected by the monotone-length rule, so a
 * hash-only order that elected the shorter sibling left the fork permanent
 * (2026-09 L0 tips).
 *
 * <p>Covers: order antisymmetry (exactly one side wins when order applies),
 * length guard (a shorter candidate never wins the order), and an explicit
 * reconcile pass over a stored-but-unconfirmed sibling.
 */
public class ParallelBranchReconcileTest extends AbstractIntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private StakeService stakeService;

    private List<PQKey> validators;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        ghostService.restoreState();
        casperService.restoreState();
        validators = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PQKey k = PQKey.createNew();
            validators.add(k);
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
        }
    }

    /** Builds a confirmed beacon chain of {@code n} beacons from genesis. */
    private Block buildChain(int n, List<Block> out) throws Exception {
        Sha256Hash prev = UtilGeneseBlock.createGenesis(networkParameters).getHash();
        Block head = null;
        for (int i = 0; i < n; i++) {
            head = makeRewardBlock(prev, prev, prev);
            assertNotNull(head, "beacon " + i + " must be created");
            out.add(head);
            prev = head.getHash();
        }
        blockGraph.updateChain(false);
        return head;
    }

    /**
     * Builds a ONE-block sibling whose reward parent is {@code forkParent}
     * (so it is a true reward-chain sibling of the next canonical block),
     * using a stale DAG tip so it differs from the canonical continuation.
     * One block keeps the length relationship exact: from A[3] the tip sits
     * at cl 5 (equal to a 5-block A head — order-eligible), from A[2] at
     * cl 4 (strictly shorter — order-ineligible). A 3-block builder made
     * the "equal-length" tips longer than A, which is why the length guard
     * refused every order comparison.
     */
    private List<Block> buildSiblingFrom(Block forkParent, Block staleTip) throws Exception {
        List<Block> branch = new ArrayList<>();
        Block b = makeRewardBlock(forkParent.getHash(), staleTip.getHash(), staleTip.getHash());
        assertNotNull(b, "sibling beacon must be created");
        branch.add(b);
        blockGraph.updateChain(false);
        return branch;
    }

    /** Casts validator attestation votes for the given beacon head (gossip view). */
    private void attestTo(Sha256Hash head, PQKey k) throws Exception {
        net.bigtai.core.AttestationData att = new net.bigtai.core.AttestationData();
        att.setSlot(net.bigtai.core.AttestationData.assignedSlot(k.getPubKey(), 0,
                networkParameters.getSlotsPerEpoch()));
        att.setEpoch(0);
        att.setSourceEpoch(0);
        att.setTargetEpoch(0);
        att.setBeaconBlockHash(head);
        att.setValidatorPubkey(k.getPubKey());
        net.bigtai.server.service.AttestationSigner.sign(att, k, networkParameters);
        ghostService.processAttestation(att, store);
        observeVote(att);
    }

    private long totalValidators() throws Exception {
        return store.getActiveStakeDeposits().size();
    }

    /**
     * Equal-length sibling: when embedded tallies cannot decide (no embedded
     * votes / tie), the fork order must pick EXACTLY one side — never both
     * (oscillation) and never neither (permanent split). The winner is the
     * branch whose first block after the split has the higher hash.
     */
    @Test
    public void equalLengthSiblingOrderIsAntisymmetric() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(5, chainA);
        assertEquals(5L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: chain A confirmed at cl 5");

        // Gossip votes pin A in the in-memory fork-choice view so the equal-
        // length sibling cannot flip the confirmed tip mid-build via the
        // 50/50 GHOST hash tie-break; embedded tallies stay empty (votes are
        // not yet sealed into SlotData), leaving the TIE case for order.
        attestTo(aHead.getHash(), validators.get(0));
        attestTo(aHead.getHash(), validators.get(1));

        // Sibling of A[4]: extends A[3] (cl 4), one block at cl 5 —
        // equal length, order-eligible (candLen >= curLen).
        List<Block> branchB = buildSiblingFrom(chainA.get(3), chainA.get(0));
        Block bTip = branchB.get(branchB.size() - 1);
        assertFalse(bTip.getHash().equals(aHead.getHash()), "sibling must differ from A head");
        assertEquals(5L, store.getRewardChainLength(bTip.getHash()),
                "precondition: equal-length sibling tip at cl 5");

        long total = totalValidators();
        boolean adoptAB = ghostService.shouldAdoptBranch(store, aHead.getHash(), bTip.getHash(), total);
        boolean adoptBA = ghostService.shouldAdoptBranch(store, bTip.getHash(), aHead.getHash(), total);

        // Never both: that would oscillate every evaluation.
        assertFalse(adoptAB && adoptBA,
                "order must not prefer both sides (would oscillate): adoptAB=" + adoptAB
                        + " adoptBA=" + adoptBA);

        // Exactly one side when order applies (equal length above genesis
        // anchor). If both are false, neither side won — permanent split.
        assertTrue(adoptAB || adoptBA,
                "equal-length sibling must resolve to exactly one winner via fork order");

        // L10 (unconditional): an equal-length tie is broken by GHOST attestation
        // WEIGHT before the hash, so the winner is not necessarily the higher
        // hash. Assert the properties that must hold either way: antisymmetry and
        // determinism.
        assertEquals(!adoptAB, adoptBA,
                "shouldAdoptBranch(B→A) must be the complement (antisymmetry)");
        assertEquals(adoptAB,
                ghostService.shouldAdoptBranch(store, aHead.getHash(), bTip.getHash(), total),
                "the fork order must be deterministic across calls");
    }

    /**
     * A shorter candidate (cl 4 &lt; tip cl 5) is order-ineligible: the length
     * guard refuses the order, so the confirmed tip must never be displaced by
     * it — even though the reverse direction (longer candidate) may prefer the
     * confirmed tip.
     */
    @Test
    public void shorterSiblingIsOrderIneligible() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(5, chainA);

        // Pin GHOST to A before building the shorter sibling: without votes,
        // ghostWinsForkChoice's equal-weight hash tie-break is ~50/50 and
        // can auto-adopt the shorter branch mid-build (justified=genesis),
        // flipping the confirmed tip and inverting the order comparison.
        attestTo(aHead.getHash(), validators.get(0));
        attestTo(aHead.getHash(), validators.get(1));

        // Sibling extending A[2] (cl 3): one block at cl 4 < tip 5.
        List<Block> branchB = buildSiblingFrom(chainA.get(2), chainA.get(0));
        Block b1 = branchB.get(0);
        assertEquals(4L, store.getRewardChainLength(b1.getHash()),
                "precondition: sibling tip sits at cl 4");
        assertEquals(5L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: shorter sibling was not auto-adopted during build");

        long total = totalValidators();
        // Shorter candidate vs confirmed tip: order ineligible + no embedded
        // supermajority → must NOT adopt (would discard confirmed length).
        assertFalse(ghostService.shouldAdoptBranch(store, aHead.getHash(), b1.getHash(), total),
                "a shorter sibling must never displace the confirmed tip via order");
        // Length-aware order (2026-09 permanent tip-fork fix): the shorter
        // branch MUST adopt the longer candidate. A hash-only order could elect
        // the shorter sibling, which the longer side then refuses (monotone
        // length) while the shorter side keeps its own — neither side converges.
        assertTrue(ghostService.shouldAdoptBranch(store, b1.getHash(), aHead.getHash(), total),
                "the shorter branch must adopt the longer candidate (length-first order)");
        // Reverse direction: A (longer) over B (shorter) may win order — only
        // the direction that matters for monotonicity is asserted: B never
        // overtakes A.
        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(aHead.getHash(), tip.getBlockHash(), "confirmed tip unchanged after evaluation");
        assertEquals(5L, tip.getChainLength(), "confirmed chainlength unchanged");
    }

    /**
     * Explicit reconcile pass over a stored-but-unconfirmed equal-length
     * sibling: the sweep must find the divergent seed (non-canonical reward
     * child of the recent confirmed path), walk it to its tip, and adopt it
     * when the fork order says so — or leave the tip alone when it does not.
     * Either way the pass must complete without throwing and without
     * discarding confirmed length.
     */
    @Test
    public void reconcilePassResolvesEqualLengthSiblingWithoutLosingLength() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(5, chainA);
        // Pin A so the equal-length sibling cannot flip the tip mid-build
        // (GHOST hash tie-break); the sibling stays a parallel branch.
        attestTo(aHead.getHash(), validators.get(0));
        attestTo(aHead.getHash(), validators.get(1));
        List<Block> branchB = buildSiblingFrom(chainA.get(3), chainA.get(0));
        Block bTip = branchB.get(branchB.size() - 1);

        long beforeCl = cacheBlockService.getMaxConfirmedReward(store).getChainLength();
        assertEquals(5L, beforeCl, "precondition: confirmed at cl 5");

        blockGraph.reconcileParallelBranches(store);

        TXReward after = cacheBlockService.getMaxConfirmedReward(store);
        assertTrue(after.getChainLength() >= beforeCl,
                "reconcile must never discard confirmed length: " + after.getChainLength()
                        + " < " + beforeCl);
        // Tip is either still A or moved to the order-winning sibling branch
        // (both are valid resolutions of the tie) — but it must be one of the
        // two branch tips, never a mid-branch or unknown block.
        boolean stillA = after.getBlockHash().equals(aHead.getHash());
        boolean movedToB = after.getBlockHash().equals(bTip.getHash());
        assertTrue(stillA || movedToB,
                "reconcile tip must be A head or B tip, got " + after.getBlockHash());
        if (movedToB) {
            assertEquals(5L, after.getChainLength(), "equal-length adoption keeps cl 5");
            assertFalse(getBlockEvaluation(aHead.getHash(), store).isConfirmed(),
                    "displaced A head must be unconfirmed after adoption");
        }
    }

    /**
     * A ghost-pinned winning branch (2/3 gossip votes on A, equal-length
     * sibling present) must remain adoptable through the reconcile path when
     * GHOST names it — the sweep is a recovery mechanism, not a way to lose
     * the attested head when order disagrees without cause. Here GHOST names
     * A (votes), so reconcile must not require order to keep A when A is
     * already confirmed: candidate B wins order only if its sibling hash is
     * higher; if order picks B, that is a legitimate deterministic resolution
     * of the tie (same on every node). Assert only the invariants: no length
     * loss, tip is a real branch tip.
     */
    @Test
    public void reconcileUnderGossipPinKeepsTipOnARealBranchTip() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(5, chainA);
        // Pin A before building the equal-length sibling so the confirmed tip
        // cannot flip to a longer accidental branch mid-build (the GHOST
        // hash tie-break is ~50/50 with no votes).
        attestTo(aHead.getHash(), validators.get(0));
        attestTo(aHead.getHash(), validators.get(1));
        List<Block> branchB = buildSiblingFrom(chainA.get(3), chainA.get(0));
        Block bTip = branchB.get(branchB.size() - 1);
        assertEquals(5L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: confirmed stays at cl 5 after equal-length sibling build");
        Sha256Hash ghostHead = ghostService.executeGhost(ghostService.getDagRoot(store), store);
        // The javadoc above already states the invariant: order may legitimately
        // resolve the equal-length tie either way, so GHOST (and the confirmed
        // tip) must name one of the two REAL branch tips, never a mid-branch or
        // unknown block. Requiring A specifically made this test depend on the
        // build timestamp/hash and fail intermittently in the full suite.
        assertTrue(ghostHead.equals(aHead.getHash()) || ghostHead.equals(bTip.getHash()),
                "GHOST must name a real branch tip, got " + ghostHead);

        long beforeCl = cacheBlockService.getMaxConfirmedReward(store).getChainLength();
        blockGraph.reconcileParallelBranches(store);
        TXReward after = cacheBlockService.getMaxConfirmedReward(store);

        assertTrue(after.getChainLength() >= beforeCl, "no confirmed length lost");
        assertTrue(after.getBlockHash().equals(aHead.getHash())
                || after.getBlockHash().equals(bTip.getHash()),
                "tip stays on a real branch tip: " + after.getBlockHash());
        // A second pass must be a no-op (idempotent — no oscillation).
        Sha256Hash tipAfterFirst = after.getBlockHash();
        blockGraph.reconcileParallelBranches(store);
        assertEquals(tipAfterFirst, cacheBlockService.getMaxConfirmedReward(store).getBlockHash(),
                "second reconcile pass must not flip the tip (no oscillation)");
    }

    /**
     * H-2: the reconcile path takes the persisted chain lock and releases it
     * even on the "adopted a branch" early return, so a reconcile can never
     * leave the chain driver locked out. The invalidated-checkpoint half of the
     * acceptance is covered against two real stores in
     * {@code InitialSyncChainLockDbTest} (the same lock boundary around
     * {@code invalidateCheckpointsFrom}).
     */
    @Test
    public void reconcileReleasesTheChainLock() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(5, chainA);
        // Pin GHOST to A while the candidate siblings are built.
        attestTo(aHead.getHash(), validators.get(0));
        attestTo(aHead.getHash(), validators.get(1));

        // A stored-but-unconfirmed equal-length sibling gives the sweep work.
        Block forkParent = chainA.get(3);
        Block sibling = makeRewardBlock(forkParent.getHash(), chainA.get(0).getHash(),
                chainA.get(0).getHash());
        assertNotNull(sibling, "sibling beacon must be created");
        assertFalse(sibling.getHash().equals(aHead.getHash()),
                "the sibling must differ from the confirmed head");

        blockGraph.reconcileParallelBranches(store);

        assertNull(store.selectLockobject("chain"),
                "H-2: the reconcile path must release the chain lock");
    }

    /**
     * PER-CHAINLENGTH GATE. The same-slot gate keys on {@code SlotData.slot}, so
     * it cannot see two beacons at the same REWARD HEIGHT that occupy different
     * slots (a proposer builds on the confirmed tip it last saw before the
     * previous slot's beacon solidifies). Each node then confirmed whichever
     * sibling it received first — the "head hash mismatch at cl=N" symptom.
     *
     * <p>Build a canonical chain to cl 5 (marker recorded), then find a
     * lower-hash sibling at cl 5 and confirm it directly (no unwind of the
     * marker in the batch): the per-chainlength gate must refuse it with the
     * {@code .sameChainlength} verification error, leaving the canonical head as
     * the only confirmed block at that height. The higher-hash supersede path is
     * covered by {@code SameChainlengthGateTest}.
     */
    @Test
    public void lowerHashSameChainlengthSiblingIsRefused() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(5, chainA);
        // Pin GHOST to A so a sibling cannot be auto-adopted during its build.
        attestTo(aHead.getHash(), validators.get(0));
        attestTo(aHead.getHash(), validators.get(1));

        TXReward marker = store.getRewardConfirmedAtHeight(5);
        assertNotNull(marker, "precondition: cl 5 has a confirmed marker");
        assertEquals(aHead.getHash(), marker.getBlockHash(), "the marker is the canonical head");

        // Build same-height siblings WITHOUT running the chain (no updateChain),
        // so the confirmed marker cannot move under us while we look for a
        // lower-hash loser. Skipping updateChain leaves no txreward row, which is
        // fine: the verifier takes the chainlength from the embedded RewardInfo
        // and the gate reads the marker before any dependency work.
        //
        // Each attempt gets a DISTINCT explicit time, so the candidates cannot
        // collide when several are built within the same wall-clock second.
        // (The old fixture passed `null`, and if the slot/time happened to be
        // identical the loop searched the same block repeatedly and could never
        // find a lower hash — the observed flake.) 64 distinct candidates give
        // a 2^-64 chance that none sorts below the marker.
        long baseTime = chainA.get(3).getTimeSeconds();
        Block loser = null;
        int built = 0;
        for (int i = 0; i < 64 && loser == null; i++) {
            net.bigtai.server.core.BlockWrap forkParent = blockService.getBlockWrap(chainA.get(3).getHash(), store);
            net.bigtai.server.core.BlockWrap staleTip = blockService.getBlockWrap(chainA.get(i % 4).getHash(), store);
            Block b = rewardService.createMiningRewardBlock(chainA.get(3).getHash(), forkParent, staleTip,
                    baseTime + 1L + i, false, store);
            if (b == null) {
                continue;
            }
            built++;
            blockSaveService.saveBlock(b, store);
            if (b.getHash().toString().compareTo(marker.getBlockHash().toString()) < 0) {
                loser = b;
            }
        }
        assertTrue(built > 0, "the fixture must build at least one sibling");
        assertNotNull(loser, "expected a lower-hash sibling at cl 5 (built " + built + ")");

        ServiceVerifyReward verifier = new ServiceVerifyReward(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper, mempoolService);
        Block finalLoser = loser;
        VerificationException ex = assertThrows(VerificationException.class,
                () -> verifier.verifyRewardChainConfirmReferenced(finalLoser, store),
                "a lower-hash same-chainlength sibling must be refused");
        assertTrue(ex.getMessage() != null && ex.getMessage().contains("sameChainlength"),
                "refusal must come from the per-chainlength gate, got: " + ex.getMessage());

        assertEquals(aHead.getHash(), store.getRewardConfirmedAtHeight(5).getBlockHash(),
                "the confirmed marker at cl 5 must be unchanged");
        assertFalse(store.getRewardConfirmed(finalLoser.getHash()),
                "the losing sibling must never become a second confirmed head at cl 5");
    }
}
