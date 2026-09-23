package net.bigtangle.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.RewardInfo;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.TXReward;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.server.service.StakeService;
import net.bigtangle.server.service.base.ServiceVerifyReward;

/**
 * Regression for the 2026-09-20 live L0 wedge: a node stuck behind its peers
 * whose winning beacon was VALID but locally unsolid rejected it as
 * non-retryable and — in builds carrying the fork-choice quarantine —
 * permanently quarantined it, freezing the node behind a beacon the rest of
 * the mesh had already confirmed.
 *
 * <p>Covers the P1 acceptance path beyond
 * {@code ServiceVerifyRewardRetryableTest} (which checks only the static
 * classifier): the real {@code handleNewBestChain} path must defer (return
 * null, retryable) with no unwind and no quarantine when the winner cannot
 * connect yet, and must adopt the branch — without quarantining it — once
 * the dependency is available.
 *
 * <p>Note: the branch is driven through {@code handleNewBestChain} directly,
 * bypassing fork-choice length comparison (length-based winner selection is
 * covered by {@code ReorgFinalityGuardIT} / {@code AttestationStallReproIT}).
 * Votes pin the adopted branch for the stability check, mirroring the
 * attested adoption in production.
 */
public class UnsolidWinnerRetryIT extends AbstractIntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private StakeService stakeService;

    private List<PQKey> validators;

    private ServiceVerifyReward verifier;
    private List<String> hookEvents;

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
        verifier = new ServiceVerifyReward(serverConfiguration, networkParameters, cacheBlockService, jsonmapper);
        hookEvents = Collections.synchronizedList(new ArrayList<>());
        verifier.setReconnectHook(hookEvents::add);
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
     * Builds a shorter sibling branch (3 beacons from an older point of
     * chainA, tip at cl 5 below chain A's cl 6). The caller must pin GHOST
     * to chain A first (attestTo aHead): without votes,
     * ghostWinsForkChoice's equal-weight hash tie-break is ~50/50 and can
     * auto-adopt the shorter sibling mid-build (justified=genesis opens the
     * shorter-justified path), which would break the "sibling stays
     * unconfirmed until driven" precondition.
     */
    private List<Block> buildSiblingBranch(List<Block> chainA) throws Exception {
        Sha256Hash staleTip = chainA.get(0).getHash();
        Sha256Hash prev = chainA.get(1).getHash();
        List<Block> branch = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Block b = makeRewardBlock(prev, staleTip, staleTip);
            assertNotNull(b, "branch beacon " + i + " must be created");
            branch.add(b);
            prev = b.getHash();
        }
        blockGraph.updateChain(false);
        return branch;
    }

    /** Casts 2/3 attestation votes for the given beacon head (pins the branch). */
    private void attestTo(Sha256Hash head) throws Exception {
        for (int i = 0; i < 2; i++) {
            PQKey k = validators.get(i);
            net.bigtangle.core.AttestationData att = new net.bigtangle.core.AttestationData();
            att.setSlot(1);
            att.setEpoch(0);
            att.setSourceEpoch(0);
            att.setTargetEpoch(0);
            att.setBeaconBlockHash(head);
            att.setValidatorPubkey(k.getPubKey());
            att.setBlsPubkey(net.bigtangle.server.service.RandaoService.blsPubkey(k));
            att.setSignature(net.bigtangle.server.service.RandaoService.blsSign(k, att.getMessageHash().getBytes()));
            ghostService.processAttestation(att, store);
        }
    }

    private void assertTip(Sha256Hash hash, long chainlength, String what) throws Exception {
        TXReward tip = store.getMaxConfirmedReward();
        assertEquals(hash, tip.getBlockHash(), what + ": confirmed head");
        assertEquals(chainlength, tip.getChainLength(), what + ": confirmed chainlength");
    }

    /**
     * A winning beacon naming a dependency that is absent locally must defer
     * BEFORE unwinding: null return (retryable), no probe-pass, no unwind, no
     * quarantine, old head intact. This is the never-unwind-into-a-hole guard.
     */
    @Test
    public void missingDependencyDefersBeforeUnwind() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(6, chainA);
        assertTip(aHead.getHash(), 6L, "precondition: chain A confirmed");

        // Sibling winner whose reference set names a block that was never
        // synced (present nowhere locally).
        net.bigtangle.server.core.BlockWrap trunkWrap = blockService.getBlockWrap(chainA.get(0).getHash(), store);
        net.bigtangle.server.core.BlockWrap branchWrap = blockService.getBlockWrap(chainA.get(0).getHash(), store);
        Block winner = rewardService.createMiningRewardBlock(chainA.get(1).getHash(), trunkWrap, branchWrap, false,
                store);
        assertNotNull(winner, "winner beacon must be created");
        Sha256Hash absent = Sha256Hash.of("never-synced-dependency".getBytes());
        RewardInfo ri = new RewardInfo().parseChecked(winner.getTransactions().get(0).getData());
        Set<Sha256Hash> refs = new HashSet<>(ri.getBlocks());
        refs.add(absent);
        ri.setBlocks(refs);
        winner.getTransactions().get(0).setData(ri.toByteArray());
        blockGraph.addFromSync(winner, true, store);
        assertFalse(winner.getHash().equals(aHead.getHash()), "winner must fork from chain A");

        Sha256Hash rejected = verifier.handleNewBestChain(winner, store, null);

        assertNull(rejected, "missing dependency defers: nothing is handed to quarantine");
        assertTrue(hookEvents.isEmpty(), "no probe-pass, no unwind before the missing input arrives");
        assertFalse(ghostService.isRejected(winner.getHash()), "unsynced winner must not be quarantined");
        assertTip(aHead.getHash(), 6L, "old confirmed head is not collapsed");
    }

    /**
     * Once the dependency is available, retrying adopts the winning branch:
     * the tip moves to the winner, stays there across a second evaluation
     * with votes pinning it (the losing sibling is not re-selected forever),
     * and the winner was never quarantined in between.
     */
    @Test
    public void solidBranchAdoptsAndStabilizes() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(6, chainA);
        // Pin GHOST to A during sibling build so the shorter sibling is never
        // auto-adopted by ghostWinsForkChoice's ~50/50 equal-weight hash
        // tie-break; it stays stored-but-unconfirmed until driven below.
        attestTo(aHead.getHash());
        List<Block> branch = buildSiblingBranch(chainA);
        Block b3 = branch.get(2);
        assertFalse(b3.getHash().equals(aHead.getHash()), "branch B must fork from chain A");
        assertTip(aHead.getHash(), 6L, "precondition: shorter sibling stays unconfirmed");

        attestTo(b3.getHash());
        Sha256Hash rejected = verifier.handleNewBestChain(b3, store, null);

        assertNull(rejected, "solid winner connects: nothing is handed to quarantine");
        assertTrue(hookEvents.contains("materialize-probe-pass"), "probe passes on the adopt path");
        assertTrue(hookEvents.contains("unwind-start"), "adopt path unwinds, then reconnects");
        assertTrue(hookEvents.contains("reconnect-block"), "adopt path reconnects the winners");
        assertTip(b3.getHash(), 5L, "winning branch is adopted");
        assertFalse(ghostService.isRejected(b3.getHash()), "adopted winner was never quarantined");

        // Stability: a second evaluation keeps the adopted tip instead of
        // re-selecting the losing sibling forever.
        blockGraph.updateChain(false);
        assertTip(b3.getHash(), 5L, "adopted tip is stable across re-evaluation");
    }
}
