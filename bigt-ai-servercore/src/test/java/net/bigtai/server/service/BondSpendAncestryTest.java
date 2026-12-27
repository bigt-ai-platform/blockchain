package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.UTXO;
import net.bigtai.store.BlockStoreInterface;

/**
 * H-3 / R5-REG (2026-12-17 review): bond weight is decided from the
 * branch-scoped spend index, never from this node's {@code outputs.spent} flag
 * or its single spender column. Two stores with different local histories must
 * return the same verdict for the same epoch.
 */
class BondSpendAncestryTest {

    @Test
    void aSpendIndexRowOnTheAnchorDecidesWeightRegardlessOfTheLocalFlag() throws Exception {
        Sha256Hash anchor = Sha256Hash.of("anchor-beacon".getBytes());
        StakeBond bond = bond();

        // X's local output says spent by a real spender; Y's local row says
        // unspent (or a different spender). Both have the SAME spend index.
        BlockStoreInterface storeX = mock(BlockStoreInterface.class);
        when(storeX.getSpendIndexes(any(), any(), anyLong()))
                .thenReturn(List.of(new BlockStoreInterface.SpendIndexEntry(
                        Sha256Hash.of("spender".getBytes()), 50L, anchor)));
        when(storeX.getTransactionOutput(any(), any(), anyLong())).thenReturn(spentUtxo(true));

        BlockStoreInterface storeY = mock(BlockStoreInterface.class);
        when(storeY.getSpendIndexes(any(), any(), anyLong()))
                .thenReturn(List.of(new BlockStoreInterface.SpendIndexEntry(
                        Sha256Hash.of("spender".getBytes()), 50L, anchor)));
        when(storeY.getTransactionOutput(any(), any(), anyLong())).thenReturn(spentUtxo(false));

        assertTrue(StakeService.bondSpentOnAncestry(bond, anchor, 50L, storeX),
                "the index says the bond is spent at this anchor (X)");
        assertTrue(StakeService.bondSpentOnAncestry(bond, anchor, 50L, storeY),
                "the same index must decide weight even when Y's local flag says unspent");
    }

    @Test
    void aLocalSpentFlagWithoutAnIndexRowDoesNotRemoveWeight() throws Exception {
        Sha256Hash anchor = Sha256Hash.of("anchor-beacon-2".getBytes());
        StakeBond bond = bond();

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getSpendIndexes(any(), any(), anyLong())).thenReturn(List.of());
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(spentUtxo(true));

        assertFalse(StakeService.bondSpentOnAncestry(bond, anchor, 50L, store),
                "H-3: a local spent flag is not a chain fact and must not remove weight");
    }

    private static StakeBond bond() {
        return new StakeBond(Sha256Hash.of("stake-block".getBytes()),
                Sha256Hash.of("stake-tx".getBytes()), 0, new byte[] { 1, 2, 3 },
                net.bigtai.core.StakeWeights.MIN_STAKE, 0L);
    }

    private static UTXO spentUtxo(boolean spent) {
        UTXO utxo = new UTXO();
        utxo.setSpent(spent);
        if (spent) {
            utxo.setSpenderBlockHash(Sha256Hash.of("local-spender".getBytes()));
        }
        return utxo;
    }
}
