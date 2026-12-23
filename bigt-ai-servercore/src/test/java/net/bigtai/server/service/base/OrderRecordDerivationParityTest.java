package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.store.BlockStoreInterface;

/**
 * Review finding: connect and the ReferenceVerdicts overlay reconstructed an
 * OrderRecord differently (v1 normalization, token row selection, price), so
 * the same order could price or settle differently in the two paths. Both now
 * call {@link OrderRecordDerivation}; this test pins parity for v1 and v3 and
 * proves the node-local token confirmation flag cannot change the result.
 */
class OrderRecordDerivationParityTest {

    private static final TestParams PARAMS = new TestParams();
    private static final String BIG = NetworkParameters.BIGT_AI_TOKENID_STRING;
    private static final String TRADED = Utils.HEX.encode(new byte[] { 7, 7, 7, 7 });
    private static final Sha256Hash LOW_ISSUANCE = Sha256Hash.of("low-issuance".getBytes(StandardCharsets.UTF_8));
    private static final Sha256Hash HIGH_ISSUANCE = Sha256Hash.of("high-issuance".getBytes(StandardCharsets.UTF_8));

    private static Token token(Sha256Hash blockHash, long index, boolean confirmed, int decimals) {
        Token token = new Token();
        token.setTokenid(TRADED);
        token.setTokenindex(index);
        token.setBlockHash(blockHash);
        token.setConfirmed(confirmed);
        token.setDecimals(decimals);
        return token;
    }

    private static List<Token> tokenRows(boolean lowConfirmed) {
        // Sorting is by index then block hash; which named hash sorts lower is
        // irrelevant, the expected decimals below follow the same comparison.
        Token low = token(LOW_ISSUANCE, 0, lowConfirmed, 6);
        Token high = token(HIGH_ISSUANCE, 0, !lowConfirmed, 2);
        return List.of(low, high);
    }

    private static Block orderBlock(int version) {
        OrderOpenInfo info = new OrderOpenInfo();
        if (version == 1) {
            info.setVersion(1);
            info.setTargetValue(BigInteger.TEN);
            info.setTargetTokenid(BIG); // SELL: target is the base token, offer is the burned token.
            info.setBeneficiaryPubKey(new byte[] { 1, 2, 3 });
            info.setBeneficiaryAddress("beneficiary");
            info.setValidFromTime(1_000_000L);
            info.setValidToTime(2_000_000L);
        } else {
            info = new OrderOpenInfo(BigInteger.TEN, TRADED, new byte[] { 1, 2, 3 }, 2_000_000L, 1_000_000L,
                    Side.BUY, "beneficiary", BIG, BigInteger.ONE, BigInteger.TEN, BIG);
        }
        Transaction tx = new Transaction(PARAMS);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        if (version == 1) {
            Sha256Hash fundingBlock = Sha256Hash.of("v1-funding-block".getBytes(StandardCharsets.UTF_8));
            Sha256Hash fundingTx = Sha256Hash.of("v1-funding-tx".getBytes(StandardCharsets.UTF_8));
            tx.addInput(fundingBlock, fundingTx, 0, new Script(new byte[] { 0x51 }));
        }
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);
        return block;
    }

    private static BlockStoreInterface store(Block block, boolean lowConfirmed) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(TRADED)).thenAnswer(inv -> tokenRows(lowConfirmed));
        if (block.getTransactions().get(0).getInputs() != null
                && !block.getTransactions().get(0).getInputs().isEmpty()) {
            UTXO funding = new UTXO();
            funding.setBlockHash(block.getTransactions().get(0).getInputs().get(0).getOutpoint().getBlockHash());
            funding.setHash(block.getTransactions().get(0).getInputs().get(0).getOutpoint().getTxHash());
            funding.setIndex(0);
            funding.setValue(new Coin(BigInteger.valueOf(100), Utils.HEX.decode(TRADED)));
            when(store.getTransactionOutput(funding.getBlockHash(), funding.getTxHash(), 0L)).thenReturn(funding);
        }
        return store;
    }

    private static BlockStoreInterface referenceOverlay(BlockStoreInterface raw, Block block) throws Exception {
        Class<?> effectsType = Class.forName("net.bigtai.server.service.base.ReferenceVerdicts$Effects");
        Constructor<?> ctor = effectsType.getDeclaredConstructor(long.class);
        ctor.setAccessible(true);
        Object effects = ctor.newInstance(10L);
        Method accept = effectsType.getDeclaredMethod("accept", Block.class);
        accept.setAccessible(true);
        accept.invoke(effects, block);
        Method effective = ReferenceVerdicts.class.getDeclaredMethod(
                "effectiveStore", BlockStoreInterface.class, effectsType);
        effective.setAccessible(true);
        return (BlockStoreInterface) effective.invoke(null, raw, effects);
    }

    private void assertParity(int version) throws Exception {
        Block block = orderBlock(version);
        BlockStoreInterface raw = store(block, true);
        OrderRecord connect = OrderRecordDerivation.derive(block, PARAMS, raw, false);
        OrderRecord connectFlagsFlipped = OrderRecordDerivation.derive(block, PARAMS, store(block, false), false);
        OrderRecord overlay = referenceOverlay(raw, block).getOrder(block.getHash(), Sha256Hash.ZERO_HASH);

        assertNotNull(overlay, "the overlay must derive the confirmed order");
        assertTrue(OrderRecordDerivation.sameDerivedFields(connect, overlay),
                "connect and ReferenceVerdicts must derive the same fields for v" + version);
        assertTrue(OrderRecordDerivation.sameDerivedFields(connect, connectFlagsFlipped),
                "node-local token confirmation flags must not change the derived record");
        assertEquals(connect.getTokenDecimals(), overlay.getTokenDecimals());
        assertEquals(connect.getPrice(), overlay.getPrice());
        assertEquals(connect.getOfferValue(), overlay.getOfferValue());
        assertEquals(connect.getOfferTokenid(), overlay.getOfferTokenid());
        long expectedDecimals = LOW_ISSUANCE.toString().compareTo(HIGH_ISSUANCE.toString()) < 0 ? 6 : 2;
        assertEquals(expectedDecimals, connect.getTokenDecimals(),
                "selection must follow token index then block hash, not isConfirmed");
    }

    @Test
    void versionThreeOrderDerivesIdenticallyForConnectAndOverlay() throws Exception {
        assertParity(3);
    }

    @Test
    void versionOneOrderDerivesIdenticallyForConnectAndOverlay() throws Exception {
        assertParity(1);
    }
}
