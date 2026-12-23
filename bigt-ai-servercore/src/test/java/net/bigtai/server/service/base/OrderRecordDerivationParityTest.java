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
import java.util.ArrayList;
import java.util.Comparator;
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
import net.bigtai.core.TokenInfo;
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
 * call {@link OrderRecordDerivation} and select only token rows whose issuance
 * is accepted/confirmed on the branch, so an unconfirmed/losing row - even one
 * with a lower block hash - cannot decide token decimals or the derived price.
 */
class OrderRecordDerivationParityTest {

    private static final TestParams PARAMS = new TestParams();
    private static final String BIG = NetworkParameters.BIGT_AI_TOKENID_STRING;
    private static final String TRADED = Utils.HEX.encode(new byte[] { 7, 7, 7, 7 });

    /** Losing/unconfirmed row: the all-zero hash is lower than any accepted row. */
    private static final Sha256Hash EXTRA_ISSUANCE = Sha256Hash.ZERO_HASH;
    private static final Block ACCEPTED_BLOCK_4 = tokenCreationBlock(4);
    private static final Block ACCEPTED_BLOCK_2 = tokenCreationBlock(2);
    private static final int EXPECTED_ACCEPTED_DECIMALS =
            ACCEPTED_BLOCK_4.getHash().toString().compareTo(ACCEPTED_BLOCK_2.getHash().toString()) < 0
                    ? 4 : 2;

    private static Token token(Sha256Hash blockHash, long index, boolean confirmed, int decimals) {
        Token token = new Token();
        token.setTokenid(TRADED);
        token.setTokenindex(index);
        token.setBlockHash(blockHash);
        token.setConfirmed(confirmed);
        token.setDecimals(decimals);
        return token;
    }

    /**
     * Raw token table: the extra row is unconfirmed, the two accepted rows are
     * marked confirmed. The extra row is deliberately lower-hash so an
     * unfiltered selector would pick it.
     */
    private static List<Token> tokenRows() {
        return List.of(
                token(EXTRA_ISSUANCE, 0, false, 8),
                token(ACCEPTED_BLOCK_4.getHash(), 0, true, 4),
                token(ACCEPTED_BLOCK_2.getHash(), 0, true, 2));
    }

    private static Block tokenCreationBlock(int decimals) {
        Token token = token(Sha256Hash.ZERO_HASH, 0, false, decimals);
        TokenInfo info = new TokenInfo();
        info.setToken(token);
        Transaction tx = new Transaction(PARAMS);
        tx.setDataClassName("TokenInfo");
        tx.setData(info.toByteArray());
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TOKEN_CREATION.name(), 0, 0);
        block.addTransaction(tx);
        return block;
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

    private static BlockStoreInterface store(Block block) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID(TRADED)).thenAnswer(inv -> new ArrayList<>(tokenRows()));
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
        // Accept the two branch issuances; the extra (lowest-hash) row is left
        // out of the accepted branch effects.
        accept.invoke(effects, ACCEPTED_BLOCK_4);
        accept.invoke(effects, ACCEPTED_BLOCK_2);
        accept.invoke(effects, block);
        Method effective = ReferenceVerdicts.class.getDeclaredMethod(
                "effectiveStore", BlockStoreInterface.class, effectsType);
        effective.setAccessible(true);
        return (BlockStoreInterface) effective.invoke(null, raw, effects);
    }

    private void assertParity(int version) throws Exception {
        Block block = orderBlock(version);
        BlockStoreInterface raw = store(block);
        BlockStoreInterface overlay = referenceOverlay(raw, block);

        // Connect-side derivation from the raw branch snapshot (the accepted
        // rows are the locally confirmed ones; the lower-hash extra row is not).
        OrderRecord connect = OrderRecordDerivation.derive(block, PARAMS, raw, false);
        // Connect using the branch overlay (the same branch snapshot shape the
        // confirmation path uses).
        OrderRecord connectOnBranch = OrderRecordDerivation.derive(block, PARAMS, overlay, false);
        // Confirmation-side derivation through the overlay.
        OrderRecord confirm = overlay.getOrder(block.getHash(), Sha256Hash.ZERO_HASH);

        assertNotNull(confirm, "the overlay must derive the confirmed order");
        assertTrue(OrderRecordDerivation.sameDerivedFields(connect, confirm),
                "connect and ReferenceVerdicts must derive the same fields for v" + version);
        assertTrue(OrderRecordDerivation.sameDerivedFields(connectOnBranch, confirm),
                "connect from the branch overlay must match the confirmation derivation");
        assertEquals(EXPECTED_ACCEPTED_DECIMALS, connect.getTokenDecimals(),
                "the lower-hash unconfirmed row must be ignored; accepted rows pick by index then block hash");
        assertEquals(connect.getTokenDecimals(), confirm.getTokenDecimals());
        assertEquals(connect.getPrice(), confirm.getPrice());
        assertEquals(connect.getOfferValue(), confirm.getOfferValue());
        assertEquals(connect.getOfferTokenid(), confirm.getOfferTokenid());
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
