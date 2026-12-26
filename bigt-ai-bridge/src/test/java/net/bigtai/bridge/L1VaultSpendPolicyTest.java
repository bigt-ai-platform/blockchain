package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.wallet.FreeStandingTransactionOutput;

/**
 * F4 (2026-12-26 review): an L1 chain has no genesis bridge vault and no
 * confirmed burn-anchor state, so the CROSSTANGLE handler itself rejects any
 * input spending a configured vault script, even when the transaction carries
 * a structurally valid fabricated VaultReleaseInfo.
 */
class L1VaultSpendPolicyTest {

    private static final class L1Params extends TestParams {
        L1Params() {
            this.chainId = "L1";
        }
    }

    @Test
    void aCrosstangleSpendOfAnL1VaultScriptWithFabricatedReleaseIsRejected() throws Exception {
        L1Params params = new L1Params();
        PQKey owner = PQKey.createNew();
        Address ownerAddress = Address.fromHash160(params, owner.getPubKeyHash());
        Script vaultScript = ScriptBuilder.createOutputScript(ownerAddress);
        params.setBridgeVaultScripts(Map.of(params.getChainId(),
                Utils.HEX.encode(vaultScript.getProgram())));

        Sha256Hash sourceBlock = Sha256Hash.of("vault-source-block".getBytes());
        Sha256Hash sourceTx = Sha256Hash.of("vault-source-tx".getBytes());
        UTXO vaultOut = new UTXO();
        vaultOut.setBlockHash(sourceBlock);
        vaultOut.setHash(sourceTx);
        vaultOut.setIndex(1);
        vaultOut.setValue(Coin.valueOf(1000L, NetworkParameters.BIGT_AI_TOKENID));
        vaultOut.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        vaultOut.setAddress(ownerAddress.toBase58());
        vaultOut.setScript(vaultScript);
        vaultOut.setConfirmed(true);
        vaultOut.setSpent(false);

        TestBridgeStore store = new TestBridgeStore();
        store.params = params;
        store.outputs.put(sourceBlock + ":" + sourceTx + ":1", vaultOut);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.blocks.put(genesis.getHash(), genesis);

        Transaction tx = new Transaction(params);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        tx.setToAddressInSubtangle(ownerAddress.getHash160());
        tx.setDataClassName(VaultReleaseInfo.DATA_CLASS);
        tx.setData(new VaultReleaseInfo(params.getChainId(),
                Sha256Hash.of("fabricated-anchor".getBytes()).toString(),
                sourceBlock + ":" + sourceTx + ":1", ownerAddress.toBase58(), 999L,
                NetworkParameters.BIGT_AI_TOKENID_STRING).toBytes());
        tx.addOutput(Coin.valueOf(999L, NetworkParameters.BIGT_AI_TOKENID), ownerAddress);
        FreeStandingTransactionOutput connected =
                new FreeStandingTransactionOutput(params, vaultOut);
        tx.addInput(sourceBlock, connected);
        tx.getInputs().get(0).getOutpoint().connectedOutput = connected;
        Sha256Hash sighash = tx.hashForSignature(0, vaultScript.getProgram(),
                Transaction.SigHash.ALL, false);
        tx.getInputs().get(0).setScriptSig(
                ScriptBuilder.createInputScriptForPQ(owner.sign(sighash), owner));

        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();

        L1CrosstangleHandler handler = new L1CrosstangleHandler(
                new BridgeConfiguration(), params);
        SolidityState state = handler.checkFull(SolidityContext.builder()
                .block(block)
                .store(store.proxy())
                .branchAnchor(genesis.getHash())
                .throwExceptions(true)
                .build());
        assertTrue(state.isFailState(),
                "F4: an L1 CROSSTANGLE transaction must not spend the genesis vault script, "
                        + "even with a VaultReleaseInfo payload: " + state.getState());
    }
}
