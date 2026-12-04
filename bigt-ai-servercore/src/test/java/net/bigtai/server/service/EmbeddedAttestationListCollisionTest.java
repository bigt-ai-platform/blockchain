package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;

/**
 * C5 (2026-12-09 review): the embedded-attestation memo was keyed by
 * {@link SlotData#getMessageHash()}, which commits to the declared
 * {@code attestationRoot} but <em>not</em> to the embedded attestation list.
 * Two SlotData values can therefore share a cache key while carrying
 * different lists: the first, root-matching list caches {@code true}, and a
 * second, root-mismatching list then reuses that verdict without ever running
 * the root-vs-list check. Whether a block is valid depended on which version a
 * node happened to see first.
 *
 * <p>The test seeds exactly the state the first check leaves behind (a cached
 * positive for the shared message hash) and then checks the mismatching list.
 */
class EmbeddedAttestationListCollisionTest {

    @BeforeEach
    void clearCaches() {
        ServiceBaseCheck.clearVerificationCaches();
    }

    @Test
    void aCachedPositiveDoesNotAcceptADifferentAttestationList() throws Exception {
        NetworkParameters params = TestParams.get();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);

        Sha256Hash prev = Sha256Hash.of("c5-parent".getBytes());
        Block beacon = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(prev, new HashSet<>(), 5L * params.getSlotsPerEpoch()).toByteArray());
        beacon.addTransaction(reward);

        PQKey keyA = PQKey.createNewMLDSA();
        PQKey keyB = PQKey.createNewMLDSA();
        long slot = 6L * params.getSlotsPerEpoch() - 1L;
        long epoch = params.getEpochForSlot(slot);

        AttestationData voteA = vote(keyA, epoch, params);
        AttestationData voteB = vote(keyB, epoch, params);

        List<AttestationData> listA = new ArrayList<>(List.of(voteA));
        List<AttestationData> listB = new ArrayList<>(List.of(voteB));
        Sha256Hash committedRoot = CasperService.computeAttestationRoot(listA);

        // Same signed fields => same message hash, but list B does not hash to
        // the committed root.
        SlotData withA = slotData(slot, epoch, prev, listA, committedRoot);
        SlotData withB = slotData(slot, epoch, prev, listB, committedRoot);
        assertEquals(withA.getMessageHash(), withB.getMessageHash(),
                "the two SlotData values must collide on the old cache key");
        assertFalse(CasperService.computeAttestationRoot(listB).equals(committedRoot),
                "the second list must not match the committed root");

        seedCachedPositive(withA.getMessageHash());

        Method verify = ServiceBaseCheck.class.getDeclaredMethod("verifyEmbeddedAttestations",
                Block.class, SlotData.class, BlockStoreInterface.class);
        verify.setAccessible(true);

        BlockStoreInterface store = mock(BlockStoreInterface.class);

        // The root-matching list may reuse the cached positive.
        assertTrue((Boolean) verify.invoke(check, beacon, withA, store),
                "the list that matches the committed root stays valid");
        // The mismatching list must be rejected even though the message hash
        // hits the cache. Before the fix this returned the cached true.
        assertFalse((Boolean) verify.invoke(check, beacon, withB, store),
                "a different list under the same message hash must still pass the root check");
    }

    @SuppressWarnings("unchecked")
    private static void seedCachedPositive(Sha256Hash key) throws Exception {
        Field field = ServiceBaseCheck.class.getDeclaredField("EMBEDDED_ATT_CACHE");
        field.setAccessible(true);
        Map<Sha256Hash, Boolean> cache = (Map<Sha256Hash, Boolean>) field.get(null);
        cache.put(key, Boolean.TRUE);
    }

    private static SlotData slotData(long slot, long epoch, Sha256Hash parent,
            List<AttestationData> attestations, Sha256Hash root) {
        SlotData sd = new SlotData(slot, epoch, 0L, parent);
        sd.setAttestations(attestations);
        sd.setAttestationRoot(root);
        return sd;
    }

    private static AttestationData vote(PQKey key, long epoch, NetworkParameters params) {
        AttestationData vote = new AttestationData();
        vote.setEpoch(epoch);
        vote.setSourceEpoch(Math.max(0L, epoch - 1L));
        vote.setTargetEpoch(epoch);
        vote.setTargetCheckpoint(Sha256Hash.of(("target-" + params.getSlotsPerEpoch()).getBytes()));
        vote.setSourceCheckpoint(Sha256Hash.of(("source-" + params.getSlotsPerEpoch()).getBytes()));
        vote.setBeaconBlockHash(Sha256Hash.of("beacon".getBytes()));
        vote.setValidatorPubkey(key.getPubKey());
        vote.setSlot(AttestationData.assignedSlot(key.getPubKey(), epoch, params.getSlotsPerEpoch()));
        AttestationSigner.sign(vote, key, params);
        return vote;
    }
}
