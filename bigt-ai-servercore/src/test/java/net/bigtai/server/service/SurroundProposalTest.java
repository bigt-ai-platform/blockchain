package net.bigtai.server.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C4 (2026-12-06 review): surround slashing was accepted by the verifier but
 * never proposed by the live path. This drives the proposal itself: two votes
 * with strict epoch containment must produce one SLASHING proposal, and a
 * duplicate observation must not produce a second one.
 */
class SurroundProposalTest {

    @Test
    void aSurroundPairIsProposedExactlyOnce() throws Exception {
        Fixture f = new Fixture();
        AttestationData outer = vote(2L, 3L, "outer");
        AttestationData inner = vote(1L, 4L, "inner");
        // outer surrounds inner: 1 < 2 and 3 < 4.
        org.junit.jupiter.api.Assertions.assertTrue(SlashingService.isSurroundVote(outer, inner));

        // The first vote is recorded without evidence; the second completes the pair.
        f.casper.slashIfConflicting(outer, f.vkey, f.store);
        verify(f.stake, never()).submitSlashing(any(), any(), any());

        f.casper.slashIfConflicting(inner, f.vkey, f.store);
        verify(f.stake, times(1)).submitSlashing(eq(outer), eq(inner), eq(f.store));

        // Re-observing the same pair is deduped.
        f.casper.slashIfConflicting(inner, f.vkey, f.store);
        verify(f.stake, times(1)).submitSlashing(any(), any(), any());
    }

    private static AttestationData vote(long sourceEpoch, long targetEpoch, String seed) {
        AttestationData a = new AttestationData();
        a.setSlot(targetEpoch * 32);
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(Sha256Hash.of(("s" + seed).getBytes()));
        a.setTargetCheckpoint(Sha256Hash.of(("t" + seed).getBytes()));
        a.setBeaconBlockHash(Sha256Hash.of(("h" + seed).getBytes()));
        a.setValidatorPubkey(new byte[] { 7, 7, 7 });
        return a;
    }

    private static final class Fixture {
        final NetworkParameters params = TestParams.get();
        final CasperService casper = new CasperService();
        final SlashingService slashing = new SlashingService();
        final StakeService stake = mock(StakeService.class);
        final GhostService ghost = mock(GhostService.class);
        final BlockStoreInterface store = mock(BlockStoreInterface.class);
        final String vkey = net.bigtai.core.Utils.HEX.encode(new byte[] { 7, 7, 7 });

        Fixture() throws Exception {
            set(casper, "networkParameters", params);
            set(casper, "slashingService", slashing);
            set(casper, "stakeService", stake);
            set(casper, "ghostService", ghost);
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
