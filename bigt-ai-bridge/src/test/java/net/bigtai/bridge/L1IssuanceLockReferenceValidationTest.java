package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
import net.bigtai.utils.Json;

/**
 * C-1 regression: issuance must carry a canonical 64-hex lockBlockHash and a
 * non-negative integral lockIndex. Without this the replay identity and the
 * reference-conflict identity both returned null, so an issuance-key holder
 * could mint unlimited unbound wrapped value.
 */
class L1IssuanceLockReferenceValidationTest {

    private static final String LOCK_HASH =
            "1111111111111111111111111111111111111111111111111111111111111111";

    private final NetworkParameters params = TestParams.get();

    private Block blockFor(Transaction tx) {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        b.addTransaction(tx);
        return b;
    }

    private Transaction issuance(PQKey issuer, Map<String, Object> data, long amount, Address beneficiary)
            throws Exception {
        Transaction tx = new Transaction(params);
        tx.setDataClassName(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        tx.addOutput(Coin.valueOf(amount, NetworkParameters.BIGT_AI_TOKENID), beneficiary);
        tx.setDataSignature(issuer.sign(tx.getHash()).serialize());
        return tx;
    }

    private Map<String, Object> validData(Address beneficiary, long amount) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("chainId", params.getChainId());
        data.put(L1CrosstangleHandler.LOCK_BLOCK_HASH_KEY, LOCK_HASH);
        data.put(L1CrosstangleHandler.LOCK_INDEX_KEY, 0);
        data.put(L1CrosstangleHandler.LOCK_AMOUNT_KEY, amount);
        data.put(L1CrosstangleHandler.LOCK_TOKEN_ID_KEY, Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID));
        data.put(L1CrosstangleHandler.LOCK_BENEFICIARY_KEY, beneficiary.toBase58());
        return data;
    }

    private SolidityState check(PQKey issuer, Transaction tx) {
        L1CrosstangleHandler handler = ChainIssuanceKey.handler(
                Utils.HEX.encode(issuer.getPubKey()), params);
        return handler.checkFull(SolidityContext.builder().block(blockFor(tx)).build());
    }

    @Test
    void validCanonicalIssuanceStillPasses() throws Exception {
        PQKey issuer = PQKey.createNew();
        Address to = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Transaction tx = issuance(issuer, validData(to, 1000), 1000, to);
        assertFalse(check(issuer, tx).isFailState(), "a canonical lock-backed issuance must be accepted");
    }

    @Test
    void genesisFixedMofNIssuanceRuleOverridesNodeConfiguration() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey stray = PQKey.createNew();
        NetworkParameters fixed = new TestParams();
        fixed.setIssuanceChainPubKeys(java.util.Map.of(fixed.getChainId(), List.of(
                Utils.HEX.encode(a.getPublicKeyBytes()),
                Utils.HEX.encode(b.getPublicKeyBytes()))));
        fixed.setIssuanceChainSignersRequired(2);

        Address to = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Transaction tx = issuance(a, validData(to, 1000), 1000, to);
        // Single authorized signature is below the 2-of-2 threshold.
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), fixed);
        SolidityState single = handler.checkFull(SolidityContext.builder()
                .block(blockFor(tx)).throwExceptions(true).build());
        assertTrue(single.isFailState(),
                "a single signature must not satisfy a genesis-fixed 2-of-2 issuance rule");

        tx.setDataSignature(L1CrosstangleHandler.encodeSignatureList(List.of(
                a.sign(tx.getHash()).serialize(), b.sign(tx.getHash()).serialize())));
        SolidityState quorum = handler.checkFull(SolidityContext.builder()
                .block(blockFor(tx)).throwExceptions(true).build());
        assertFalse(quorum.isFailState(),
                "two distinct genesis-fixed issuance keys must satisfy the chain rule");

        // A node-local configuration naming another key cannot change the rule.
        BridgeConfiguration local = new BridgeConfiguration();
        local.setIssuancePubKeyHex(Utils.HEX.encode(stray.getPublicKeyBytes()));
        Transaction wrongSigner = issuance(stray, validData(to, 1000), 1000, to);
        L1CrosstangleHandler localHandler = new L1CrosstangleHandler(local, fixed);
        SolidityState rejected = localHandler.checkFull(SolidityContext.builder()
                .block(blockFor(wrongSigner)).throwExceptions(true).build());
        assertTrue(rejected.isFailState(),
                "a local bridge.issuancePubKeyHex must not override the genesis-fixed issuance rule");
    }

    @Test
    void missingLockBlockHashIsRejected() throws Exception {
        PQKey issuer = PQKey.createNew();
        Address to = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Map<String, Object> data = validData(to, 1000);
        data.remove(L1CrosstangleHandler.LOCK_BLOCK_HASH_KEY);
        Transaction tx = issuance(issuer, data, 1000, to);
        assertNullLock(tx);
        assertTrue(check(issuer, tx).isFailState(), "a missing lockBlockHash must fail consensus");
    }

    @Test
    void shortOrNonHexLockBlockHashIsRejected() throws Exception {
        PQKey issuer = PQKey.createNew();
        Address to = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        for (String hash : List.of("aa", "z".repeat(64), "a".repeat(63), "a".repeat(65))) {
            Map<String, Object> data = validData(to, 1000);
            data.put(L1CrosstangleHandler.LOCK_BLOCK_HASH_KEY, hash);
            Transaction tx = issuance(issuer, data, 1000, to);
            assertNullLock(tx);
            assertTrue(check(issuer, tx).isFailState(), "invalid lockBlockHash '" + hash + "' must fail");
        }
    }

    @Test
    void negativeOrNonIntegralLockIndexIsRejected() throws Exception {
        PQKey issuer = PQKey.createNew();
        Address to = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        for (Object index : List.of(-1, 1.5d, "0", true)) {
            Map<String, Object> data = validData(to, 1000);
            data.put(L1CrosstangleHandler.LOCK_INDEX_KEY, index);
            Transaction tx = issuance(issuer, data, 1000, to);
            assertNullLock(tx);
            assertTrue(check(issuer, tx).isFailState(), "invalid lockIndex " + index + " must fail");
        }
    }

    @Test
    void absentZeroOrNegativeAmountIsRejected() throws Exception {
        PQKey issuer = PQKey.createNew();
        Address to = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Map<String, Object> absent = validData(to, 1000);
        absent.remove(L1CrosstangleHandler.LOCK_AMOUNT_KEY);
        assertTrue(check(issuer, issuance(issuer, absent, 1000, to)).isFailState(),
                "absent lockAmount must fail");
        for (Object amount : List.of(0, -5, 1.5d, "1000")) {
            Map<String, Object> data = validData(to, 1000);
            data.put(L1CrosstangleHandler.LOCK_AMOUNT_KEY, amount);
            assertTrue(check(issuer, issuance(issuer, data, 1000, to)).isFailState(),
                    "non-positive/non-integral lockAmount " + amount + " must fail");
        }
    }

    @Test
    void canonicalLockIdentityIsSharedByUppercaseAndConflictKeys() throws Exception {
        PQKey issuer = PQKey.createNew();
        Address to = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Map<String, Object> lower = validData(to, 1000);
        Map<String, Object> upper = validData(to, 1000);
        upper.put(L1CrosstangleHandler.LOCK_BLOCK_HASH_KEY, LOCK_HASH.toUpperCase());
        Transaction txLower = issuance(issuer, lower, 1000, to);
        Transaction txUpper = issuance(issuer, upper, 1000, to);
        String lockLower = L1CrosstangleHandler.issuanceLock(txLower);
        String lockUpper = L1CrosstangleHandler.issuanceLock(txUpper);
        assertNotNull(lockLower);
        assertEquals(lockLower, lockUpper, "canonical serialization must normalize hash case");

        L1CrosstangleHandler handler = ChainIssuanceKey.handler(
                Utils.HEX.encode(issuer.getPubKey()), params);
        assertEquals("crosstangle-lock:" + lockLower,
                handler.referenceConflictKey(blockFor(txLower)));
        assertEquals(handler.referenceConflictKey(blockFor(txLower)),
                handler.referenceConflictKey(blockFor(txUpper)),
                "two distinct blocks for the same lock share one conflict key");
        List<String> keys = new ArrayList<>(handler.referenceConflictKeys(blockFor(txUpper)));
        assertTrue(keys.contains("crosstangle-lock:" + lockLower));
    }

    private static void assertNullLock(Transaction tx) {
        org.junit.jupiter.api.Assertions.assertNull(L1CrosstangleHandler.issuanceLock(tx),
                "malformed lock references must not produce a replay identity");
    }

    @Test
    void zeroOutputIssuanceCannotConsumeALock() throws Exception {
        PQKey issuer = PQKey.createNew();
        Address to = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Map<String, Object> data = validData(to, 1000);

        Transaction poison = new Transaction(params);
        poison.setDataClassName(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS);
        poison.setData(Json.jsonmapper().writeValueAsBytes(data));
        poison.setDataSignature(issuer.sign(poison.getHash()).serialize());

        org.junit.jupiter.api.Assertions.assertNull(L1CrosstangleHandler.issuanceLock(poison),
                "a zero-output data message must not reserve an issuance lock identity");
        L1CrosstangleHandler handler = ChainIssuanceKey.handler(
                Utils.HEX.encode(issuer.getPubKey()), params);
        assertTrue(handler.referenceConflictKeys(blockFor(poison)).isEmpty(),
                "a zero-output message must not produce a lock conflict key");
        assertTrue(check(issuer, poison).isFailState(),
                "a zero-output IssueWrappedToken must be rejected as a malformed issuance");

        // Even with the lock already recorded, the poison block is ignored by
        // the pre-confirm replay guard (it is not an issuance at all).
        String lock = L1CrosstangleHandler.issuedLockKey(params.getChainId(),
                Sha256Hash.wrap(LOCK_HASH), 0);
        TestBridgeStore fake = new TestBridgeStore();
        fake.posState.put(L1CrosstangleHandler.ISSUED_LOCK_SERVICE + "\u0000"
                + L1CrosstangleHandler.ISSUED_LOCK_PREFIX + lock,
                Sha256Hash.of("other".getBytes()).getBytes());
        Block poisonBlock = blockFor(poison);
        assertTrue(handler.checkPreConfirm(SolidityContext.builder().block(poisonBlock)
                .blockHash(poisonBlock.getHash()).chainlength(1).confirmation(true)
                .store(fake.proxy()).build()),
                "a zero-output message must not race the legitimate lock");
    }
}
