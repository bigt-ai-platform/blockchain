package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;

/**
 * F4 (2026-12-25 follow-up review): fold-level regression for the bridge
 * sidecar gate. Cheap canonical boundary checks must run before the sidecar
 * verdict, so an invented or losing-fork target is skipped instead of
 * throwing; a canonical boundary whose block was pruned verifies from durable
 * reward/stake facts, and a missing durable fact defers and later converges.
 */
class CasperBridgeSidecarFoldTest {

    private static final long TARGET_EPOCH = 1L;

    @AfterEach
    void clearPolicy() {
        CasperService.useAttestationPolicy(null);
    }

    private static Fixture fixture() throws Exception {
        return new Fixture();
    }

    private static Fixture fixture(Block target, PQKey voter, Sha256Hash source,
            Sha256Hash prevReward, Sha256Hash setHash) throws Exception {
        return new Fixture(target, voter, source, prevReward, setHash);
    }

    @Test
    void anInventedTargetVoteIsSkippedWithoutAbortingTheFold() throws Exception {
        Fixture f = fixture();
        PQKey signer = PQKey.createNewMLDSA();
        AttestationData invented = f.vote(signer, TARGET_EPOCH, 0L,
                f.sourceCheckpoint, Sha256Hash.of("invented-target".getBytes()),
                signer.sign(Sha256Hash.of("invented-digest".getBytes())).serialize());
        CasperService.VoteFoldResult fold = f.fold(List.of(invented));
        assertFalse(fold.justified.contains(TARGET_EPOCH),
                "a vote for an invented target must not justify the epoch");
        assertTrue(fold.chosen(TARGET_EPOCH).isEmpty());
    }

    @Test
    void anUnknownForkTargetVoteIsSkippedWithoutDeferral() throws Exception {
        Fixture f = fixture();
        PQKey signer = PQKey.createNewMLDSA();
        AttestationData fork = f.vote(signer, TARGET_EPOCH, 0L,
                f.sourceCheckpoint, Sha256Hash.of("losing-fork-target".getBytes()),
                signer.sign(Sha256Hash.of("fork-digest".getBytes())).serialize());
        // The store contains the canonical boundary; the fork target is absent.
        assertTrue(f.store.blocks.containsKey(f.target.getHash()));
        CasperService.VoteFoldResult fold = f.fold(List.of(fork));
        assertFalse(fold.justified.contains(TARGET_EPOCH),
                "a losing-fork target vote is skipped, not deferred");
        assertTrue(fold.chosen(TARGET_EPOCH).isEmpty());
    }

    @Test
    void prunedCanonicalTargetVerifiesFromDurableFacts() throws Exception {
        Fixture f = fixture();
        AttestationData valid = f.validVote(f.voter);
        f.store.blocks.remove(f.target.getHash());
        f.store.pruned.add(f.target.getHash());

        CasperService.VoteFoldResult fold = f.fold(List.of(valid));
        assertTrue(fold.justified.contains(TARGET_EPOCH),
                "a pruned canonical boundary must not defer finality when its durable facts allow verification");
        assertTrue(fold.chosen(TARGET_EPOCH).containsKey(f.voterHex));
    }

    @Test
    void canonicalBoundaryWithMissingDurableDataDefersThenConvergesWithPeers() throws Exception {
        Fixture node = fixture();
        Fixture peer = fixture(node.target, node.voter, node.sourceCheckpoint,
                node.prevRewardHash, node.validatorSetHash);
        AttestationData valid = node.validVote(node.voter);

        // Peer has the archive block and justifies the epoch.
        CasperService.VoteFoldResult peerFold = peer.fold(List.of(valid));
        assertTrue(peerFold.justified.contains(TARGET_EPOCH));

        // Node has pruned the block AND lost its durable reward-parent fact:
        // the canonical boundary is unreadable, so the fold must defer.
        node.store.blocks.remove(node.target.getHash());
        node.store.pruned.add(node.target.getHash());
        node.store.rewardPrevBlockHash.remove(node.target.getHash());
        assertThrows(TransientCheckException.class,
                () -> node.fold(List.of(valid)),
                "only a canonical boundary with unreadable durable data may defer");

        // Once the durable fact arrives, the pruned node reaches the same
        // finalized epoch as the archive peer.
        node.store.rewardPrevBlockHash.put(node.target.getHash(), node.prevRewardHash);
        CasperService.VoteFoldResult nodeFold = node.fold(List.of(valid));
        assertTrue(nodeFold.justified.contains(TARGET_EPOCH));
        assertEquals(peerFold.justified, nodeFold.justified,
                "deferring node and archive peer converge to the same justified epochs");
    }

