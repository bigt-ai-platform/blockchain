package net.bigtangle.bridge;

import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtangle.core.Address;
import net.bigtangle.core.Block;
import net.bigtangle.core.Coin;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.Token;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionInput;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.pq.PQScriptUtils;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.script.Script;
import net.bigtangle.script.ScriptBuilder;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.server.stablecoin.StablecoinPolicySupport;
import net.bigtangle.server.service.base.handler.BlockTypeHandler;
import net.bigtangle.server.service.base.handler.SolidityContext;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.utils.Json;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;

/**
 * Layer-1 consensus validation for CROSSTANGLE blocks. On an L1 chain every
 * CROSSTANGLE block carries value (wrapped issuance, peg messages), so the
 * legacy {@code case BLOCKTYPE_CROSSTANGLE: break} no-op would leave an
 * unauthenticated zero-input mint as valid consensus.
 *
 * <p>Rules:
 * <ul>
 * <li>a transaction with inputs must conserve value PER TOKEN (no cross-token
 *     mint), correctly spend its connected UTXOs (ownership proof) and must not
 *     spend a bonded stake output,</li>
 * <li>a zero-input transaction may ONLY mint when it is an AUTHENTICATED bridge
 *     issuance: {@code dataClassName == IssueWrappedToken}, declaring this
 *     chain's id, signed by the chain's configured issuance key
 *     ({@code bridge.issuancePubKeyHex} — a dedicated key, never the L0 vault
 *     key). Data-only messages (e.g. a locally created anchor) carry no outputs
 *     and are not a mint.</li>
 * <li>a lock may only be issued ONCE: the same signed issuance wrapped in a
 *     second block is rejected at CONFIRMATION (chain-derived issued-lock
 *     table), so a replay cannot inflate the wrapped supply.</li>
 * </ul>
 */
public class L1CrosstangleHandler implements BlockTypeHandler {

    public static final String ISSUE_WRAPPED_TOKEN_DATA_CLASS = "IssueWrappedToken";

    /** Data keys carried by a wrapped issuance (the mint MUST match them exactly). */
    public static final String LOCK_AMOUNT_KEY = "lockAmount";
    public static final String LOCK_TOKEN_ID_KEY = "lockTokenId";
    public static final String LOCK_BENEFICIARY_KEY = "lockBeneficiary";

    /** Chain-derived issued-lock table (pos_state): a lock may be issued at most once. */
    private static final String ISSUED_LOCK_SERVICE = "pos";
    private static final String ISSUED_LOCK_PREFIX = "issuedlock_";

    private static final Logger logger = LoggerFactory.getLogger(L1CrosstangleHandler.class);

    private final BridgeConfiguration bridgeConfiguration;
    private final NetworkParameters networkParameters;

    public L1CrosstangleHandler(BridgeConfiguration bridgeConfiguration, NetworkParameters networkParameters) {
        this.bridgeConfiguration = bridgeConfiguration;
        this.networkParameters = networkParameters;
    }

    @Override
    public SolidityState checkFull(SolidityContext ctx) {
        try {
            validateCrosstangle(ctx.block(), ctx.store());
            return SolidityState.getSuccessState();
        } catch (Exception e) {
            logger.warn("L1 CROSSTANGLE validation failed for {}: {}", ctx.blockHash(), e.getMessage());
            return SolidityState.getFailState();
        }
    }

    @Override
    public SolidityState checkFormal(SolidityContext ctx) {
        if (ctx.block() == null || ctx.block().getTransactions() == null
                || ctx.block().getTransactions().isEmpty()) {
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }

    /**
     * Pre-confirm replay guard (R3): a byte-identical copy of a valid signed
     * issuance wrapped in a new block re-validates in checkFull (signature and
     * chain id still hold), so the SAME L0 lock must be rejected at the
     * consensus level — at CONFIRMATION, from chain-derived state, never in
     * checkFull (a node's local view can legitimately lag the confirmed chain).
     *
     * <p>Reads the issued-lock table written by prior confirmations; if the lock
     * is already recorded by a DIFFERENT block this is a replay and the block is
     * vetoed (marked invalid, outputs never confirm). Deterministic and
     * chain-position-aligned.
     */
    @Override
    public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
        if (!ctx.confirmation()) {
            return true;
        }
        for (Transaction tx : ctx.block().getTransactions()) {
            String lock = issuanceLock(tx);
            if (lock == null) {
                continue;
            }
            byte[] existing = ctx.store().getPosState(ISSUED_LOCK_SERVICE, ISSUED_LOCK_PREFIX + lock);
            if (existing != null && !java.util.Arrays.equals(existing, ctx.blockHash().getBytes())) {
                logger.warn("L1 CROSSTANGLE issuance replay rejected for lock {} already issued by {}",
                        lock, Sha256Hash.wrap(existing));
                return false;
            }
        }
        return true;
    }

