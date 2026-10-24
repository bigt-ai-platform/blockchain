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
import net.bigtangle.layer1.params.SocialL1Params;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.service.base.handler.BlockTypeHandler;
import net.bigtangle.server.service.base.handler.SolidityContext;
import net.bigtangle.utils.Json;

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
        PQKey.fromPublicOnly(net.bigtangle.core.Utils.HEX.decode(hex));
    }

    @Test
    public void unsignedMintRejectedFromGenesis() throws Exception {
        Block b = crosstangle(1, unsignedMint("bb"));
        assertTrue(handler().checkFull(SolidityContext.builder().block(b).build()).isFailState());
    }
}
