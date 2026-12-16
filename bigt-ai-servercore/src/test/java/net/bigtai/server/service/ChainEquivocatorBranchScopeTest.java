package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C-3/C-8 (2026-12-04 review): the slashing report marker was keyed by
 * validator and never cleared, so a report built on an abandoned branch
 * suppressed a later, different conflict forever. Equivocations visible only
 * inside confirmed blocks were also never reported at all.
 */
class ChainEquivocatorBranchScopeTest {

    @Test
    void aReportOnAnAbandonedBranchIsClearedAndReProposed() throws Exception {
        Fixture f = new Fixture();
        byte[] pubkey = new byte[] { 5, 5, 5 };

        // Branch A: two conflicting targets for epoch 7 -> reported once.
        f.casper.slashChainVisibleConflicts(pair(pubkey, 7L, "a1", "a2"), f.store);
        verify(f.stake, times(1)).submitSlashing(any(), any(), eq(f.store));
        // Re-observing the same validator's conflict is deduped while the
        // report is live.
        f.casper.slashChainVisibleConflicts(pair(pubkey, 7L, "a1", "a2"), f.store);
        verify(f.stake, times(1)).submitSlashing(any(), any(), eq(f.store));

        // The SLASHING container is unwound with the abandoned branch. On HEAD
        // the marker was keyed by hex while the serialized pubkey is base64, so
        // the clear was a no-op and this validator could never be reported
        // again.
        f.casper.clearSlashingReport(slashingBlock(pubkey));

        // A different conflict on the winning branch must now be proposed.
        f.casper.slashChainVisibleConflicts(pair(pubkey, 7L, "b1", "b2"), f.store);
        verify(f.stake, times(2)).submitSlashing(any(), any(), eq(f.store));
    }

    @Test
    void aCleanChainViewProposesNothing() throws Exception {
        Fixture f = new Fixture();
        byte[] pubkey = new byte[] { 6, 6, 6 };
        CasperService.IncludedVotes single = new CasperService.IncludedVotes();
        single.record(vote(pubkey, 8L, "only-target"), 1L);

        f.casper.slashChainVisibleConflicts(single, f.store);

        verify(f.stake, times(0)).submitSlashing(any(), any(), any());
    }

    private static CasperService.IncludedVotes pair(byte[] pubkey, long epoch, String h1, String h2) {
        CasperService.IncludedVotes m = new CasperService.IncludedVotes();
        m.record(vote(pubkey, epoch, h1), 1L);
        m.record(vote(pubkey, epoch, h2), 1L);
        return m;
    }

    private static AttestationData vote(byte[] pubkey, long epoch, String target) {
        AttestationData a = new AttestationData();
        a.setSlot(epoch * 32);
        a.setEpoch(epoch);
        a.setSourceEpoch(epoch - 1);
        a.setTargetEpoch(epoch);
        a.setBeaconBlockHash(Sha256Hash.of(("head-" + target).getBytes()));
        a.setSourceCheckpoint(Sha256Hash.of("source".getBytes()));
        a.setTargetCheckpoint(Sha256Hash.of(target.getBytes()));
        a.setValidatorPubkey(pubkey);
        return a;
    }

    private Block slashingBlock(byte[] pubkey) throws Exception {
        NetworkParameters params = TestParams.get();
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_SLASHING.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        Map<String, Object> att = new HashMap<>();
        att.put("validatorPubkey", java.util.Base64.getEncoder().encodeToString(pubkey));
        Map<String, Object> data = new HashMap<>();
        data.put("attestation1", att);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        return block;
    }

    private static final class Fixture {
        final NetworkParameters params = TestParams.get();
        final CasperService casper = new CasperService();
        final SlashingService slashing = new SlashingService();
        final StakeService stake = mock(StakeService.class);
        final GhostService ghost = mock(GhostService.class);
        final BlockStoreInterface store = mock(BlockStoreInterface.class);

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