    /**
     * Records the chain-derived issued-lock state at confirmation (a lock is
     * minted at most once) and rolls it back on unconfirm so a reorg that
     * unconfirms an issuance frees the lock consistently.
     */
    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
                ctx.store());
        for (Transaction tx : ctx.block().getTransactions()) {
            String lock = issuanceLock(tx);
            if (lock == null) {
                continue;
            }
            String key = ISSUED_LOCK_PREFIX + lock;
            if (ctx.confirmation()) {
                byte[] existing = ctx.store().getPosState(ISSUED_LOCK_SERVICE, key);
                if (existing == null || !java.util.Arrays.equals(existing, ctx.blockHash().getBytes())) {
                    ctx.store().savePosState(ISSUED_LOCK_SERVICE, key, ctx.blockHash().getBytes());
                }
            } else {
                byte[] existing = ctx.store().getPosState(ISSUED_LOCK_SERVICE, key);
                if (existing != null && java.util.Arrays.equals(existing, ctx.blockHash().getBytes())) {
                    ctx.store().deletePosState(ISSUED_LOCK_SERVICE, key);
                }
            }
        }
    }

    private void validateCrosstangle(Block block, BlockStoreInterface store) throws Exception {
        for (Transaction tx : block.getTransactions()) {
            // v1 bridge policy: Track B stablecoins are chain-local. Reject
            // both peg-in mints and peg-out spends here, on the L1 chain where
            // the wrapped value would be created or destroyed.
            rejectStablecoinValue(tx, store);
            if (tx.getInputs() == null || tx.getInputs().isEmpty()) {
                validateIssuance(tx);
            } else {
                validateConservation(tx, store);
            }
        }
    }

    private void rejectStablecoinValue(Transaction tx, BlockStoreInterface store) throws Exception {
        for (TransactionOutput out : tx.getOutputs()) {
            rejectStablecoinToken(out.getValue().getTokenid(), store);
        }
        for (TransactionInput in : tx.getInputs()) {
            UTXO utxo = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                    in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
            if (utxo != null && utxo.getValue() != null) {
                rejectStablecoinToken(utxo.getValue().getTokenid(), store);
            }
        }
    }

    private void rejectStablecoinToken(byte[] tokenid, BlockStoreInterface store) throws Exception {
        if (tokenid == null) {
            return;
        }
        String hex = Utils.HEX.encode(tokenid);
        if (NetworkParameters.BIGTANGLE_TOKENID_STRING.equals(hex)) {
            return;
        }
        Token token = StablecoinPolicySupport.latestToken(store, hex);
        if (token != null && StablecoinPolicySupport.isStablecoinToken(token)) {
            throw new BlockStoreException("Track B stablecoin cannot cross the bridge: " + hex);
        }
    }

    /**
     * A zero-input transaction creates value from nothing, so it is only valid
     * as an AUTHENTICATED bridge issuance: it must declare this chain's id and
     * carry a signature by the chain's dedicated issuance key over the
     * transaction hash (which covers the outputs, the declared chain id and the
     * L0 lock reference). Data-only messages (no outputs) are not a mint and
     * pass.
     *
     * <p>LOCK-BACKED BINDING: a mint must declare the EXACT L0 vault lock it
     * claims to back ({@code lockAmount}, {@code lockTokenId},
     * {@code lockBeneficiary}) and the (single) output must match that declared
     * lock in amount, token id AND recipient. This is deterministic on the block
     * data (the declaration is signature-covered), so every node enforces it:
     * an issuance can never mint more, in a different token, or to a different
     * address than the lock it names — the mint is bound 1:1 to a specific L0
     * vault lock. It is the L1 consensus side of the invariant
     * {@code wrapped supply == locked L0 collateral}.
     */
    private void validateIssuance(Transaction tx) throws Exception {
        if (tx.getOutputs() == null || tx.getOutputs().isEmpty()) {
            return;
        }
        if (!ISSUE_WRAPPED_TOKEN_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            throw new BlockStoreException(
                    "L1 CROSSTANGLE zero-input tx creates value without authenticated bridge issuance");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
        Object declaredChain = data.get("chainId");
        if (declaredChain == null || !networkParameters.getChainId().equals(declaredChain.toString())) {
            throw new BlockStoreException("L1 CROSSTANGLE issuance declares chain " + declaredChain
                    + " but this is chain " + networkParameters.getChainId());
        }
        byte[] signature = tx.getDataSignature();
        if (signature == null || signature.length == 0) {
            throw new BlockStoreException("L1 CROSSTANGLE issuance is not signed");
        }

        // R4: a DEDICATED issuance key, never the L0 vault key — the vault key
        // must only live on L0 (it signs peg-out releases). Single-key (legacy)
        // or M-of-N: with a configured public-key list, the mint must carry a
        // quorum of DISTINCT authorized signatures over the transaction hash.
        java.util.List<String> pubKeyHexList = bridgeConfiguration.getIssuancePubKeyHexList();
        if (pubKeyHexList != null && !pubKeyHexList.isEmpty()) {
            verifyIssuanceQuorum(signature, pubKeyHexList, bridgeConfiguration.getIssuanceM(), tx);
        } else {
            String issuancePubKeyHex = bridgeConfiguration.getIssuancePubKeyHex();
            if (issuancePubKeyHex == null || issuancePubKeyHex.isEmpty()) {
                throw new BlockStoreException(
                        "L1 CROSSTANGLE issuance cannot be authenticated: bridge.issuancePubKeyHex is not configured");
            }
            PQKey issuanceKey = PQKey.fromPublicOnly(Utils.HEX.decode(issuancePubKeyHex));
            if (!PQScriptUtils.verifyPQ(issuanceKey.getPublicKeyBytes(), signature, tx.getHash())) {
                throw new BlockStoreException(
                        "L1 CROSSTANGLE issuance signature does not verify under the chain's issuance key");
            }
        }

        // LOCK-BACKED BINDING: a mint must declare the exact L0 lock it backs and
        // pay that lock's beneficiary with EXACTLY the lock's amount and token.
        // Without this, an issuance-key holder could mint wrapped BIG out of thin
        // air (a fabricated or oversized lock reference) and then burn it to drain
        // a real BIG vault on L0.
        Object lockAmount = data.get(LOCK_AMOUNT_KEY);
        Object lockTokenId = data.get(LOCK_TOKEN_ID_KEY);
        Object lockBeneficiary = data.get(LOCK_BENEFICIARY_KEY);
        if (lockAmount == null || lockTokenId == null || lockBeneficiary == null) {
            throw new BlockStoreException(
                    "L1 CROSSTANGLE issuance must declare lockAmount, lockTokenId and lockBeneficiary "
                            + "(the L0 vault lock it claims to back)");
        }
        if (tx.getOutputs().size() != 1) {
            throw new BlockStoreException(
                    "L1 CROSSTANGLE issuance must have exactly one output (the lock-backed mint)");
        }
        TransactionOutput out = tx.getOutput(0);
        long declaredAmount = ((Number) lockAmount).longValue();
        if (out.getValue().getValue().compareTo(java.math.BigInteger.valueOf(declaredAmount)) != 0) {
            throw new BlockStoreException("L1 CROSSTANGLE issuance mint amount " + out.getValue().getValue()
                    + " does not match the declared lock amount " + declaredAmount);
        }
        if (!Utils.HEX.encode(out.getValue().getTokenid()).equals(lockTokenId.toString())) {
            throw new BlockStoreException("L1 CROSSTANGLE issuance mints token "
                    + Utils.HEX.encode(out.getValue().getTokenid()) + " but the lock holds " + lockTokenId);
        }
        Script beneficiaryScript = ScriptBuilder.createOutputScript(
                Address.fromBase58(networkParameters, lockBeneficiary.toString()));
        if (!java.util.Arrays.equals(beneficiaryScript.getProgram(), out.getScriptPubKey().getProgram())) {
            throw new BlockStoreException(
                    "L1 CROSSTANGLE issuance mint recipient does not match the declared lock beneficiary "
                            + lockBeneficiary);
        }
    }

    /** Encodes an M-of-N issuance signature set as a length-prefixed container. */
    public static byte[] encodeSignatureList(java.util.List<byte[]> signatures) throws Exception {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream dos = new java.io.DataOutputStream(baos);
        dos.writeInt(signatures.size());
        for (byte[] s : signatures) {
            dos.writeInt(s.length);
            dos.write(s);
        }
        dos.flush();
        return baos.toByteArray();
    }

    /** Decodes an M-of-N issuance signature container back into a signature list. */
    public static java.util.List<byte[]> decodeSignatureList(byte[] container) throws Exception {
        java.io.DataInputStream dis = new java.io.DataInputStream(new java.io.ByteArrayInputStream(container));
        int count = dis.readInt();
        java.util.List<byte[]> out = new java.util.ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int len = dis.readInt();
            byte[] s = new byte[len];
            dis.readFully(s);
            out.add(s);
        }
        return out;
    }

    /** Verifies an M-of-N issuance: at least {@code required} DISTINCT authorized keys signed. */
    private void verifyIssuanceQuorum(byte[] signature, java.util.List<String> pubKeyHexList, int required,
            Transaction tx) throws Exception {
        java.util.List<byte[]> sigs;
        try {
            sigs = decodeSignatureList(signature);
        } catch (Exception e) {
            throw new BlockStoreException("L1 CROSSTANGLE issuance signature list is malformed");
        }
        java.util.Set<String> matched = new java.util.HashSet<>();
        for (String keyHex : pubKeyHexList) {
            PQKey key = PQKey.fromPublicOnly(Utils.HEX.decode(keyHex));
            for (byte[] s : sigs) {
                if (PQScriptUtils.verifyPQ(key.getPublicKeyBytes(), s, tx.getHash())) {
                    matched.add(Utils.HEX.encode(key.getPublicKeyBytes()));
                    break;
                }
            }
        }
        if (matched.size() < required) {
            throw new BlockStoreException("L1 CROSSTANGLE issuance signature quorum not met: "
                    + matched.size() + " of " + required + " distinct authorized keys");
        }
    }

    /**
     * The consensus dedup key of an issuance transaction ({@code chainId:
     * lockBlockHash:lockIndex}), or null when the tx is not a lock-backed
     * issuance. The signature covers this data (it is inside tx.getHash()), so
     * a forger cannot alter the declared lock reference.
     */
    public static String issuanceLock(Transaction tx) {
        if (tx.getInputs() != null && !tx.getInputs().isEmpty()) {
            return null;
        }
        if (!ISSUE_WRAPPED_TOKEN_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return null;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
            Object chainId = data.get("chainId");
            Object lockBlockHash = data.get("lockBlockHash");
            Object lockIndex = data.get("lockIndex");
            if (chainId == null || lockBlockHash == null || lockIndex == null) {
                return null;
            }
            return chainId + ":" + lockBlockHash + ":" + lockIndex;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * A transaction with inputs must conserve value PER TOKEN and prove
     * ownership of every input (no cross-token mint, no spending of another
     * owner's funds, no moving of bonded stake).
     */
    private void validateConservation(Transaction tx, BlockStoreInterface store) throws Exception {
        Map<String, Coin> valueIn = new HashMap<>();
        Map<String, Coin> valueOut = new HashMap<>();
        for (int j = 0; j < tx.getInputs().size(); j++) {
            TransactionInput in = tx.getInputs().get(j);
            UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                    in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
            if (prevOut == null) {
                throw new BlockStoreException("L1 CROSSTANGLE input UTXO not found: " + in.getOutpoint());
            }
            if (prevOut.getScript() == null || in.getScriptSig() == null) {
                throw new BlockStoreException("L1 CROSSTANGLE input has no script or scriptSig");
            }
            // Ownership proof: only the UTXO's owner can produce a valid scriptSig.
            in.getScriptSig().correctlySpends(tx, j, prevOut.getScript(), Script.ALL_VERIFY_FLAGS);
            // Bonded stake outputs are locked until a withdrawal mechanism exists.
            if (in.getOutpoint().getIndex() == 0) {
                StakeRecord bonded = store.getStakeDepositByOutput(
                        in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash());
                if (bonded != null) {
                    throw new BlockStoreException(
                            "L1 CROSSTANGLE cannot spend a bonded stake output: " + in.getOutpoint());
                }
            }
            Coin coin = prevOut.getValue();
            valueIn.merge(Utils.HEX.encode(coin.getTokenid()), coin, Coin::add);
        }
        for (TransactionOutput out : tx.getOutputs()) {
            Coin coin = out.getValue();
            if (coin.signum() < 0) {
                throw new BlockStoreException("L1 CROSSTANGLE output value is negative");
            }
            valueOut.merge(Utils.HEX.encode(coin.getTokenid()), coin, Coin::add);
        }
        // PER-TOKEN conservation: summing raw amounts across tokens would let a
        // tx spend its own 100 BIG and mint 100 units of ANY other token.
        for (Map.Entry<String, Coin> entry : valueOut.entrySet()) {
            Coin inCoin = valueIn.get(entry.getKey());
            if (inCoin == null || inCoin.compareTo(entry.getValue()) != 0) {
                throw new BlockStoreException("L1 CROSSTANGLE tx does not conserve value for token "
                        + entry.getKey() + ": in=" + (inCoin == null ? 0 : inCoin.getValue())
                        + " out=" + entry.getValue().getValue());
            }
        }
        for (Map.Entry<String, Coin> entry : valueIn.entrySet()) {
            Coin outCoin = valueOut.get(entry.getKey());
            if (outCoin == null || outCoin.compareTo(entry.getValue()) != 0) {
                throw new BlockStoreException("L1 CROSSTANGLE tx does not conserve value for token "
                        + entry.getKey());
            }
        }
    }
}
