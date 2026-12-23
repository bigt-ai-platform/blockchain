package net.bigtai.layer1.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.ChainIssuanceKey;
import net.bigtai.bridge.L1CrosstangleHandler;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.layer1.params.ContractL1Params;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.utils.Json;

public class ChainIssuanceKeyTest {

    private final NetworkParameters params = new ContractL1Params();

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
                "lockBlockHash", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "lockIndex", 0)));
        tx.addOutput(Coin.valueOf(1_000, NetworkParameters.BIGT_AI_TOKENID), to);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        b.addTransaction(tx);
        String hex = ChainIssuanceKey.read(ChainIssuanceKey.resourceFor(params));
        assertTrue(ChainIssuanceKey.handler(hex, params)
                .checkFull(SolidityContext.builder().block(b).build()).isFailState());
    }
}