    private static final class Fixture {
        final TestParams params;
        final BranchTestStore store;
        final Block target;
        final Sha256Hash sourceCheckpoint;
        final Sha256Hash targetCheckpoint;
        final Sha256Hash prevRewardHash;
        final Sha256Hash validatorSetHash;
        final Sha256Hash root;
        final PQKey voter;
        final String voterHex;
        final long slots;
        final long branchChainlength;

        Fixture() throws Exception {
            this(null, null, null, null, null);
        }

        Fixture(Block sharedTarget, PQKey sharedVoter, Sha256Hash sharedSource,
                Sha256Hash sharedPrevReward, Sha256Hash sharedSetHash) throws Exception {
            params = new TestParams();
            params.setBridgeLightClientEnabled(true);
            slots = params.getSlotsPerEpoch();
            branchChainlength = (TARGET_EPOCH + 1L) * slots - 1L;
            CasperService.useAttestationPolicy(params);
            store = new BranchTestStore(params);

            voter = sharedVoter != null ? sharedVoter : PQKey.createNewMLDSA();
            voterHex = UtilsHex(voter.getPubKey());
            sourceCheckpoint = sharedSource != null ? sharedSource
                    : Sha256Hash.of("fold-source-boundary".getBytes());
            prevRewardHash = sharedPrevReward != null ? sharedPrevReward
                    : Sha256Hash.ZERO_HASH;
            StakeRecord deposit = new StakeRecord(voter.getPubKey(),
                    StakeService.MIN_STAKE, voter.getPubKeyHash());
            deposit.setActivatedEpoch(0L);
            store.saveStakeDeposit(deposit);
            List<StakeRecord> active = new ArrayList<>(store.deposits.values());
            validatorSetHash = sharedSetHash != null ? sharedSetHash
                    : BridgeValidatorSetCommitment.hashStakeRecords(active);
            long boundaryChainlength = TARGET_EPOCH * slots;

            if (sharedTarget != null) {
                target = sharedTarget;
            } else {
                target = Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                        Sha256Hash.ZERO_HASH, BlockType.BLOCKTYPE_BEACON.name(),
                        boundaryChainlength, 0);
                Transaction reward = new Transaction(params);
                reward.setDataClassName("RewardInfo");
                RewardInfo info = new RewardInfo(prevRewardHash, new HashSet<>(),
                        boundaryChainlength);
                info.setValidatorSetHash(validatorSetHash);
                reward.setData(info.toByteArray());
                target.addTransaction(reward);
                target.invalidateTransactionHashes();
            }
            targetCheckpoint = target.getHash();
            store.putBlock(target, boundaryChainlength, true);
            BridgeLightClientCommitments.recordConfirmedReferences(target, List.of(),
                    params, store.proxy());
            root = BridgeLightClientCommitments.confirmedRootForBoundary(store.proxy(),
                    targetCheckpoint, boundaryChainlength);
            assertNotNull(root, "fixture precondition: confirmed root recorded");
        }

        AttestationData vote(PQKey key, long targetEpoch, long sourceEpoch,
                Sha256Hash source, Sha256Hash targetHash, byte[] sidecar) {
            AttestationData att = new AttestationData();
            att.setSlot(targetEpoch * slots);
            att.setEpoch(0L);
            att.setSourceEpoch(sourceEpoch);
            att.setTargetEpoch(targetEpoch);
            att.setSourceCheckpoint(source);
            att.setTargetCheckpoint(targetHash);
            att.setBeaconBlockHash(targetHash);
            att.setValidatorPubkey(key.getPubKey());
            if (sidecar != null) {
                att.setBridgeCheckpointSignature(sidecar);
            }
            return att;
        }

        AttestationData validVote(PQKey key) {
            Sha256Hash digest = BridgeCheckpointDigest.signingDigest(params.getChainId(),
                    TARGET_EPOCH - 1, sourceCheckpoint, TARGET_EPOCH, targetCheckpoint,
                    validatorSetHash, root);
            return vote(key, TARGET_EPOCH, TARGET_EPOCH - 1, sourceCheckpoint,
                    targetCheckpoint, key.sign(digest).serialize());
        }

        CasperService.VoteFoldResult fold(List<AttestationData> attestations) {
            CasperService.IncludedVotes votes = new CasperService.IncludedVotes();
            for (AttestationData att : attestations) {
                votes.record(att, branchChainlength, null);
            }
            Map<Long, Sha256Hash> boundaries = new HashMap<>();
            boundaries.put(0L, sourceCheckpoint);
            boundaries.put(TARGET_EPOCH, targetCheckpoint);
            return CasperService.foldVotes(votes, Set.of(0L), targetCheckpoint,
                    branchChainlength, slots, store.proxy(), null, boundaries);
        }
    }

    private static String UtilsHex(byte[] bytes) {
        return net.bigtai.core.Utils.HEX.encode(bytes);
    }
}
