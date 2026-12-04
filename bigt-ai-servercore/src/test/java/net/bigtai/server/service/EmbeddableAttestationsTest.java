package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * C6 (2026-12-09 review): the proposer used to embed whatever was in the pool.
 * Validation then rejected a vote from a newly activated validator (not in the
 * E-2 election set) or from outside the inclusion window, invalidating the
 * whole beacon and stalling the chain. The proposer now applies the same
 * predicate before committing the list.
 */
class EmbeddableAttestationsTest {

    @Test
    void dropsNewlyActivatedAndOutsideWindowVotes() {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        long beaconEpoch = 10L;
        long beaconSlot = beaconEpoch * spe + spe - 1L;
        long embeddingChainlength = beaconEpoch * spe + 5L;

        PQKey validKey = PQKey.createNewMLDSA();
        PQKey newlyActivatedKey = PQKey.createNewMLDSA();
        PQKey outsideWindowKey = PQKey.createNewMLDSA();

        AttestationData valid = vote(validKey, beaconEpoch, beaconEpoch, params);
        AttestationData newlyActivated = vote(newlyActivatedKey, beaconEpoch, beaconEpoch, params);
        // Target epoch 0 is past the 10-epoch inclusion window at epoch 10.
        AttestationData outsideWindow = vote(outsideWindowKey, 0L, 0L, params);

        List<AttestationData> out = CasperService.embeddableAttestations(
                List.of(newlyActivated, outsideWindow, valid), beaconSlot,
                embeddingChainlength, beaconEpoch,
                List.of(stake(validKey), stake(outsideWindowKey)), params);

        assertEquals(1, out.size(),
                "a newly activated validator and a vote past the window must be dropped");
        assertEquals(valid.getMessageHash(), out.get(0).getMessageHash(),
                "the in-window member vote must survive");
    }

    @Test
    void keepsEveryValidVote() {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        long beaconEpoch = 10L;
        long beaconSlot = beaconEpoch * spe + spe - 1L;
        long embeddingChainlength = beaconEpoch * spe + 5L;

        PQKey a = PQKey.createNewMLDSA();
        PQKey b = PQKey.createNewMLDSA();
        AttestationData voteA = vote(a, beaconEpoch, beaconEpoch, params);
        AttestationData voteB = vote(b, beaconEpoch - 1L, beaconEpoch - 1L, params);

        List<AttestationData> out = CasperService.embeddableAttestations(
                List.of(voteA, voteB), beaconSlot, embeddingChainlength, beaconEpoch,
                List.of(stake(a), stake(b)), params);

        assertEquals(2, out.size(), "valid in-window member votes must all be kept");
    }

    private static AttestationData vote(PQKey key, long epoch, long targetEpoch, NetworkParameters params) {
        AttestationData a = new AttestationData();
        a.setEpoch(epoch);
        a.setSourceEpoch(Math.max(0L, targetEpoch - 1L));
        a.setTargetEpoch(targetEpoch);
        a.setTargetCheckpoint(Sha256Hash.of(("target-" + epoch + "-" + targetEpoch).getBytes()));
        a.setSourceCheckpoint(Sha256Hash.of(("source-" + epoch + "-" + targetEpoch).getBytes()));
        a.setBeaconBlockHash(Sha256Hash.of(("beacon-" + epoch).getBytes()));
        a.setValidatorPubkey(key.getPubKey());
        a.setSlot(AttestationData.assignedSlot(key.getPubKey(), epoch, params.getSlotsPerEpoch()));
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private static StakeRecord stake(PQKey key) {
        return new StakeRecord(key.getPubKey(), BigInteger.TEN, key.getPubKeyHash());
    }
}
