package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * K3 (2026-12-05 review), decided: a counted vote's SOURCE must be an ancestor
 * of the TARGET and its declared epoch must be the source block's chain epoch.
 * The local "this node justified it" shortcut is gone, so a source can no
 * longer bind a target it does not sit under on this branch.
 *
 * <p>The stricter "must be the unique highest block at the epoch" walk was
 * rejected: the justified checkpoint is a DERIVED object, and the project's
 * clean-vote fixtures show a legitimate source that is not the highest block at
 * that epoch. Requiring exact canonicality would reject honest votes and, with
 * surround enabled, false-slash them. Surround therefore stays disabled.
 */
class SourceBindingTest {

    @Test
    void anAncestorWithTheMatchingEpochCounts() throws Exception {
        Fixture f = new Fixture();
        assertTrue(f.casper.isCountableJustificationSource(f.target, f.a.getHash(), 1L, f.store));
    }

    @Test
    void aSiblingIsNotASource() throws Exception {
        Fixture f = new Fixture();
        assertFalse(f.casper.isCountableJustificationSource(f.target, f.sibling.getHash(), 1L, f.store),
                "a source must sit under the target on this branch");
    }

    @Test
    void aDeclaredEpochThatIsNotTheSourceBlocksEpochIsRejected() throws Exception {
        Fixture f = new Fixture();
        assertFalse(f.casper.isCountableJustificationSource(f.target, f.a.getHash(), 0L, f.store));
        assertFalse(f.casper.isCountableJustificationSource(f.target, f.a.getHash(), 2L, f.store));
    }

    private static final class Fixture {
        final NetworkParameters params = TestParams.get();
        final Block genesis = UtilGeneseBlock.createGenesis(params);
        final Block a;
        final Block b;
        final Block sibling;
        final BlockStoreInterface store = mock(BlockStoreInterface.class);
        final CasperService casper = new CasperService();
        final CasperService.Checkpoint target;

        Fixture() throws Exception {
            a = beacon(params, genesis.getHash(), 1L, 1);
            b = beacon(params, a.getHash(), 2L, 2);
            sibling = beacon(params, genesis.getHash(), 1L, 3);
            when(store.get(genesis.getHash())).thenReturn(genesis);
            when(store.get(a.getHash())).thenReturn(a);
            when(store.get(b.getHash())).thenReturn(b);
            when(store.get(sibling.getHash())).thenReturn(sibling);
            long spe = params.getSlotsPerEpoch();
            when(store.getRewardChainLength(a.getHash())).thenReturn(1L * spe);
            when(store.getRewardChainLength(b.getHash())).thenReturn(2L * spe);
            when(store.getRewardChainLength(sibling.getHash())).thenReturn(1L * spe);
            set(casper, "networkParameters", params);
            target = casper.ensureCheckpoint(1L, b.getHash());
        }

        private static Block beacon(NetworkParameters params, Sha256Hash prev, long epoch, int seed)
                throws Exception {
            Block block = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
            Transaction tx = new Transaction(params);
            tx.setDataClassName("RewardInfo");
            tx.setData(new RewardInfo(prev, new HashSet<>(), epoch * params.getSlotsPerEpoch()).toByteArray());
            block.addTransaction(tx);
            block.setTime(1_600_000_000L + seed);
            return block;
        }

        private static void set(Object target, String name, Object value) throws Exception {
            java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        }
    }
}
