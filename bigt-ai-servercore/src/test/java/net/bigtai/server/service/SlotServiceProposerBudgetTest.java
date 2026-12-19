package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/** 2026-12-18 review C1: the proposer reserves room for a maximum canonical proposer signature. */
class SlotServiceProposerBudgetTest {

    @Test
    void largestAcceptedProposerSignatureStillFitsTheTransactionCap() throws Exception {
        NetworkParameters params = new TestParams();
        List<AttestationData> attestations = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            AttestationData a = new AttestationData();
            a.setSlot(i);
            a.setEpoch(0);
            a.setSourceEpoch(0);
            a.setTargetEpoch(0);
            a.setBeaconBlockHash(Sha256Hash.ZERO_HASH);
            a.setSourceCheckpoint(Sha256Hash.ZERO_HASH);
            a.setTargetCheckpoint(Sha256Hash.ZERO_HASH);
            a.setValidatorPubkey(new byte[SlotService.MAX_VALIDATOR_PUBKEY_BYTES]);
            a.setSignature(new byte[SlotService.MAX_PROPOSER_SIGNATURE_BYTES]);
            a.setRandaoCommitment(new byte[32]);
            a.setRandaoReveal(new byte[32]);
            attestations.add(a);
        }
        SlotData sd = new SlotData(1L, 0L, 0L, Sha256Hash.ZERO_HASH);
        sd.setAttestations(attestations);
        sd.setAttestationRoots(new Sha256Hash[0]);

        SlotService.fitSlotDataTransaction(params, sd);
        assertFalse(sd.getAttestations().isEmpty(),
                "precondition: the trimmed set still contains at least one vote");
        assertTrue(SlotServiceTransactionFits(params, sd),
                "precondition: the pre-signing transaction fits after trimming");

        // The proposer signs with the largest canonical bundle the verifier accepts.
        sd.setProposerSignature(new byte[SlotService.MAX_PROPOSER_SIGNATURE_BYTES]);
        Transaction signed = SlotDataCodec.toTransaction(params, sd);
        assertTrue(signed.bitcoinSerialize().length <= NetworkParameters.MAX_TX_BYTES,
                "signed SlotData transaction " + signed.bitcoinSerialize().length
                        + " exceeds MAX_TX_BYTES " + NetworkParameters.MAX_TX_BYTES);
    }

    private static boolean SlotServiceTransactionFits(NetworkParameters params, SlotData sd) throws Exception {
        return SlotDataCodec.toTransaction(params, sd).bitcoinSerialize().length
                <= NetworkParameters.MAX_TX_BYTES;
    }
}
