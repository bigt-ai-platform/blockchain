package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * C-2 regression: the node-local issued marker is chain-confirmed state (written
 * at confirm, removed at unconfirm). An unconfirmed or rolled-back issuance
 * leaves no marker so the next L0 poll retries; after confirmation the marker
 * is present and a second block minting the same lock is vetoed.
 */
class BridgeIssuanceRollbackTest {

    private static final String LOCK_HASH =
            "2222222222222222222222222222222222222222222222222222222222222222";

    private final NetworkParameters params = TestParams.get();

    private Transaction issuance(PQKey issuer, Address to) throws Exception {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("chainId", params.getChainId());
        data.put(L1CrosstangleHandler.LOCK_BLOCK_HASH_KEY, LOCK_HASH);
        data.put(L1CrosstangleHandler.LOCK_INDEX_KEY, 0);
        data.put(L1CrosstangleHandler.LOCK_AMOUNT_KEY, 5000L);
        data.put(L1CrosstangleHandler.LOCK_TOKEN_ID_KEY, Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID));
        data.put(L1CrosstangleHandler.LOCK_BENEFICIARY_KEY, to.toBase58());
        Transaction tx = new Transaction(params);
        tx.setDataClassName(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        tx.addOutput(Coin.valueOf(5000, NetworkParameters.BIGT_AI_TOKENID), to);
        tx.setDataSignature(issuer.sign(tx.getHash()).serialize());
        return tx;
    }

    private Block blockFor(Transaction tx) {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        b.addTransaction(tx);
        return b;
    }

    private SolidityContext ctx(Block b, boolean confirmation, BlockStoreInterface store) {
        return SolidityContext.builder().block(b).blockHash(b.getHash()).chainlength(1)
                .confirmation(confirmation).store(store).build();
    }

    @Test
    void noIssuedMarkerBeforeConfirmationAndRollbackOnUnconfirm() throws Exception {
        PQKey issuer = PQKey.createNew();
        Address to = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Transaction tx = issuance(issuer, to);
        Block block = blockFor(tx);
        Sha256Hash lockHash = Sha256Hash.wrap(LOCK_HASH);

        TestBridgeStore fake = new TestBridgeStore();
        BlockStoreInterface store = fake.proxy();
        fake.blocks.put(block.getHash(), block);

        BridgeService bridge = bridge(params);
        L1CrosstangleHandler handler = ChainIssuanceKey.handler(
                Utils.HEX.encode(issuer.getPubKey()), params);

        // Unconfirmed: no marker exists, so the poll would retry.
        assertNull(store.getPosState(L1CrosstangleHandler.ISSUED_LOCK_SERVICE,
                L1CrosstangleHandler.ISSUED_LOCK_PREFIX + L1CrosstangleHandler.issuanceLock(tx)));
        assertFalse(bridge.vaultOutpointRecorded(store, lockHash, 0));
        assertTrue(fake.vaults.isEmpty(), "process/confirm must not leave a pre-confirm marker");

        // Confirmation writes the chain-derived lock and the vault marker.
        handler.confirm(ctx(block, true, store));
        assertNotNull(store.getPosState(L1CrosstangleHandler.ISSUED_LOCK_SERVICE,
                L1CrosstangleHandler.ISSUED_LOCK_PREFIX + L1CrosstangleHandler.issuanceLock(tx)));
        assertEquals(1, fake.vaults.size());
        assertEquals(block.getHash(), fake.vaults.get(0).getPegInBlockHash());
        assertTrue(bridge.vaultOutpointRecorded(store, lockHash, 0));

        // A second distinct block for the same lock is vetoed while confirmed.
        Address replayTo = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Transaction replayTx = issuance(issuer, replayTo);
        Block replay = blockFor(replayTx);
        SolidityContext replayCtx = ctx(replay, true, store);
        assertFalse(handler.checkPreConfirm(replayCtx),
                "a replayed lock must be vetoed while the first issuance is confirmed");

        // Unconfirm removes both the pos_state row and the vault marker.
        handler.confirm(ctx(block, false, store));
        assertNull(store.getPosState(L1CrosstangleHandler.ISSUED_LOCK_SERVICE,
                L1CrosstangleHandler.ISSUED_LOCK_PREFIX + L1CrosstangleHandler.issuanceLock(tx)));
        assertTrue(fake.vaults.isEmpty(), "unconfirm must remove the issued marker");
        assertFalse(bridge.vaultOutpointRecorded(store, lockHash, 0),
                "after rollback the next poll must retry the mint");
    }

    private static BridgeService bridge(NetworkParameters params) throws Exception {
        BridgeService bridge = new BridgeService();
        Field field = BridgeService.class.getDeclaredField("networkParameters");
        field.setAccessible(true);
        field.set(bridge, params);
        return bridge;
    }
}
