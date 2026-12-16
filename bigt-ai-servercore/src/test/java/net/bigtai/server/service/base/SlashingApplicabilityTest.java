package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * Item 12 (2026-12-19) and item 3 (2026-12-20): a SLASHING proof is
 * authenticated but must APPLY to a key that was active at the offence epoch on
 * the confirming branch. The verdict comes from the branch-keyed active set, not
 * the node's current rows: a later slash or exit must not make a second
 * container (or an earlier offence) invalid. {@code SlashingApplicabilityDbTest}
 * covers the same rule against the real PostgreSQL reader.
 */
class SlashingApplicabilityTest {

    private final NetworkParameters params = TestParams.get();
    private final Block genesis = UtilGeneseBlock.createGenesis(params);
    private final Sha256Hash anchor = genesis.getHash();

    private BlockStoreInterface emptyBranchStore() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getParams()).thenReturn(params);
        when(store.get(anchor)).thenReturn(genesis);
        when(store.getRewardChainLength(anchor)).thenReturn(0L);
        when(store.getRewardConfirmed(anchor)).thenReturn(true);
        return store;
    }

    @Test
    void aKeyActiveAtTheOffenceEpochApplies() throws Exception {
        PQKey validator = PQKey.createNew();
        BlockStoreInterface store = emptyBranchStore();
        StakeRecord record = new StakeRecord(validator.getPubKey(), java.math.BigInteger.TEN,
                validator.getPubKeyHash());
        record.setActivatedEpoch(0L);
        when(store.getActiveStakeDepositsOnAncestryAtPosition(anyLong(), any(), anyLong()))
                .thenReturn(List.of(record));
        assertTrue(ServiceBaseCheck.slashAppliesToActiveValidator(store, anchor,
                validator.getPubKey(), 4L));
    }

    @Test
    void aRowSlashedAtTheTipIsStillApplicableForTheEarlierEpoch() throws Exception {
        PQKey validator = PQKey.createNew();
        BlockStoreInterface store = emptyBranchStore();
        StakeRecord record = new StakeRecord(validator.getPubKey(), java.math.BigInteger.TEN,
                validator.getPubKeyHash());
        record.setActivatedEpoch(0L);
        record.setSlashed(true);
        when(store.getActiveStakeDepositsOnAncestryAtPosition(anyLong(), any(), anyLong()))
                .thenReturn(List.of(record));
        assertTrue(ServiceBaseCheck.slashAppliesToActiveValidator(store, anchor,
                validator.getPubKey(), 4L),
                "the local slashed flag is a tip fact, not an epoch-boundary fact");
    }

    @Test
    void aRowExitingAtTheTipIsStillApplicableForTheEarlierEpoch() throws Exception {
        PQKey validator = PQKey.createNew();
        BlockStoreInterface store = emptyBranchStore();
        StakeRecord record = new StakeRecord(validator.getPubKey(), java.math.BigInteger.TEN,
                validator.getPubKeyHash());
        record.setActivatedEpoch(0L);
        record.setExiting(true);
        record.setWithdrawableEpoch(100L);
        when(store.getActiveStakeDepositsOnAncestryAtPosition(anyLong(), any(), anyLong()))
                .thenReturn(List.of(record));
        assertTrue(ServiceBaseCheck.slashAppliesToActiveValidator(store, anchor,
                validator.getPubKey(), 4L),
                "exiting after the offence epoch does not erase the offence");
    }

    @Test
    void aKeyThatIsNotActiveThereDoesNotApply() throws Exception {
        PQKey validator = PQKey.createNew();
        PQKey stranger = PQKey.createNew();
        BlockStoreInterface store = emptyBranchStore();
        StakeRecord record = new StakeRecord(stranger.getPubKey(), java.math.BigInteger.TEN,
                stranger.getPubKeyHash());
        record.setActivatedEpoch(0L);
        when(store.getActiveStakeDepositsOnAncestryAtPosition(anyLong(), any(), anyLong()))
                .thenReturn(List.of(record));
        assertFalse(ServiceBaseCheck.slashAppliesToActiveValidator(store, anchor,
                validator.getPubKey(), 4L));
    }

    @Test
    void anEmptyActiveSetDoesNotApply() throws Exception {
        PQKey validator = PQKey.createNew();
        BlockStoreInterface store = emptyBranchStore();
        when(store.getActiveStakeDepositsOnAncestryAtPosition(anyLong(), any(), anyLong()))
                .thenReturn(List.of());
        assertFalse(ServiceBaseCheck.slashAppliesToActiveValidator(store, anchor,
                validator.getPubKey(), 4L));
    }
}
