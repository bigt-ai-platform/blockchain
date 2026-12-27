package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.AttestationSchedule;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

class AttestationScheduleServiceTest {

    @Test
    void fullSetScheduleIsBalancedAndBindsAuthenticity() throws Exception {
        NetworkParameters params = new TestParams();
        long slotsPerEpoch = 8L;
        long epoch = 3L;
        BranchTestStore store = new BranchTestStore(params);
        List<PQKey> keys = new ArrayList<>();
        for (int i = 0; i < slotsPerEpoch; i++) {
            PQKey key = PQKey.createNewMLDSA();
            keys.add(key);
            StakeRecord deposit = new StakeRecord(key.getPubKey(), BigInteger.TEN,
                    key.getPubKeyHash());
            deposit.setActivatedEpoch(0L);
            store.saveStakeDeposit(deposit);
        }

        AttestationScheduleService.View view = AttestationScheduleService.forSlot(epoch * slotsPerEpoch,
                null, store.proxy(), slotsPerEpoch);
        assertEquals(slotsPerEpoch, view.validators().size());
        long[] perSlot = new long[(int) slotsPerEpoch];
        for (PQKey key : keys) {
            long slot = view.assignedSlot(key.getPubKey());
            assertTrue(slot >= epoch * slotsPerEpoch && slot < (epoch + 1) * slotsPerEpoch);
            perSlot[(int) (slot % slotsPerEpoch)]++;
        }
        for (long count : perSlot) {
            assertEquals(1L, count, "eight seats over eight slots must be exactly balanced");
        }

        PQKey signer = keys.get(0);
        AttestationData vote = new AttestationData();
        vote.setEpoch(epoch);
        vote.setSourceEpoch(epoch - 2L);
        vote.setTargetEpoch(epoch - 1L);
        vote.setSourceCheckpoint(Sha256Hash.of("source".getBytes()));
        vote.setTargetCheckpoint(Sha256Hash.of("target".getBytes()));
        vote.setBeaconBlockHash(Sha256Hash.of("head".getBytes()));
        vote.setValidatorPubkey(signer.getPubKey());
        vote.setSlot(view.assignedSlot(signer.getPubKey()));
        AttestationSigner.sign(vote, signer, params);
        assertTrue(view.authentic(vote, params));

        vote.setSlot(vote.getSlot() + 1L);
        AttestationSigner.sign(vote, signer, params);
        assertFalse(view.authentic(vote, params),
                "a vote outside the frozen balanced assignment must be rejected");
    }

    @Test
    void seedIsDeterministicAndBoundToBoundaryAndEpoch() {
        byte[] a = AttestationSchedule.epochSeed(5L, Sha256Hash.of("boundary-a".getBytes()).getBytes());
        byte[] b = AttestationSchedule.epochSeed(5L, Sha256Hash.of("boundary-a".getBytes()).getBytes());
        byte[] c = AttestationSchedule.epochSeed(6L, Sha256Hash.of("boundary-a".getBytes()).getBytes());
        byte[] d = AttestationSchedule.epochSeed(5L, Sha256Hash.of("boundary-b".getBytes()).getBytes());
        assertTrue(java.util.Arrays.equals(a, b));
        assertFalse(java.util.Arrays.equals(a, c));
        assertFalse(java.util.Arrays.equals(a, d));
    }
}
