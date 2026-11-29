package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.VerificationException;
import net.bigtai.server.service.MempoolService;
import net.bigtai.wallet.FreeStandingTransactionOutput;
import net.bigtai.wallet.Wallet;

/**
 * Admission hardening from {@code plan/l0-mempool-payment-consensus-review.md}
 * (M1, M3), exercised through the real L0 mempool service.
 */
public class L0AdmissionHardeningIT extends AbstractIntegrationTest {

    private static final int CHAIN_LENGTH = 2;

    @BeforeEach
    @Override
    public void setUp() throws Exception {
        super.setUp();
        ghostService.restoreState();
        casperService.restoreState();
        Sha256Hash prev = UtilGeneseBlock.createGenesis(networkParameters).getHash();
        for (int i = 0; i < CHAIN_LENGTH; i++) {
            Block b = makeRewardBlock(prev, prev, prev);
            assertNotNull(b, "beacon " + i + " must be created");
            prev = b.getHash();
        }
        blockGraph.updateChain(false);
        assertEquals(CHAIN_LENGTH, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: chain confirmed");
    }

    private byte[] genesisKeySeed() {
        byte[] seed = new byte[32];
        java.util.Arrays.fill(seed, (byte) 0x01);
        return seed;
    }

    private UTXO genesisUtxo() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Transaction coinbaseTx = genesis.getTransactions().get(0);
        TransactionOutput out = coinbaseTx.getOutput(0);
        UTXO utxo = new UTXO();
        utxo.setHash(coinbaseTx.getHash());
        utxo.setIndex(0);
        utxo.setValue(out.getValue());
        utxo.setCoinbase(true);
        utxo.setScript(out.getScriptPubKey());
        PQKey key = PQKey.fromMLDSA(genesisKeySeed());
        utxo.setAddress(Address.fromHash160(networkParameters, key.getPubKeyHash()).toBase58());
        utxo.setBlockHash(genesis.getHash());
        utxo.setTokenid(networkParameters.BIGT_AI_TOKENID_STRING);
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        return utxo;
    }

    private Transaction spend(UTXO source, PQKey owner) throws Exception {
        FreeStandingTransactionOutput coin = new FreeStandingTransactionOutput(networkParameters, source);
        Wallet w = Wallet.fromKeys(networkParameters, owner);
        Transaction tx = new Transaction(networkParameters);
        tx.addInput(source.getBlockHash(), coin);
        // L0 admission requires a fee whenever BIG is an input.
        tx.addOutput(source.getValue().subtract(net.bigtai.core.Coin.FEE_DEFAULT),
                Address.fromHash160(networkParameters, PQKey.createNew().getPubKeyHash()));
        w.signTransaction(tx, null);
        return tx;
    }

    /**
     * M1: L0 admission used to accept a replay of an already-confirmed spend
     * (the {@code isSpent()} guard was on the durable/ORDER path only). Such a
     * transaction was batched, parked by conflict detection and re-queued with
     * its batch-mates every slot — a livelock that never paid a fee.
     */
    @Test
    public void confirmedSpendIsRejectedAtAdmission() throws Exception {
        UTXO genesis = genesisUtxo();
        PQKey owner = PQKey.fromMLDSA(genesisKeySeed());
        TransactionOutPoint op = TransactionOutPoint.fromTransactionOutPoint4(networkParameters, 0,
                genesis.getBlockHash(), genesis.getTxHash());

        // First spend: accepted, batched and confirmed by the next beacon.
        Transaction first = spend(genesis, owner);
        mempoolService.submitTransaction(first);
        Block batch = drainMempoolAndCreateBlock(tipsService.getValidatedBlockPair(store).getLeft().getBlock(),
                tipsService.getValidatedBlockPair(store).getLeft().getBlock());
        assertNotNull(batch, "the spend must be batched");
        Block beacon = makeRewardBlock();
        assertNotNull(beacon, "the spend must confirm");
        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        assertTrue(tip.getChainLength() > CHAIN_LENGTH, "precondition: the chain advanced");

        UTXO spent = getUTXO(op, store);
        assertTrue(spent.isSpent(), "precondition: the outpoint is spent on chain");

        // Replay of the same outpoint from a different transaction.
        Transaction replay = spend(genesis, owner);
        assertThrows(VerificationException.ConflictPossibleException.class,
                () -> mempoolService.submitTransaction(replay),
                "M1: a spend of an already-confirmed outpoint must be rejected at admission");
        assertEquals(0, mempoolService.size(), "the rejected replay must not be queued");
    }

    /**
     * M3: L0 used to admit payload types it can never include. They need no fee
     * or signature (no inputs), so a few thousand of them filled every mempool
     * and every batch save failed with "Block type ... is not allowed" while
     * {@code requeue} re-added them forever.
     */
    @Test
    public void payloadTypeThisChainCannotIncludeIsRejectedAtAdmission() throws Exception {
        Set<BlockType> allowed = networkParameters.getAllowedBlockTypes();
        assertTrue(!allowed.contains(BlockType.BLOCKTYPE_ORDER_OPEN),
                "precondition: L0 cannot include ORDER_OPEN blocks");

        Transaction order = new Transaction(networkParameters);
        order.setData(new byte[] { 0x01 });
        order.setDataClassName("OrderOpen");
        VerificationException.InvalidTransactionException rejected = assertThrows(
                VerificationException.InvalidTransactionException.class,
                () -> mempoolService.submitTransaction(order),
                "M3: an L1-only payload must be refused at admission, not batched forever");
        assertTrue(rejected.getMessage() != null && rejected.getMessage().contains("not allowed"),
                "the rejection must name the block type, got: " + rejected.getMessage());
        assertEquals(0, mempoolService.size());
    }
}
