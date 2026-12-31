package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * K9 (2026-12-01 review): the hybrid stake gate is a fork-choice rule and must
 * never let a branch contradict finality. A candidate that does not descend
 * from the last finalized checkpoint is refused even when it holds BOTH a
 * validator and a stake majority; the finality rule itself is unchanged.
 */
class ForkChoiceFinalityStillSafeTest {

    private GhostForkChoiceTestSupport support;

    @BeforeEach
    void setUp() {
        net.bigtai.server.service.base.ServiceBaseCheck.clearVerificationCaches();
        support = new GhostForkChoiceTestSupport();
    }

    @AfterEach
    void tearDown() {
        net.bigtai.server.service.base.ServiceBaseCheck.clearVerificationCaches();
    }

    @Test
    void aHybridMajorityCannotOverturnFinality() throws Exception {
        net.bigtai.params.TestParams params = new net.bigtai.params.TestParams();
        params.setSlotsPerEpoch(1L);
        support = new GhostForkChoiceTestSupport(params);
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        PQKey keyC = PQKey.createNew();
        List<StakeRecord> active = List.of(
                GhostForkChoiceTestSupport.stake(keyA, 100),
                GhostForkChoiceTestSupport.stake(keyB, 100),
                GhostForkChoiceTestSupport.stake(keyC, 1));
        support.stakeAt(support.current, active);
        support.stakeAt(support.candidate, active);

        // The candidate has both majorities (2 of 3 validators, 200 of 201
        // stake), so only the finality descent guard can refuse it.
        support.embedVote(support.candidateVoteHolder(), keyA, support.candidateMid.getHash(), 10);
        support.embedVote(support.candidateVoteHolder(), keyB, support.candidateMid.getHash(), 11);
        support.embedVote(support.currentVoteHolder(), keyC, support.current.getHash(), 12);

        // Chain-derived finality on the CURRENT branch finalized epoch 2
        // (the current-only sibling at chainlength 2); the candidate does not
        // descend from it. No in-memory checkpoint is involved.
        support.markFinalizedAt(support.current, 2L);
        GhostService ghost = support.ghost(
                GhostForkChoiceTestSupport.casperFinalizedAt(support.genesis.getHash()));

        assertFalse(ghost.shouldAdoptBranch(support.store(), support.current.getHash(),
                        support.candidate.getHash(), 3),
                "a branch finality would contradict must never be adopted, whatever its votes weigh");
    }

    /**
     * 2026-12-26 review: the production bean must ignore a stale/off-chain
     * in-memory finalized checkpoint. The old map path vetoed the majority
     * candidate here; the chain-derived path sees no finalized epoch and follows
     * the votes, exactly like a fresh node.
     */
    @Test
    void productionGhostIgnoresStaleInMemoryFinalizedCheckpoint() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        PQKey keyC = PQKey.createNew();
        List<StakeRecord> active = List.of(
                GhostForkChoiceTestSupport.stake(keyA, 100),
                GhostForkChoiceTestSupport.stake(keyB, 100),
                GhostForkChoiceTestSupport.stake(keyC, 1));
        support.stakeAt(support.current, active);
        support.stakeAt(support.candidate, active);
        support.embedVote(support.candidateVoteHolder(), keyA, support.candidateMid.getHash(), 10);
        support.embedVote(support.candidateVoteHolder(), keyB, support.candidateMid.getHash(), 11);
        support.embedVote(support.currentVoteHolder(), keyC, support.current.getHash(), 12);

        // A stale in-memory map names the CURRENT tip as finalized; that used to
        // forbid the candidate on this node only.
        GhostService staleNode = support.ghost(
                GhostForkChoiceTestSupport.casperFinalizedAt(support.current.getHash()));
        GhostService freshNode = support.ghost(null);

