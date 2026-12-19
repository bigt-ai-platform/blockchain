package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.Coin;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.wallet.FreeStandingTransactionOutput;

/**
 * 2026-12-22 review item 24: the escrow split that feeds the epoch fee pool
 * must be derived from the beacon's settlement chainlength, never from this
 * node's current confirmed tip. The cache must also be keyed by the settlement
 * context: the same block evaluated before and after the activation boundary
 * yields two different, deterministic values.
 */
class FeeSurplusSettlementContextTest {

    private static final BigInteger OFFER = BigInteger.valueOf(7_000_000);
    private static final BigInteger FEE = BigInteger.valueOf(2_500);

    private static NetworkParameters orderParams(long hardeningChainlength) {
        TestParams params = new TestParams() {
            @Override
            public boolean orderSettlementChain() {
                return true;
            }
        };
        params.setHardeningChainlength(hardeningChainlength);
        return params;
    }

    private static Block orderOpenBlock(NetworkParameters params) {
        BigInteger burned = OFFER.add(FEE);
        UTXO funding = new UTXO();
        funding.setValue(new Coin(burned, NetworkParameters.BIGT_AI_TOKENID));
        funding.setBlockHash(Sha256Hash.of("fee-context-funding".getBytes()));
        funding.setHash(Sha256Hash.of("fee-context-tx".getBytes()));
        funding.setIndex(0);
        funding.setScript(new Script(new byte[] { 0x51 }));

        OrderOpenInfo info = new OrderOpenInfo();
        info.setVersion(3);
        info.setOfferTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setOfferValue(OFFER);
        info.setTargetValue(BigInteger.ONE);
        info.setPrice(BigInteger.ONE);
        info.setTargetTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setOrderBaseToken(NetworkParameters.BIGT_AI_TOKENID_STRING);
        info.setBeneficiaryPubKey(new byte[] { 4, 5, 6 });
        info.setBeneficiaryAddress("addr");
        info.setValidFromTime(0L);
        info.setValidToTime(1L);

        Transaction tx = new Transaction(params);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        tx.addInput(funding.getBlockHash(), new FreeStandingTransactionOutput(params, funding));
        tx.getInputs().get(0).getOutpoint().connectedOutput =
                new FreeStandingTransactionOutput(params, funding);

        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                net.bigtai.core.BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);
        return block;
    }

    private static TXReward head(long chainlength) {
        TXReward reward = new TXReward();
        reward.setChainLength(chainlength);
        return reward;
    }

    @Test
    void settlementChainlengthDecidesTheEscrowSplitAndTheCacheIsContextKeyed() throws Exception {
        NetworkParameters params = orderParams(100L);
        Block block = orderOpenBlock(params);
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        // Evaluated for a beacon at chainlength 99 (pre-activation): historical
        // whole-burn fee result.
        BigInteger before = SlotService.computeFeeSurplus(block, store, params, 99L);
        assertEquals(0, before.compareTo(OFFER.add(FEE)),
                "pre-activation must keep the historical whole-burn surplus, got " + before);

        // Evaluated for a beacon at chainlength 100 (post-activation): only the
        // attached fee is revenue; the cache entry for 99 must not be reused.
        BigInteger after = SlotService.computeFeeSurplus(block, store, params, 100L);
        assertEquals(0, after.compareTo(FEE),
                "post-activation must subtract the declared escrow, got " + after);

        // Re-evaluating the earlier height is still deterministic.
        assertEquals(0, SlotService.computeFeeSurplus(block, store, params, 99L).compareTo(before));
    }

    @Test
    void nodeLocalConfirmedTipDoesNotChangeTheFeeVerdict() throws Exception {
        NetworkParameters params = orderParams(100L);
        Block block = orderOpenBlock(params);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        // Stale local tip: below the activation boundary. The post-activation
        // settlement height must still subtract the escrow.
        when(store.getMaxConfirmedReward()).thenReturn(head(1L));

        BigInteger atBoundary = SlotService.computeFeeSurplus(block, store, params, 100L);
        assertEquals(0, atBoundary.compareTo(FEE),
                "settlement chainlength 100 must be post-activation even with a lagging local tip");

        // Local tip far ahead: the pre-activation settlement height must still
        // keep the historical whole-burn result.
        when(store.getMaxConfirmedReward()).thenReturn(head(5_000L));
        BigInteger belowBoundary = SlotService.computeFeeSurplus(block, store, params, 99L);
        assertEquals(0, belowBoundary.compareTo(OFFER.add(FEE)),
                "settlement chainlength 99 must be pre-activation even with an ahead local tip");
    }

    @Test
    void legacyOverloadDoesNotReadTheLocalConfirmedTip() throws Exception {
        NetworkParameters params = orderParams(100L);
        Block block = orderOpenBlock(params);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getMaxConfirmedReward()).thenReturn(head(10_000L));

        BigInteger legacy = SlotService.computeFeeSurplus(block, store, params);
        assertEquals(0, legacy.compareTo(OFFER.add(FEE)),
                "the legacy overload must be deterministic and must not consult the local tip");
    }

    @Test
    void sameClassSameIdParametersAtDifferentActivationHeightsDoNotShareCache() throws Exception {
        NetworkParameters post = orderParams(200L);
        NetworkParameters pre = orderParams(201L);
        assertEquals(post.getClass(), pre.getClass());
        assertEquals(post.getId(), pre.getId());
        assertEquals(post, pre, "the two instances are equal under NetworkParameters.equals");
        Block block = orderOpenBlock(post);
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        BigInteger atActiveBoundary = SlotService.computeFeeSurplus(block, store, post, 200L);
        assertEquals(0, atActiveBoundary.compareTo(FEE),
                "the post-activation parameter set subtracts the declared escrow");

        BigInteger stillInactive = SlotService.computeFeeSurplus(block, store, pre, 200L);
        assertEquals(0, stillInactive.compareTo(OFFER.add(FEE)),
                "a distinct parameter instance with a different activation height must not "
                        + "reuse the cached post-activation fee");
    }
}
