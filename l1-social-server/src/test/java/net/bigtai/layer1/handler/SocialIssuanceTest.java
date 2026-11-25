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
import net.bigtai.layer1.params.SocialL1Params;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.utils.Json;

public class SocialIssuanceTest {

    private final NetworkParameters params = new SocialL1Params();

    private Block crosstangle(long height, Transaction tx) {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        b.setHeight(height);
        b.addTransaction(tx);
        return b;
    }

    private Transaction unsignedMint(String lockBlockHash) throws Exception {
        Address to = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Transaction tx = new Transaction(params);
        tx.setDataClassName(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", "SOCIAL",
                "lockBlockHash", lockBlockHash, "lockIndex", 0)));
        tx.addOutput(Coin.valueOf(33_000_000, NetworkParameters.BIGTANGLE_TOKENID), to);
        return tx;
    }

    private BlockTypeHandler handler() throws Exception {
        return ChainIssuanceKey.handler(SocialHandlerConfiguration.readIssuancePubKey(), params);
    }

    @Test
    public void issuanceKeyResourceParses() throws Exception {
        String hex = SocialHandlerConfiguration.readIssuancePubKey();
        assertEquals(5196, hex.length());
        PQKey.fromPublicOnly(net.bigtai.core.Utils.HEX.decode(hex));
    }

    @Test
    public void unsignedMintRejectedFromGenesis() throws Exception {
        Block b = crosstangle(1, unsignedMint("bb"));
        assertTrue(handler().checkFull(SolidityContext.builder().block(b).build()).isFailState());
    }
}
