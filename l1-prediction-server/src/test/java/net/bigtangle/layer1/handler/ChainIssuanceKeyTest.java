package net.bigtangle.layer1.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtangle.bridge.ChainIssuanceKey;
import net.bigtangle.bridge.L1CrosstangleHandler;
import net.bigtangle.core.Address;
import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.Coin;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.core.Utils;
import net.bigtangle.layer1.params.PredictionL1Params;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.service.base.handler.SolidityContext;
import net.bigtangle.utils.Json;

public class ChainIssuanceKeyTest {

    private final NetworkParameters params = new PredictionL1Params();

    @Test
    public void issuanceKeyResourceParses() throws Exception {
        String hex = ChainIssuanceKey.read(ChainIssuanceKey.resourceFor(params));
        assertEquals(5196, hex.length());
        PQKey.fromPublicOnly(Utils.HEX.decode(hex));
    }

    @Test
    public void genesisMintsNothing() {
        assertTrue(UtilGeneseBlock.createGenesis(params).getTransactions().get(0).getOutputs().isEmpty());
    }

    @Test
    public void unsignedMintRejected() throws Exception {
        Address to = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Transaction tx = new Transaction(params);
        tx.setDataClassName(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", params.getChainId(),
                "lockBlockHash", "aa", "lockIndex", 0)));
        tx.addOutput(Coin.valueOf(1_000, NetworkParameters.BIGTANGLE_TOKENID), to);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        b.addTransaction(tx);
        String hex = ChainIssuanceKey.read(ChainIssuanceKey.resourceFor(params));
        assertTrue(ChainIssuanceKey.handler(hex, params)
                .checkFull(SolidityContext.builder().block(b).build()).isFailState());
    }
}
