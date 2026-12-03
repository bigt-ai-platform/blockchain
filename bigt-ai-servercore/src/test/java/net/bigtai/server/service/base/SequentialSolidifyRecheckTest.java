package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.store.BlockStoreInterface;

/**
 * M6 (2026-12-03 review): the sequential solidify path must re-run the real
 * check. It used to force Success whenever the local "validated" flags were
 * set, so a block that took the producer shortcut at ingest could be solidified
 * without the type-specific/conflict rules ever running again.
 */
class SequentialSolidifyRecheckTest {

    private static final class CountingBase extends ServiceBase {
        int checks;
        SolidityState last;

        CountingBase() {
            super(null, TestParams.get(), null, null);
        }

        @Override
        protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface store) {
        }

        @Override
        protected void connectUTXOs(Block block, BlockStoreInterface store) {
        }

        @Override
        protected void connectUTXOs(Block block, List<Transaction> transactions, BlockStoreInterface store) {
        }

        @Override
        protected void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface store) {
        }

        @Override
        public void solidifyBlock(Block block, SolidityState state, boolean setChainlengthSuccess,
                BlockStoreInterface store) {
            last = state;
        }

        @Override
        protected ServiceBaseCheck newSolidityChecker() {
            return new ServiceBaseCheck(null, TestParams.get(), null, null) {
                @Override
                public SolidityState checkSolidity(Block block, boolean throwExceptions,
                        BlockStoreInterface store, boolean allowMissingPredecessor) {
                    checks++;
                    return SolidityState.getFailState();
                }
            };
        }
    }

    @Test
    void anAlreadyValidatedBlockIsStillRecheckedBeforeSolidifying() throws BlockStoreException {
        NetworkParameters params = TestParams.get();
        Block block = Block.setBlock7(params, Sha256Hash.of("prev".getBytes()),
                Sha256Hash.of("prev-branch".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Sha256Hash hash = block.getHash();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(hash))
                .thenReturn(BlockEvaluation.build(hash, 1, 1, 0, 0, 1, false));
        when(store.get(any())).thenReturn(block);

        CountingBase base = new CountingBase();
        base.solidifyWaiting(block, store);

        assertEquals(1, base.checks,
                "M6: the sequential path must call checkSolidity even when the local flags say 'validated'");
        assertEquals(SolidityState.State.Invalid, base.last.getState(),
                "the re-check's verdict must be the one solidified, not a forced Success");
    }

    /** Sanity: the helper compiles against the real Coin/Transaction fixtures. */
    @Test
    void transferFixtureIsAValidBlockType() {
        assertEquals(BlockType.BLOCKTYPE_TRANSFER,
                Block.setBlock7(TestParams.get(), Sha256Hash.of("a".getBytes()),
                        Sha256Hash.of("b".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0).getBlockType());
        new Coin(java.math.BigInteger.ONE, NetworkParameters.BIGT_AI_TOKENID);
    }
}
