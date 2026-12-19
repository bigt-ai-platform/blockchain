package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * A formal check that cannot decide yet (missing chain state) is a deferral,
 * not a pass. {@code checkChainSolidity} already stopped on any non-success
 * formal state; {@code checkSolidity} only stopped on {@code Invalid}, so a
 * handler/formality deferral fell through to the deeper checks.
 */
class CheckSolidityFormalDeferralTest {

    @Test
    void aFormalDeferralIsReturnedInsteadOfFallingThroughToFullChecks() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        block.setHeight(1);
        block.invalidateTransactionHashes();

        ServiceBaseCheck check = new ServiceBaseCheck(null, params, null, Json.jsonmapper());
        check.handlerRegistry().register(BlockType.BLOCKTYPE_TRANSFER, new BlockTypeHandler() {
            @Override
            public SolidityState checkFormal(SolidityContext ctx) {
                return SolidityState.from(ctx.block().getPrevBlockHash(), true);
            }

            @Override
            public SolidityState checkFull(SolidityContext ctx) {
                return SolidityState.getSuccessState();
            }
        });
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        SolidityState state = check.checkSolidity(block, false, store, true, false);

        assertEquals(SolidityState.State.MissingPredecessor, state.getState(),
                "a formal deferral must not be replaced by a successful full check");
    }
}
