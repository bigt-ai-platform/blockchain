package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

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
 * C-5/R5/R8 (2026-12-04 review): the embedded-attestation check memoized a
 * POSITIVE verdict unconditionally.
 *
 * <p>When the election state could not be derived (no reward parent yet, or a
 * read that returned nothing), the old code skipped the membership check and
 * returned {@code true} — then cached that weaker answer under the SlotData
 * message hash. Even after the node caught up, the beacon kept the cached pass
 * and a vote from a non-validator was never re-checked. A positive is only
 * stable when the election set was actually derivable.
 */
class EmbeddedAttestationCacheTest {

    @Test
    void aPassComputedWithoutElectionStateIsNotCached() throws Exception {
        NetworkParameters params = TestParams.get();
        ServiceBaseCheck check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);

        Sha256Hash prev = Sha256Hash.of("reward-parent".getBytes());
        Block beacon = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(prev, new HashSet<>(), 5L).toByteArray());
        beacon.addTransaction(reward);

        long spe = params.getSlotsPerEpoch();
        long epoch = 2L;
        PQKey key = PQKey.createNewMLDSA();
        AttestationData vote = new AttestationData();
        vote.setEpoch(epoch);
        vote.setSourceEpoch(1L);
        vote.setTargetEpoch(epoch);
        vote.setTargetCheckpoint(Sha256Hash.of("target".getBytes()));
        vote.setSourceCheckpoint(Sha256Hash.of("source".getBytes()));
        vote.setBeaconBlockHash(prev);
        vote.setValidatorPubkey(key.getPubKey());
        vote.setSlot(AttestationData.assignedSlot(key.getPubKey(), epoch, spe));
        AttestationSigner.sign(vote, key, params);

        SlotData sd = new SlotData(epoch * spe + spe - 1, epoch, 0L, prev);
        sd.setAttestations(new ArrayList<>(List.of(vote)));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));

        // The reward parent is absent, so no election set exists: the check
        // passes on authenticity alone, but that pass must not be memoized.
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(prev)).thenReturn(null);

        Method verify = ServiceBaseCheck.class.getDeclaredMethod("verifyEmbeddedAttestations",
                Block.class, SlotData.class, BlockStoreInterface.class);
        verify.setAccessible(true);

        assertTrue((Boolean) verify.invoke(check, beacon, sd, store),
                "an authentic vote is accepted while the election set is undecidable");

        // Same SlotData message hash, now an inauthentic vote. A cached pass
        // would keep answering true forever.
        vote.setSignature(new byte[] { 0 });
        assertFalse((Boolean) verify.invoke(check, beacon, sd, store),
                "the undecidable-state pass must not be cached");
    }
}
