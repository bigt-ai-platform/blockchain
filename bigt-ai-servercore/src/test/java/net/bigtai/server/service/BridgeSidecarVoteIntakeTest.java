package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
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
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-26 review finding 3: bridge-sidecar intake must not throw on an
 * unknown target. A vote with an invented target or a not-yet-durable canonical
 * target is stored for a later fold; only a proven canonical boundary whose
 * durable data is unreadable defers the fold. Conflicting votes with unknown
 * targets must still reach the double-vote gate.
 */
class BridgeSidecarVoteIntakeTest {

    private static final long TARGET_EPOCH = 1L;

    @AfterEach
    void clearPolicy() {
        CasperService.useAttestationPolicy(null);
    }

    @Test
    void unknownTargetVotesAreStoredAndConflictingTargetsBecomeEvidence() throws Exception {
        Fixture f = new Fixture();
        PQKey voter = PQKey.createNewMLDSA();
        Sha256Hash targetA = Sha256Hash.of("invented-target-a".getBytes());
        Sha256Hash targetB = Sha256Hash.of("invented-target-b".getBytes());

        AttestationData first = f.processVote(voter, targetA, new byte[] { 1, 2, 3 });
        AttestationData second = f.processVote(voter, targetB, new byte[] { 1, 2, 3 });

        assertTrue(f.casper.processVote(first, f.storeProxy),
                "a vote whose target data is unavailable must be stored, not thrown away");
        String vkey = Utils.HEX.encode(voter.getPubKey());
        assertNotNull(f.store.pos.get("casper/vote_" + vkey),
                "the accepted vote's slot marker is persisted");

        assertTrue(f.casper.processVote(second, f.storeProxy),
                "a conflicting unknown-target vote must still reach the double-vote gate");
        assertTrue(CasperService.equivocatorsForEpoch(TARGET_EPOCH, f.storeProxy).contains(vkey),
                "conflicting targets for one epoch are recorded as equivocation evidence");
    }

    @Test
    void canonicalTargetMissingDurableDataIsStoredThenCountedOnceWhenItArrives() throws Exception {
        Fixture f = new Fixture();
        // Remove the canonical target's durable data from the store: intake must
        // accept the vote for a later fold instead of throwing.
        f.store.blocks.remove(f.targetHash);
        f.store.rewardChainlength.remove(f.targetHash);
        f.store.rewardConfirmed.remove(f.targetHash);
        f.store.rewardConfirmedAtHeight.remove(f.boundaryChainlength);
        f.store.rewardPrevBlockHash.remove(f.targetHash);

        AttestationData vote = f.processVote(f.voter, f.targetHash, f.validSidecar);
        assertTrue(f.casper.processVote(vote, f.storeProxy),
                "a canonical target whose durable data is missing must be stored for later fold");

        // The fold gates on canonical boundaries and defers while the target
        // data is unreadable.
        assertThrows(TransientCheckException.class, () -> f.fold(vote),
                "fold-time deferral is kept only for a proven canonical boundary");

        // Once the durable data arrives the stored vote counts exactly once.
        f.store.putBlock(f.target, f.boundaryChainlength, true);
        CasperService.VoteFoldResult fold = f.fold(vote);
        assertEquals(1, fold.chosen(TARGET_EPOCH).size(),
                "the stored vote is counted once the target arrives");
        assertTrue(fold.chosen(TARGET_EPOCH).containsKey(Utils.HEX.encode(f.voter.getPubKey())));

        CasperService.VoteFoldResult again = f.fold(vote);
        assertEquals(1, again.chosen(TARGET_EPOCH).size(),
                "re-folding the same vote never double counts it");
    }