        assertTrue(staleNode.shouldAdoptBranch(support.store(), support.current.getHash(),
                        support.candidate.getHash(), 3),
                "a stale map finalized checkpoint must not veto the majority candidate");
        assertEquals(
                freshNode.shouldAdoptBranch(support.store(), support.current.getHash(),
                        support.candidate.getHash(), 3),
                staleNode.shouldAdoptBranch(support.store(), support.current.getHash(),
                        support.candidate.getHash(), 3),
                "stale-map node and fresh node must reach the same fork-choice verdict");
    }

    /**
     * The confirmation gates call {@link GhostService#decideSiblingPreference}.
     * That path must ignore a node-local in-memory checkpoint: two nodes with
     * different local vote views may hold different Casper checkpoints for the
     * SAME chain, and a sibling decision must not flip on that local state.
     */
    @Test
    void staticSiblingPreferenceIgnoresAnInMemoryFinalizedCheckpoint() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        PQKey keyC = PQKey.createNew();
        List<StakeRecord> active = List.of(
                GhostForkChoiceTestSupport.stake(keyA, 100),
                GhostForkChoiceTestSupport.stake(keyB, 100),
                GhostForkChoiceTestSupport.stake(keyC, 1));
        support.stakeAt(support.current, active);
        support.stakeAt(support.candidate, active);

        support.embedVote(support.candidateVoteHolder(), keyA, support.candidateMid.getHash(), 10);
        support.embedVote(support.candidateVoteHolder(), keyB, support.candidateMid.getHash(), 11);
        support.embedVote(support.currentVoteHolder(), keyC, support.current.getHash(), 12);

        // A local checkpoint naming the current tip would forbid this sibling in
        // the old GhostService path. The chain-derived path has no finalized
        // epoch in this young fixture and must follow the majority votes.
        GhostService.AdoptDecision decision = GhostService.decideSiblingPreference(
                support.store(), support.current.getHash(), support.candidate.getHash(), 3,
                support.params,
                GhostForkChoiceTestSupport.casperFinalizedAt(support.current.getHash()));
        assertEquals(GhostService.AdoptDecision.ADOPT, decision,
                "the in-memory Casper checkpoint must not decide the sibling gate");
    }

    /**
     * Conversely, a finality anchor proven by the current tip's OWN ancestry
     * must veto a non-descendant candidate even when this node's in-memory
     * checkpoint is old/permissive.
     */
    @Test
    void chainDerivedFinalizedAnchorVetoesNonDescendantSibling() throws Exception {
        NetworkParameters params = new TestParams();
        params.setSlotsPerEpoch(8L);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);

        Block aPrev = genesis;
        Block anchor = null;
        for (long cl = 1; cl <= 17; cl++) {
            Block a = beacon(params, aPrev, cl, 0L);
            blocks.put(a.getHash(), a);
            if (cl == 8) {
                anchor = a;
            }
            aPrev = a;
        }
        Block current = aPrev;

        // Candidate forks below the finalized epoch-1 boundary (A8), then grows
        // one block longer than the current branch.
        Block bPrev = null;
        for (Block b : blocks.values()) {
            if (b.getBlockType() == BlockType.BLOCKTYPE_BEACON && beaconChainlength(params, b) == 7) {
                bPrev = b;
                break;
            }
        }
        for (long cl = 8; cl <= 18; cl++) {
            Block b = beacon(params, bPrev, cl, 1L);
            blocks.put(b.getHash(), b);
            bPrev = b;
        }
        Block candidate = bPrev;

        // Durable ancestry checkpoint says epoch 1 is finalized on the current
        // branch's own ancestry.
        Map<String, byte[]> pos = new HashMap<>();
        pos.put("ancckpt/fold_" + Utils.HEX.encode(current.getHash().getBytes()),
                ("V|2\nH|" + current.getHash() + "|17|0|1|1\nG|1\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));

        BlockStoreInterface store = fakeChainStore(params, blocks, pos);
        AncestryCheckpointIndex.Fold fold = AncestryCheckpointIndex.load(store, current.getHash());
        assertTrue(fold != null,
                "precondition: durable ancestry checkpoint is readable");
        assertEquals(1L, fold.highestFinalizedEpoch(), "precondition: checkpoint carries finalized epoch");
        assertEquals(17L, store.getRewardChainLength(current.getHash()),
                "precondition: current tip chainlength");
        assertEquals(8L, store.getRewardChainLength(anchor.getHash()),
                "precondition: chainlength reader sees the branch");
        assertEquals(17L, new RewardInfo().parseChecked(
                current.getTransactions().get(0).getData()).getChainlength(),
                "precondition: tip reward header carries chainlength 17");
        CasperService.AncestryFinality hashScan = CasperService.finalityOnAncestry(
                current.getHash(), 17L, store, params.getSlotsPerEpoch(), 2L);
        assertEquals(1L, hashScan.highestFinalizedEpoch,
                "precondition: explicit-position scan sees finalized epoch 1");
        CasperService.AncestryFinality scan = CasperService.finalityOnAncestry(
                current, store, params.getSlotsPerEpoch(), 2L);
        assertEquals(1L, scan.highestFinalizedEpoch, "precondition: scan sees finalized epoch 1");
        CasperService.ChainFinalityAnchor derived =
                CasperService.finalizedAnchorOnAncestry(current, store, params.getSlotsPerEpoch());
        assertTrue(derived != null, "the ancestry checkpoint must yield an epoch-1 finalized anchor");
        assertEquals(anchor.getHash(), derived.blockHash());
        assertFalse(CasperService.descendsFrom(candidate.getHash(), anchor.getHash(), store),
                "precondition: candidate forks below the finalized boundary");
        // In-memory checkpoint at genesis is permissive: candidate descends from
        // it. The chain-derived anchor A8 is what must veto B.
        GhostService.AdoptDecision decision = GhostService.decideSiblingPreference(
                store, current.getHash(), candidate.getHash(), 3, params,
                GhostForkChoiceTestSupport.casperFinalizedAt(genesis.getHash()));
        assertEquals(GhostService.AdoptDecision.KEEP, decision,
                "a candidate that does not descend from the ancestry-derived finalized boundary must lose");
        assertTrue(anchor != null, "precondition: epoch-1 boundary block exists");
        assertFalse(CasperService.descendsFrom(candidate.getHash(), anchor.getHash(), store),
                "precondition: candidate forks below the finalized boundary");
    }

    private static Block beacon(NetworkParameters params, Block parent, long chainlength, long branchSalt) {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setTime(parent.getTimeSeconds() + 1_000L + branchSalt * 500L + chainlength);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction tx = new Transaction(params);
        tx.setData(ri.toByteArray());
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private static long beaconChainlength(NetworkParameters params, Block b) {
        try {
            return new RewardInfo().parseChecked(b.getTransactions().get(0).getData()).getChainlength();
        } catch (Exception e) {
            return -1;
        }
    }

    private static BlockStoreInterface fakeChainStore(NetworkParameters params, Map<Sha256Hash, Block> blocks,
            Map<String, byte[]> pos) {
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                ForkChoiceFinalityStillSafeTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "get":
                            return blocks.get(args[0]);
                        case "getRewardChainLength": {
                            Block b = blocks.get(args[0]);
                            if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                                return -1L;
                            }
                            return beaconChainlength(params, b);
                        }
                        case "getRewardConfirmed":
                            return false;
                        case "getPosState":
                            return pos.get(args[0] + "/" + args[1]);
                        case "getActiveStakeDepositsOnAncestry":
                            return new java.util.ArrayList<StakeRecord>();
                        case "getParams":
                            return params;
                        case "toString":
                            return "fakeChainStore";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            Class<?> rt = method.getReturnType();
                            if (!rt.isPrimitive()) {
                                return null;
                            }
                            if (rt == boolean.class) {
                                return false;
                            }
                            if (rt == long.class) {
                                return 0L;
                            }
                            if (rt == int.class) {
                                return 0;
                            }
                            return 0;
                    }
                });
    }
}
