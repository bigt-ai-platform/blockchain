package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * SX-2 / SX-3 / H-8 (2026-12-17 review): the offence position and a
 * withdrawal's burn position must be chain facts, not values the offender or a
 * node-local read can choose.
 */
class SlashingPositionRulesTest {

    @Test
    void anOffenderCannotPickAnEpochThatDisagreesWithItsSlot() {
        TestParams params = TestParams.get();
        long slot = params.getSlotsPerEpoch() * 3L + 1L; // epoch 3
        AttestationData att = new AttestationData();
        att.setSlot(slot);
        att.setEpoch(3L);
        assertTrue(StakeService.attestationEpochMatchesSlot(att, params),
                "the signed epoch must equal the assigned slot's epoch");
        att.setEpoch(1L);
        assertFalse(StakeService.attestationEpochMatchesSlot(att, params),
                "SX-3/H-5: a lowered epoch must not move the offence position");
    }

    @Test
    void aSeedReplacementKeepsTheBootstrapGeneration() throws Exception {
        TestParams params = TestParams.get();
        Block slash = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_SLASHING.name(), 0, 0);
        Sha256Hash stakeHash = Sha256Hash.of("seed-restake".getBytes());
        StakeRecord stake = new StakeRecord(new byte[] { 1, 2, 3 }, BigInteger.TEN,
                Sha256Hash.of("pubkey-hash".getBytes()).getBytes());
        stake.setBlockHash(stakeHash);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        // The stake itself was confirmed at position 100.
        when(store.getPosStateByServicePrefix(eq(StakeService.STAKE_CONFIRMATION_SERVICE), anyString()))
                .thenReturn(Map.of("x", "100".getBytes(StandardCharsets.UTF_8)));
        // Without the seed-replacement marker the old offence "predates" it.
        assertTrue(invokeOffencePredates(store, slash, stake, 1L),
                "precondition: old evidence would be skipped for a normal new generation");

        // With the marker the seed keeps generation 0, so it cannot escape.
        when(store.getPosState(eq(StakeService.SEED_REPLACEMENT_SERVICE), eq(stakeHash.toString())))
                .thenReturn(new byte[] { 1 });
        assertFalse(invokeOffencePredates(store, slash, stake, 1L),
                "SX-2: a re-staked genesis seed cannot make its own past offence 'predate' the seed");
    }

    @Test
    void aWithdrawalBurnWithoutAPositionDefers() {
        StakeBond bond = new StakeBond(Sha256Hash.of("b".getBytes()), Sha256Hash.of("t".getBytes()), 0,
                new byte[] { 1 }, BigInteger.ONE, 0L);
        bond.setBurnedBy(Sha256Hash.ZERO_HASH);
        bond.setBurnedAt(-1L);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        assertThrows(TransientCheckException.class,
                () -> StakeService.burnVisibleOnAncestry(bond, Sha256Hash.of("anchor".getBytes()), 10L, store),
                "H-8: an unknown burn position is missing state, not 'not burned'");
    }

    @Test
    void aWithdrawalBurnIsVisibleAtOrAfterItsPosition() throws Exception {
        StakeBond bond = new StakeBond(Sha256Hash.of("b2".getBytes()), Sha256Hash.of("t2".getBytes()), 0,
                new byte[] { 1 }, BigInteger.ONE, 0L);
        bond.setBurnedBy(Sha256Hash.ZERO_HASH);
        bond.setBurnedAt(5L);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        assertTrue(StakeService.burnVisibleOnAncestry(bond, Sha256Hash.of("anchor".getBytes()), 5L, store));
        assertFalse(StakeService.burnVisibleOnAncestry(bond, Sha256Hash.of("anchor".getBytes()), 4L, store));
    }

    @Test
    void anAppliedEvidenceMarkerBlocksADuplicateProposal() throws Exception {
        Sha256Hash evidence = Sha256Hash.of("evidence-x".getBytes());
        Sha256Hash container = Sha256Hash.of("container-x".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(eq(StakeService.SLASH_EVIDENCE_SERVICE), anyString()))
                .thenReturn(container.getBytes());
        markCanonical(store, container, true);
        assertTrue(StakeService.isEvidenceApplied(evidence, store),
                "SX-6: the durable applied marker is the duplicate check");

        when(store.getPosState(eq(StakeService.SLASH_EVIDENCE_SERVICE), anyString())).thenReturn(null);
        assertFalse(StakeService.isEvidenceApplied(evidence, store));
    }

    @Test
    void anAppliedMarkerIsIgnoredWhenItsContainerIsNotConfirmed() throws Exception {
        Sha256Hash evidence = Sha256Hash.of("evidence-y".getBytes());
        Sha256Hash container = Sha256Hash.of("container".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(eq(StakeService.SLASH_EVIDENCE_SERVICE), anyString()))
                .thenReturn(container.getBytes());
        markCanonical(store, container, false);
        assertFalse(StakeService.isEvidenceApplied(evidence, store),
                "S2: a marker whose container is unconfirmed must not block re-proposal");

        markCanonical(store, container, true);
        assertTrue(StakeService.isEvidenceApplied(evidence, store),
                "a confirmed container means the offence is already applied");
    }

    @Test
    void submitSlashingReturnsBeforeProposingAnAlreadyAppliedOffence() throws Exception {
        TestParams params = TestParams.get();
        StakeService service = new StakeService();
        // If the duplicate check is bypassed, submitSlashing reaches these null
        // collaborators and throws, failing the test.
        set(service, "networkParameters", params);
        set(service, "blockSaveService", null);
        set(service, "cacheBlockService", null);
        AttestationData a = new AttestationData();
        a.setValidatorPubkey(new byte[] { 1, 2, 3 });
        a.setSlot(1);
        a.setEpoch(0);
        AttestationData b = new AttestationData();
        b.setValidatorPubkey(new byte[] { 1, 2, 3 });
        b.setSlot(2);
        b.setEpoch(0);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Sha256Hash container = Sha256Hash.of("container-w".getBytes());
        when(store.getPosState(eq(StakeService.SLASH_EVIDENCE_SERVICE), anyString()))
                .thenReturn(container.getBytes());
        markCanonical(store, container, true);

        service.submitSlashing(a, b, store);
    }

    private static void markCanonical(BlockStoreInterface store, Sha256Hash block, boolean confirmed)
            throws Exception {
        if (confirmed) {
            when(store.getRewardChainLength(eq(block))).thenReturn(1L);
            when(store.getRewardConfirmedAtHeight(1L)).thenReturn(
                    new TXReward(block, true, false, Sha256Hash.ZERO_HASH,
                            Sha256Hash.ZERO_HASH, 1L));
        } else {
            when(store.getRewardChainLength(eq(block))).thenReturn(1L);
            when(store.getRewardConfirmedAtHeight(1L)).thenReturn(null);
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static boolean invokeOffencePredates(BlockStoreInterface store, Block slash, StakeRecord stake,
            long offencePosition) throws Exception {
        Method m = StakeService.class.getDeclaredMethod("offencePredatesGeneration", Block.class,
                StakeRecord.class, long.class, BlockStoreInterface.class);
        m.setAccessible(true);
        return (boolean) m.invoke(null, slash, stake, offencePosition, store);
    }
}