    @Test
    void malformedSidecarSignatureOverReadableTargetIsRejectedNotDeferred() throws Exception {
        Fixture f = new Fixture();
        AttestationData forged = f.processVote(f.voter, f.targetHash, new byte[] { 9, 9, 9 });

        assertEquals(false, f.casper.processVote(forged, f.storeProxy),
                "a readable canonical target with a malformed signature is deterministically invalid");
        String vkey = Utils.HEX.encode(f.voter.getPubKey());
        assertEquals(null, f.store.pos.get("casper/vote_" + vkey),
                "the invalid sidecar vote is not stored for an endless fold deferral");
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class Fixture {
        final TestParams params = new TestParams();
        final BranchTestStore store;
        final BlockStoreInterface storeProxy;
        final CasperService casper = new CasperService();
        final PQKey voter = PQKey.createNewMLDSA();
        final long slots;
        final long boundaryChainlength;
        final Sha256Hash sourceCheckpoint = Sha256Hash.of("intake-source".getBytes());
        final Sha256Hash setHash;
        final Block target;
        final Sha256Hash targetHash;
        final byte[] validSidecar;

        Fixture() throws Exception {
            params.setBridgeLightClientEnabled(true);
            slots = params.getSlotsPerEpoch();
            boundaryChainlength = TARGET_EPOCH * slots;
            store = new BranchTestStore(params);
            storeProxy = store.proxy();

            StakeRecord deposit = new StakeRecord(voter.getPubKey(),
                    StakeService.MIN_STAKE, voter.getPubKeyHash());
            deposit.setActivatedEpoch(0L);
            store.saveStakeDeposit(deposit);
            setHash = BridgeValidatorSetCommitment.hashStakeRecords(
                    new ArrayList<>(store.deposits.values()));

            target = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                    BlockType.BLOCKTYPE_BEACON.name(), boundaryChainlength, 0);
            Transaction reward = new Transaction(params);
            reward.setDataClassName("RewardInfo");
            RewardInfo info = new RewardInfo(Sha256Hash.ZERO_HASH,
                    new HashSet<>(), boundaryChainlength);
            info.setValidatorSetHash(setHash);
            reward.setData(info.toByteArray());
            target.addTransaction(reward);
            target.invalidateTransactionHashes();
            targetHash = target.getHash();
            store.putBlock(target, boundaryChainlength, true);
            BridgeLightClientCommitments.recordConfirmedReferences(target, List.of(),
                    params, storeProxy);

            Sha256Hash root = targetHash;
            Sha256Hash digest = BridgeCheckpointDigest.signingDigest(params.getChainId(),
                    TARGET_EPOCH - 1, sourceCheckpoint, TARGET_EPOCH, targetHash, setHash, root);
            validSidecar = voter.sign(digest).serialize();

            set(casper, "networkParameters", params);
            set(casper, "stakeService", mock(StakeService.class));
            StakeService stakes = (StakeService) get(casper, "stakeService");
            when(stakes.getEffectiveStake(any(), any())).thenReturn(1L);
            set(casper, "ghostService", mock(GhostService.class));
            SlashingService slashing = mock(SlashingService.class);
            when(slashing.checkDoubleVote(any(), org.mockito.ArgumentMatchers.anyLong()))
                    .thenReturn(null);
            when(slashing.checkSurroundVote(any(), any(),
                    org.mockito.ArgumentMatchers.anyLong())).thenReturn(null);
            when(slashing.checkRandaoWithholding(any(),
                    org.mockito.ArgumentMatchers.anyLong())).thenReturn(null);
            set(casper, "slashingService", slashing);
            ServerConfiguration config = mock(ServerConfiguration.class);
            when(config.getRunKafkaStream()).thenReturn(Boolean.TRUE);
            set(casper, "serverConfiguration", config);
            set(casper, "gossipService", mock(GossipService.class));

            long wallEpoch = SlotService.slotUpperBound() / slots;
            store.maxConfirmedReward = new TXReward(
                    Sha256Hash.of("confirmed-tip".getBytes()), true, false,
                    Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, wallEpoch * slots);
        }

        private static Object get(Object target, String name) throws Exception {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        }

        AttestationData processVote(PQKey signer, Sha256Hash targetCheckpoint, byte[] sidecar) {
            long wallEpoch = SlotService.slotUpperBound() / slots;
            long slot = AttestationData.assignedSlot(signer.getPubKey(), wallEpoch, slots);
            AttestationData att = new AttestationData();
            att.setSlot(slot);
            att.setEpoch(params.getEpochForSlot(slot));
            att.setSourceEpoch(TARGET_EPOCH - 1);
            att.setTargetEpoch(TARGET_EPOCH);
            att.setSourceCheckpoint(sourceCheckpoint);
            att.setTargetCheckpoint(targetCheckpoint);
            att.setBeaconBlockHash(targetCheckpoint);
            att.setValidatorPubkey(signer.getPubKey());
            att.setBridgeCheckpointSignature(sidecar);
            AttestationSigner.sign(att, signer, params);
            return att;
        }

        CasperService.VoteFoldResult fold(AttestationData vote) {
            CasperService.IncludedVotes votes = new CasperService.IncludedVotes();
            long branchChainlength = (TARGET_EPOCH + 1L) * slots - 1L;
            votes.record(vote, branchChainlength, null);
            Map<Long, Sha256Hash> boundaries = new HashMap<>();
            boundaries.put(0L, sourceCheckpoint);
            boundaries.put(TARGET_EPOCH, targetHash);
            return CasperService.foldVotes(votes, Set.of(0L), targetHash, branchChainlength,
                    slots, storeProxy, null, boundaries, params);
        }
    }
}
