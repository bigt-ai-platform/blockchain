package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.store.BlockStoreInterface;

/**
 * Item 12 (2026-12-19 review): a SLASHING proof is authenticated but used to
 * skip applicability, so a key that never held a bond at the offence epoch
 * could be slashed. The check is a chain fact: was the key active at that
 * epoch on the confirming branch?
 */
class SlashingApplicabilityTest {

    private final Sha256Hash anchor = Sha256Hash.of("anchor".getBytes());

    @Test
    void aKeyActiveAtTheOffenceEpochApplies() throws Exception {
        PQKey validator = PQKey.createNew();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        StakeRecord record = new StakeRecord(validator.getPubKey(), java.math.BigInteger.TEN,
                validator.getPubKeyHash());
        record.setActivatedEpoch(0L);
        when(store.getAllStakeDeposits())
                .thenReturn(List.of(record));
        assertTrue(ServiceBaseCheck.slashAppliesToActiveValidator(store, anchor,
                validator.getPubKey(), 4L));
    }

    @Test
    void aKeyThatIsNotActiveThereDoesNotApply() throws Exception {
        PQKey validator = PQKey.createNew();
        PQKey stranger = PQKey.createNew();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        StakeRecord record = new StakeRecord(stranger.getPubKey(), java.math.BigInteger.TEN,
                stranger.getPubKeyHash());
        record.setActivatedEpoch(0L);
        when(store.getAllStakeDeposits())
                .thenReturn(List.of(record));
        assertFalse(ServiceBaseCheck.slashAppliesToActiveValidator(store, anchor,
                validator.getPubKey(), 4L));
    }

    @Test
    void anEmptyActiveSetDoesNotApply() throws Exception {
        PQKey validator = PQKey.createNew();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getAllStakeDeposits())
                .thenReturn(List.of());
        assertFalse(ServiceBaseCheck.slashAppliesToActiveValidator(store, anchor,
                validator.getPubKey(), 4L));
    }
}
