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

    private static boolean invokeOffencePredates(BlockStoreInterface store, Block slash, StakeRecord stake,
            long offencePosition) throws Exception {
        Method m = StakeService.class.getDeclaredMethod("offencePredatesGeneration", Block.class,
                StakeRecord.class, long.class, BlockStoreInterface.class);
        m.setAccessible(true);
        return (boolean) m.invoke(null, slash, stake, offencePosition, store);
    }
}
