package net.bigtai.server.fee;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.params.TestParams;

class FeeExemptionTest {

    private static Block block(BlockType type) {
        Block b = Block.setBlock7(new TestParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                type.name(), 0, 0);
        return b;
    }

    private static Transaction withInput(TestParams params) {
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 0, new net.bigtai.script.Script(new byte[] {}));
        tx.addOutput(new TransactionOutput(params, tx, Coin.valueOf(1), new byte[] {}));
        return tx;
    }

    @Test
    void protocolShapesAreExemptButExtraTransactionsAreNot() {
        TestParams params = new TestParams();
        Block beacon = block(BlockType.BLOCKTYPE_BEACON);
        Transaction reward = new Transaction(params);
        assertTrue(FeeExemption.isProtocolExempt(beacon, reward, false, true, false));
        Transaction ordinary = withInput(params);
        assertFalse(FeeExemption.isProtocolExempt(beacon, ordinary, false, false, false),
                "an input-bearing transfer in a beacon must still pay");

        Block slashing = block(BlockType.BLOCKTYPE_SLASHING);
        Transaction proof = withInput(params);
        proof.setDataClassName("SlashingProof");
        assertTrue(FeeExemption.isProtocolExempt(slashing, proof, false, false, false));
        Transaction notProof = withInput(params);
        assertFalse(FeeExemption.isProtocolExempt(slashing, notProof, false, false, false));

        Block exit = block(BlockType.BLOCKTYPE_EXIT);
        Transaction exitTx = withInput(params);
        exitTx.setDataClassName("ExitRequest");
        assertTrue(FeeExemption.isProtocolExempt(exit, exitTx, false, false, false));

        Block stake = block(BlockType.BLOCKTYPE_STAKE);
        Transaction stakeTx = withInput(params);
        stakeTx.setDataClassName("StakeDeposit");
        assertTrue(FeeExemption.isProtocolExempt(stake, stakeTx, false, false, false));

        Block cross = block(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction anchor = new Transaction(params);
        anchor.setDataClassName("LayerAnchor");
        assertTrue(FeeExemption.isProtocolExempt(cross, anchor, false, false, false));
        Transaction burn = withInput(params);
        burn.setDataClassName("BridgeBurnInfo");
        assertFalse(FeeExemption.isProtocolExempt(cross, burn, false, false, false),
                "a bridge burn pays a fee on top of the burned BIG");
    }

    @Test
    void exactCrosstangleBlockExemptionDoesNotCoverArbitraryDataClass() {
        TestParams params = new TestParams();
        Block cross = block(BlockType.BLOCKTYPE_CROSSTANGLE);
        Transaction tx = withInput(params);
        tx.setDataClassName("UserSettingDataInfo");
        assertFalse(FeeExemption.isProtocolExempt(cross, tx, false, false, true));
    }

    @Test
    void admissionExemptionRequiresProtocolRouteAndCarrierShape() {
        TestParams params = new TestParams();
        Transaction fakeStake = withInput(params);
        fakeStake.setDataClassName("StakeDeposit");
        assertFalse(FeeExemption.isProtocolExemptForAdmission(
                BlockType.BLOCKTYPE_TRANSFER, fakeStake),
                "a transfer labelled like a stake is not exempt at mempool admission");

        Transaction valuedAnchor = withInput(params);
        valuedAnchor.setDataClassName("LayerAnchor");
        assertFalse(FeeExemption.isProtocolExemptForAdmission(
                BlockType.BLOCKTYPE_CROSSTANGLE, valuedAnchor),
                "only the value-free anchor carrier may skip the mempool fee");

        Transaction anchorCarrier = new Transaction(params);
        anchorCarrier.setDataClassName("LayerAnchor");
        assertTrue(FeeExemption.isProtocolExemptForAdmission(
                BlockType.BLOCKTYPE_CROSSTANGLE, anchorCarrier));
    }
}
