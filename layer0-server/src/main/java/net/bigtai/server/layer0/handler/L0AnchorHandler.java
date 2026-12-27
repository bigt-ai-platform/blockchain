package net.bigtai.server.layer0.handler;

import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.bridge.AnchorService;
import net.bigtai.bridge.BridgeService;
import net.bigtai.bridge.LayerAnchor;
import net.bigtai.bridge.VaultReleaseInfo;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.store.BlockStoreInterface;

public class L0AnchorHandler implements BlockTypeHandler {

    private static final Logger logger = LoggerFactory.getLogger(L0AnchorHandler.class);

    private final AnchorService anchorService;
    private final BridgeService bridgeService;

    public L0AnchorHandler(AnchorService anchorService, BridgeService bridgeService) {
        this.anchorService = anchorService;
        this.bridgeService = bridgeService;
    }

    @Override
    public SolidityState checkFull(SolidityContext ctx) {
        try {
            NetworkParameters params = ctx.base() != null ? ctx.base().getNetworkParameters() : null;
            long slotsPerEpoch = params != null ? params.getSlotsPerEpoch() : 0L;
            validateCrosstangle(ctx.block(), ctx.store(), slotsPerEpoch, params, ctx.branchAnchor());
            return SolidityState.getSuccessState();
        } catch (BlockInvalidException e) {
            // An explicit deterministic validation failure is a verdict on the
            // block (malformed payload, bad ownership proof, value creation,
            // invalid anchor). Never reached for store I/O.
            logger.warn("CROSSTANGLE validation rejected for {}: {}", ctx.blockHash(), e.getMessage());
            return SolidityState.getFailState();
        } catch (VerificationException e) {
            if (e instanceof VerificationException.MissingDependencyException) {
                logger.warn("CROSSTANGLE validation deferred for {}: {}", ctx.blockHash(), e.getMessage());
                return SolidityState.fromMissingCalculation(ctx.block() != null
                        ? ctx.block().getPrevBlockHash() : null);
            }
            logger.warn("CROSSTANGLE validation failed for {}: {}", ctx.blockHash(), e.getMessage());
            return SolidityState.getFailState();
        } catch (net.bigtai.server.data.TransientCheckException
                | BlockStoreException e) {
            // VAL-6 (review 2026-12-05): missing chain data is a deferral, not a
            // verdict. Mapping it to FailState silently dropped the CROSSTANGLE
            // on this node while peers accepted the beacons that reference it.
            // Plain BlockStoreException here is a store read failure (for
            // example getTransactionOutput); deterministic validation failures
            // throw BlockInvalidException.
            logger.warn("CROSSTANGLE validation deferred for {}: {}", ctx.blockHash(), e.getMessage());
            return SolidityState.fromMissingCalculation(ctx.block() != null
                    ? ctx.block().getPrevBlockHash() : null);
        } catch (Exception e) {
            logger.warn("CROSSTANGLE validation failed for {}: {}", ctx.blockHash(), e.getMessage());
            return SolidityState.getFailState();
        }
    }

    @Override
    public SolidityState checkFormal(SolidityContext ctx) {
        // Structural check: every CROSSTANGLE tx must have at least one
        // transaction and no zero-input value creation (checked in checkFull).
        if (ctx.block() == null || ctx.block().getTransactions() == null
                || ctx.block().getTransactions().isEmpty()) {
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }

    /**
     * Real consensus validation for CROSSTANGLE blocks — the cross-chain message
     * type carries value, so it is NOT exempt:
     * <ul>
     * <li>every input's scriptSig must correctly spend its connected UTXO
     *     (ownership proof — no locking/releasing someone else's funds),</li>
     * <li>no input may spend a bonded stake output (validators cannot move
     *     locked bond via a cross-chain message),</li>
     * <li>value must be conserved PER TOKEN (inputs == outputs for every token
     *     id; no zero-input mint of arbitrary value),</li>
     * <li>an embedded {@link LayerAnchor} (if any) must pass
     *     {@link AnchorService#validateAnchor} (signature, SPV proof, burn).</li>
     * </ul>
     */
    private void validateCrosstangle(Block block, BlockStoreInterface store, long slotsPerEpoch,
            NetworkParameters params, Sha256Hash branchAnchor) throws Exception {
        // C1/H2: a bridge message is the sole transaction in a CROSSTANGLE
        // block, so a lock/release/anchor can never be merged with another
        // message and every lock's block identity is unique.
        if (block.getTransactions() == null || block.getTransactions().size() != 1) {
            throw new BlockInvalidException(
                    "L0 CROSSTANGLE block must contain exactly one bridge message (got "
                            + (block.getTransactions() == null ? 0
                                    : block.getTransactions().size()) + ")");
        }
        for (Transaction tx : block.getTransactions()) {
            // H2: a bridge lock is exactly one input paying one vault output.
            // BridgeService records a VaultRecord only for that shape, so a
            // lock with change outputs would mint on L1 without any L0 row to
            // release its burn from.
            validatePegInLockShape(tx, params);
            // H2: cap lock/message transactions to the proof budget. A release
            // is not proven on L1 and may be larger (M-of-N vault scriptSig);
            // an anchor carries its own proof and is capped by MAX_TX_BYTES.
            String dataClass = tx.getDataClassName();
            boolean anchorMessage = "LayerAnchor".equals(dataClass);
            boolean releaseMessage = "VaultReleaseInfo".equals(dataClass);
            if (!anchorMessage && !releaseMessage
                    && tx.bitcoinSerialize().length
                            > net.bigtai.bridge.lightclient.BridgeProofService.MAX_SOURCE_MESSAGE_BYTES) {
                throw new BlockInvalidException(
                        "L0 CROSSTANGLE message exceeds the bridge proof budget: "
                                + tx.bitcoinSerialize().length);
            }
            Map<String, Coin> valueIn = new HashMap<>();
            Map<String, Coin> valueOut = new HashMap<>();
            for (int j = 0; j < tx.getInputs().size(); j++) {
                TransactionInput in = tx.getInputs().get(j);
                UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                        in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
                if (prevOut == null) {
                    // VAL-6: the input may simply not be synced yet. Defer.
                    throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                            "CROSSTANGLE input UTXO not found: " + in.getOutpoint());
                }
                if (prevOut.getScript() == null || in.getScriptSig() == null) {
                    throw new BlockInvalidException("CROSSTANGLE input has no script or scriptSig");
                }
                // 2026-12-23 bridge redesign: a spend of a genesis-fixed vault
                // script is a peg-out release. It is valid ONLY when the
                // transaction carries VaultReleaseInfo naming a confirmed
                // LayerAnchor whose signature-covered burn matches this exact
                // vault output, recipient, amount and token.
                if (params != null && isGenesisVaultScript(prevOut, params)) {
                    validateVaultRelease(block, tx, in, prevOut, store, params, branchAnchor);
                }
                // Ownership proof: only the UTXO's owner can produce a valid scriptSig.
                try {
                    // M4 (2026-12-23 connect review): use the chain's declared
                    // verification flags, not the node-wide all-flags set, so
                    // L0 consensus matches the chain parameters.
                    in.getScriptSig().correctlySpends(tx, j, prevOut.getScript(),
                            params != null ? params.getTransactionVerificationFlags() : Script.ALL_VERIFY_FLAGS);
                } catch (Exception e) {
                    throw new BlockInvalidException(
                            "CROSSTANGLE input ownership proof failed: " + in.getOutpoint(), e);
                }
                // Bonded stake outputs are locked until a withdrawal mechanism
                // exists; a cross-chain message must not be able to move them.
                // F8 (2026-12-04 review): the lock is a function of the block's
                // POSITION (the bond's release marker), not this node's live
                // stake row — a lagging node must reach the same verdict.
                if (in.getOutpoint().getIndex() == 0) {
                    long spendEpoch = net.bigtai.server.service.StakeService.evaluationEpoch(block,
                            store, slotsPerEpoch);
                    if (net.bigtai.server.service.StakeService.isGuardedBondOutputAtPosition(
                            in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash(),
                            in.getOutpoint().getIndex(), store, slotsPerEpoch, spendEpoch, block)) {
                        throw new BlockInvalidException(
                                "CROSSTANGLE cannot spend a bonded stake output: " + in.getOutpoint());
                    }
                }
                Coin coin = prevOut.getValue();
                rejectStablecoinValue(coin.getTokenid(), store, branchAnchor);
                valueIn.merge(Utils.HEX.encode(coin.getTokenid()), coin, Coin::add);
            }
            for (TransactionOutput out : tx.getOutputs()) {
                Coin coin = out.getValue();
                if (coin.signum() < 0) {
                    throw new BlockInvalidException("CROSSTANGLE output value is negative");
                }
                rejectStablecoinValue(coin.getTokenid(), store, branchAnchor);
                valueOut.merge(Utils.HEX.encode(coin.getTokenid()), coin, Coin::add);
            }
            // No zero-input value creation (the unauthenticated arbitrary-mint vector).
            if (tx.getInputs().isEmpty() && valueOut.values().stream().anyMatch(c -> c.signum() > 0)) {
                throw new BlockInvalidException("CROSSTANGLE tx creates value from nothing");
            }
            // PER-TOKEN value conservation: a cross-chain message moves value, it
            // does not mint it. Summing raw amounts across tokens would let a tx
            // spend its own 100 BIG and mint 100 units of ANY other token.
            for (Map.Entry<String, Coin> entry : valueOut.entrySet()) {
                Coin inCoin = valueIn.get(entry.getKey());
                if (inCoin == null || inCoin.compareTo(entry.getValue()) != 0) {
                    throw new BlockInvalidException("CROSSTANGLE tx does not conserve value for token "
                            + entry.getKey() + ": in=" + (inCoin == null ? 0 : inCoin.getValue())
                            + " out=" + entry.getValue().getValue());
                }
            }
            for (Map.Entry<String, Coin> entry : valueIn.entrySet()) {
                Coin outCoin = valueOut.get(entry.getKey());
                if (outCoin == null || outCoin.compareTo(entry.getValue()) != 0) {
                    throw new BlockInvalidException("CROSSTANGLE tx does not conserve value for token "
                            + entry.getKey() + ": in=" + entry.getValue().getValue()
                            + " out=" + (outCoin == null ? 0 : outCoin.getValue()));
                }
            }
        }
        int anchors = 0;
        for (Transaction tx : block.getTransactions()) {
            if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
                anchors++;
                if (anchors > 1) {
                    // V4: reject before parsing/verifying any of them, so a
                    // two-anchor block costs zero signature checks.
                    throw new BlockInvalidException("CROSSTANGLE block carries more than one LayerAnchor");
                }
            }
        }
        for (Transaction tx : block.getTransactions()) {
            if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
                LayerAnchor anchor;
                try {
                    anchor = LayerAnchor.parseCanonical(tx.getData());
                } catch (Exception e) {
                    throw new BlockInvalidException("CROSSTANGLE anchor payload is malformed", e);
                }
                // C5: validate against the branch-derived light-client state,
                // never this node's mutable current state. A failed/missing
                // read is a deferral; only an intrinsic rule failure is Invalid.
                Sha256Hash anchorBranch = branchAnchor != null ? branchAnchor
                        : releaseBranchAnchor(block, store);
                try {
                    anchorService.validateNewAnchor(anchor, anchorBranch, store);
                } catch (BlockInvalidException e) {
                    throw e;
                } catch (net.bigtai.exception.VerificationException.MissingDependencyException
                        | net.bigtai.server.data.TransientCheckException
                        | BlockStoreException e) {
                    if (e instanceof BlockInvalidException) {
                        throw (BlockInvalidException) e;
                    }
                    throw e;
                } catch (Exception e) {
                    throw new BlockInvalidException("CROSSTANGLE anchor validation failed: "
                            + e.getMessage(), e);
                }
                // 2026-12-23 review item 10: the copy/conflict verdict is NOT
                // decided here from this node's local anchor table. It is a
                // reference-order conflict resolved in ReferenceVerdicts
                // against the confirming beacon's reward ancestry, so every
                // node reaches the same verdict with different local rows.
            }
        }
    }

    /**
     * The v1 L0/L1 bridge carries BIG only. L0 can now host stablecoin token
     * creation, so reject a stablecoin on either side of a CROSSTANGLE message
     * here as well as in the L1 handler. Classification uses the confirmed
     * first issuance on the branch so a later reissue cannot strip the label.
     */
    private void rejectStablecoinValue(byte[] tokenid, BlockStoreInterface store, Sha256Hash branchAnchor)
            throws BlockStoreException {
        if (tokenid == null || store == null) {
            return;
        }
        String hex = Utils.HEX.encode(tokenid);
        if (NetworkParameters.BIGT_AI_TOKENID_STRING.equals(hex)) {
            return;
        }
        if (StablecoinPolicySupport.isStablecoinTokenIdOnAncestry(store, hex, branchAnchor)) {
            throw new BlockInvalidException("Track B stablecoin cannot cross the bridge: " + hex);
        }
    }

    private static void validatePegInLockShape(Transaction tx, NetworkParameters params)
            throws BlockInvalidException {
        if (tx == null) {
            return;
        }
        boolean paysVault = false;
        if (tx.getOutputs() != null) {
            for (TransactionOutput output : tx.getOutputs()) {
                if (output != null && output.getScriptPubKey() != null && params != null
                        && params.getBridgeVaultScripts() != null) {
                    String scriptHex = Utils.HEX.encode(output.getScriptPubKey().getProgram())
                            .trim().toLowerCase(java.util.Locale.ROOT);
                    for (String vault : params.getBridgeVaultScripts().values()) {
                        if (vault != null
                                && scriptHex.equals(vault.trim().toLowerCase(java.util.Locale.ROOT))) {
                            paysVault = true;
                            break;
                        }
                    }
                }
                if (paysVault) {
                    break;
                }
            }
        }
        if (!"PegInInfo".equals(tx.getDataClassName())) {
            if (paysVault) {
                throw new BlockInvalidException(
                        "a genesis-fixed bridge vault output may only come from a complete PegInInfo lock");
            }
            return;
        }
        if (tx.getInputs() == null || tx.getInputs().size() != 1
                || tx.getOutputs() == null || tx.getOutputs().size() != 1) {
            throw new BlockInvalidException(
                    "PegInInfo lock must have exactly one input and one vault output");
        }
        String chainId = null;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> info = tx.getData() == null ? null
                    : net.bigtai.utils.Json.jsonmapper().readValue(tx.getData(), Map.class);
            Object declared = info == null ? null : info.get("chainId");
            chainId = declared == null ? null : declared.toString();
        } catch (Exception e) {
            throw new BlockInvalidException("PegInInfo payload is malformed", e);
        }
        if (chainId == null || chainId.isEmpty()) {
            throw new BlockInvalidException("PegInInfo lock must declare its destination chain id");
        }
        String vaultScript = params == null || params.getBridgeVaultScripts() == null ? null
                : params.getBridgeVaultScripts().get(chainId);
        if (vaultScript == null || vaultScript.trim().isEmpty()) {
            throw new BlockInvalidException(
                    "PegInInfo lock names a chain with no genesis-fixed vault: " + chainId);
        }
        TransactionOutput out = tx.getOutput(0);
        if (out == null || out.getScriptPubKey() == null
                || !Utils.HEX.encode(out.getScriptPubKey().getProgram())
                        .equalsIgnoreCase(vaultScript.trim())) {
            throw new BlockInvalidException(
                    "PegInInfo lock output must pay the chain's genesis-fixed vault script");
        }
        // Item 5 (2026-12-26 review): only a COMPLETE lock can ever be minted
        // on L1 and released again. A missing or malformed L1 beneficiary and
        // an amount outside the release path's signed long both leave the
        // locked value permanently stranded.
        byte[] beneficiary = tx.getToAddressInSubtangle();
        if (beneficiary == null || beneficiary.length != 20) {
            throw new BlockInvalidException(
                    "PegInInfo lock must declare a valid 20-byte L1 beneficiary");
        }
        if (out.getValue() == null || out.getValue().getValue() == null
                || out.getValue().getValue().signum() <= 0
                || out.getValue().getValue().compareTo(
                        java.math.BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            throw new BlockInvalidException(
                    "PegInInfo lock amount must be positive and fit in a 64-bit long");
        }
    }

    private static boolean isGenesisVaultScript(UTXO prevOut, NetworkParameters params) {
        if (prevOut == null || prevOut.getScript() == null || params == null
                || params.getBridgeVaultScripts() == null) {
            return false;
        }
        String scriptHex = Utils.HEX.encode(prevOut.getScript().getProgram()).toLowerCase(java.util.Locale.ROOT);
        for (String vault : params.getBridgeVaultScripts().values()) {
            if (vault != null && scriptHex.equals(vault.trim().toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Validate a vault release transaction against the confirmed burn anchor.
     * The burn must cover the exact vault output input, recipient, amount and
     * token, and the named anchor block must already be confirmed on the chain.
     */
    private void validateVaultRelease(Block releaseBlock, Transaction tx, TransactionInput in, UTXO vaultOut,
            BlockStoreInterface store, NetworkParameters params, Sha256Hash branchAnchor) throws Exception {
        if (tx.getData() == null || !VaultReleaseInfo.DATA_CLASS.equals(tx.getDataClassName())) {
            throw new BlockInvalidException(
                    "vault-spending CROSSTANGLE transaction must carry VaultReleaseInfo burn binding");
        }
        VaultReleaseInfo info;
        try {
            info = VaultReleaseInfo.fromBytes(tx.getData());
        } catch (Exception e) {
            throw new BlockInvalidException("VaultReleaseInfo payload is malformed", e);
        }
        if (info == null || info.getAnchorBlockHash() == null || info.getChainId() == null
                || info.getVaultRef() == null || info.getRecipient() == null
                || info.getTokenIdHex() == null || info.getAmount() <= 0) {
            throw new BlockInvalidException("VaultReleaseInfo is incomplete");
        }
        if (in.getOutpoint() == null
                || !info.matches(in.getOutpoint().getBlockHash(), in.getOutpoint().getIndex())) {
            throw new BlockInvalidException(
                    "VaultReleaseInfo vaultRef does not match the spent vault output");
        }
        String expectedChain = null;
        String vaultScriptHex = Utils.HEX.encode(vaultOut.getScript().getProgram())
                .toLowerCase(java.util.Locale.ROOT);
        for (Map.Entry<String, String> e : params.getBridgeVaultScripts().entrySet()) {
            if (e.getValue() != null
                    && vaultScriptHex.equals(e.getValue().trim().toLowerCase(java.util.Locale.ROOT))) {
                expectedChain = e.getKey();
                break;
            }
        }
        if (expectedChain == null || !expectedChain.equals(info.getChainId())) {
            throw new BlockInvalidException(
                    "VaultReleaseInfo chain does not match the vault script's chain");
        }
        Sha256Hash anchorBlockHash;
        try {
            anchorBlockHash = Sha256Hash.wrap(info.getAnchorBlockHash());
        } catch (Exception e) {
            throw new BlockInvalidException("VaultReleaseInfo anchor block hash is malformed", e);
        }
        Block anchorBlock = store.get(anchorBlockHash);
        if (anchorBlock == null) {
            // F3: a missing body (not yet synced or pruned) is node-local
            // missing state, not a deterministic verdict on the release. Peers
            // holding the anchor accept the same block, so defer.
            throw new VerificationException.MissingDependencyException(
                    "VaultReleaseInfo anchor block is not available: " + anchorBlockHash);
        }
        if (anchorBlock.getBlockType() != BlockType.BLOCKTYPE_CROSSTANGLE) {
            throw new BlockInvalidException("VaultReleaseInfo names a stored block that is not a LayerAnchor block");
        }
        LayerAnchor anchor = null;
        if (anchorBlock.getTransactions() != null) {
            for (Transaction anchorTx : anchorBlock.getTransactions()) {
                if ("LayerAnchor".equals(anchorTx.getDataClassName()) && anchorTx.getData() != null) {
                    anchor = LayerAnchor.parseCanonical(anchorTx.getData());
                    break;
                }
            }
        }
        if (anchor == null) {
            throw new BlockInvalidException("VaultReleaseInfo anchor block carries no LayerAnchor");
        }
        Sha256Hash validationBranch = branchAnchor != null ? branchAnchor
                : releaseBranchAnchor(releaseBlock, store);
        if (validationBranch == null) {
            throw new VerificationException.MissingDependencyException(
                    "VaultReleaseInfo anchor branch is unavailable");
        }
        try {
            anchorService.validateAnchor(anchor, validationBranch, store);
        } catch (BlockInvalidException e) {
            throw e;
        } catch (net.bigtai.exception.VerificationException.MissingDependencyException
                | net.bigtai.server.data.TransientCheckException
                | BlockStoreException e) {
            throw e;
        } catch (Exception e) {
            throw new BlockInvalidException("VaultReleaseInfo anchor is invalid: " + e.getMessage(), e);
        }
        requireAnchorConfirmedOnReleaseBranch(releaseBlock, anchorBlockHash, branchAnchor, store);
        LayerAnchor.AnchorBurn burn = null;
        if (info.getChainId().equals(anchor.getChainId())) {
            for (LayerAnchor.AnchorBurn candidate : anchor.getBurns()) {
                if (candidate == null) {
                    continue;
                }
                if (java.util.Objects.equals(info.getVaultRef(), candidate.getVaultRef())
                        && java.util.Objects.equals(info.getRecipient(), candidate.getRecipient())
                        && info.getAmount() == candidate.getAmount()
                        && candidate.getTokenIdHex() != null
                        && info.getTokenIdHex() != null
                        && info.getTokenIdHex().equalsIgnoreCase(candidate.getTokenIdHex())) {
                    burn = candidate;
                    break;
                }
            }
        }
        if (burn == null) {
            throw new BlockInvalidException(
                    "VaultReleaseInfo does not match any burn committed by the anchor for this chain");
        }
        // The release must pay exactly the burned amount/token to the burned
        // recipient and spend exactly that vault output (all-or-nothing).
        if (vaultOut.getValue() == null
                || vaultOut.getValue().getValue().compareTo(java.math.BigInteger.valueOf(burn.getAmount())) != 0
                || !Utils.HEX.encode(vaultOut.getValue().getTokenid()).equalsIgnoreCase(burn.getTokenIdHex())) {
            throw new BlockInvalidException("VaultReleaseInfo burn amount/token does not match the spent vault");
        }
        if (tx.getOutputs() == null || tx.getOutputs().size() != 1) {
            throw new BlockInvalidException("vault release must have exactly one output");
        }
        TransactionOutput out = tx.getOutput(0);
        if (out.getValue().getValue().compareTo(java.math.BigInteger.valueOf(burn.getAmount())) != 0
                || !Utils.HEX.encode(out.getValue().getTokenid()).equalsIgnoreCase(burn.getTokenIdHex())) {
            throw new BlockInvalidException("vault release output does not pay the burned amount/token");
        }
        byte[] expectedScript = net.bigtai.script.ScriptBuilder.createOutputScript(
                net.bigtai.core.Address.fromBase58(params, burn.getRecipient())).getProgram();
        if (!java.util.Arrays.equals(expectedScript, out.getScriptPubKey().getProgram())) {
            throw new BlockInvalidException("vault release output does not pay the burned recipient");
        }
    }

    /**
     * F3: a vault release is valid only when the named burn anchor is a
     * confirmed fact on the RELEASE BLOCK's own branch. The branch outcome
     * summary at the branch anchor is the single authority: it is one bounded
     * pos_state read (materialized by every confirmed beacon, and carried by
     * checkpoint snapshots for pruned stores) instead of an unbounded walk of
     * every old beacon body. Never consult this node's mutable
     * {@code blocks.confirmed} flag or local confirming-beacon index, which
     * differ between a lagging node and its peers.
     *
     * <p>An accepted reference succeeds; a reference the branch itself recorded
     * as vetoed (a losing conflict, for example a replayed anchor) is
     * deterministically invalid; anything not decided on this branch yet is a
     * retryable deferral. A store read failure is a deferral, never a permanent
     * invalid verdict.</p>
     */
    private static void requireAnchorConfirmedOnReleaseBranch(Block releaseBlock, Sha256Hash anchorBlockHash,
            Sha256Hash branchAnchor, BlockStoreInterface store) throws Exception {
        Sha256Hash anchor = branchAnchor != null ? branchAnchor : releaseBranchAnchor(releaseBlock, store);
        if (anchor == null) {
            throw new VerificationException.MissingDependencyException(
                    "VaultReleaseInfo release branch anchor is not derivable");
        }
        net.bigtai.server.service.base.ReferenceVerdicts.BranchRecorded recorded;
        try {
            recorded = net.bigtai.server.service.base.ReferenceVerdicts
                    .recordedOnBranch(store, anchor);
        } catch (VerificationException.MissingDependencyException e) {
            throw e;
        } catch (BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "VaultReleaseInfo anchor confirmation is not readable", e);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "VaultReleaseInfo anchor confirmation is not derivable", e);
        }
        if (recorded.isAccepted(anchorBlockHash)) {
            return;
        }
        if (recorded.isVetoed(anchorBlockHash)) {
            throw new BlockInvalidException(
                    "VaultReleaseInfo burn anchor was rejected on the release branch");
        }
        throw new VerificationException.MissingDependencyException(
                "VaultReleaseInfo burn anchor is not yet proven confirmed on the release branch");
    }

    /**
     * The release block's stored chain parent on the branch it is being saved
     * to. A beacon/initial parent is itself a reward-chain anchor; any other
     * parent falls back to its own reward parent without consulting the local
     * confirmed flag.
     */
    private static Sha256Hash releaseBranchAnchor(Block releaseBlock, BlockStoreInterface store) throws Exception {
        if (releaseBlock == null || store == null) {
            return null;
        }
        Sha256Hash parentHash = releaseBlock.getPrevBlockHash();
        if (parentHash == null) {
            return null;
        }
        Block parent;
        try {
            parent = store.get(parentHash);
        } catch (BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "VaultReleaseInfo release parent is not readable", e);
        }
        if (parent == null) {
            return null;
        }
        if (parent.getBlockType() == BlockType.BLOCKTYPE_BEACON
                || parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
            return parentHash;
        }
        Block rewardParent = net.bigtai.server.service.SlotService.storedRewardParent(parent, store);
        return rewardParent != null ? rewardParent.getHash() : null;
    }

    /**
     * (chainId, L1 height) is the anchor conflict point. Used by the shared
     * reference evaluator: first accepted anchor for a pair wins, later copies
     * in the same beacon or on the confirming beacon's reward ancestry are
     * vetoed. Parsing is best-effort; checkFull/validateAnchor decides a
     * malformed payload.
     */
    @Override
    public String referenceConflictKey(Block block) {
        java.util.List<String> keys = referenceConflictKeys(block);
        return keys.isEmpty() ? null : keys.get(0);
    }

    /**
     * C3: an empty anchor must not veto an anchor carrying burns at the same
     * height. Empty anchors stay unique by (chainId, height); an anchor with
     * burns is keyed by each burn identity so one accepted burn cannot be
     * embedded twice while an unrelated empty anchor does not conflict.
     */
    @Override
    public java.util.List<String> referenceConflictKeys(Block block) {
        java.util.List<String> keys = new java.util.ArrayList<>();
        if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_CROSSTANGLE
                || block.getTransactions() == null) {
            return keys;
        }
        for (Transaction tx : block.getTransactions()) {
            if (!"LayerAnchor".equals(tx.getDataClassName()) || tx.getData() == null) {
                continue;
            }
            try {
                LayerAnchor anchor = LayerAnchor.parseCanonical(tx.getData());
                if (anchor.getChainId() == null || anchor.getChainId().isEmpty()
                        || anchor.getL1Height() < 0) {
                    return java.util.List.of();
                }
                java.util.List<LayerAnchor.AnchorBurn> burns = anchor.getBurns();
                if (burns.isEmpty()) {
                    keys.add("anchor-empty:" + anchor.getChainId() + ":" + anchor.getL1Height());
                } else {
                    for (LayerAnchor.AnchorBurn burn : burns) {
                        if (burn == null) {
                            continue;
                        }
                        keys.add("anchor-burn:" + anchor.getChainId() + ":"
                                + (burn.getVaultRef() == null ? ""
                                        : burn.getVaultRef().toLowerCase(java.util.Locale.ROOT)) + ":"
                                + burn.getAmount() + ":"
                                + net.bigtai.bridge.BridgeBurnInfo
                                        .normalizeTokenId(burn.getTokenIdHex()) + ":"
                                + burn.getRecipient());
                    }
                }
                return keys;
            } catch (Exception e) {
                return java.util.List.of();
            }
        }
        return keys;
    }

    public static String anchorConflictKey(Block block) {
        L0AnchorHandler handler = new L0AnchorHandler(null, null);
        return handler.referenceConflictKey(block);
    }

    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
                ctx.store());
		try {
			NetworkParameters params = ctx.base() != null
					? ctx.base().getNetworkParameters() : null;
			boolean lightClient = params != null && params.isBridgeLightClientEnabled();
			if (ctx.confirmation()) {
				if (lightClient) {
					java.util.Map<String, java.util.List<
							net.bigtai.bridge.lightclient.BridgeLightClientState>> branchStates =
							branchStatesByChain(ctx.block(), ctx.store(), params,
									ctx.branchAnchor());
					// N1: verify and record against the confirming branch's
					// states, never the node's local history.
					anchorService.processReceivedAnchor(ctx.block(), ctx.store(), branchStates);
					applyLightClientState(ctx.block(), ctx.store(), params, branchStates,
							ctx.branchAnchor());
				} else {
					anchorService.processReceivedAnchor(ctx.block(), ctx.store());
					applyLightClientState(ctx.block(), ctx.store(), params, ctx.branchAnchor());
				}
				if (bridgeService != null) {
                    // H-2/F2: a block re-confirmed after a reorg may have had
                    // its vault row deleted by the earlier unconfirm. Restore
                    // it (and re-mark release spends) from the confirmed tx.
                    bridgeService.restoreVaultsForBlock(ctx.block(), ctx.store());
                }
			} else if (bridgeService != null) {
                // H-2: a reorged peg-in CROSSTANGLE block must not leave a
                // stale vault row that blocks a legitimate re-lock or is found
                // by a later peg-out lookup. A reorged release block must also
                // clear its vault spend marker so the burn can be retried.
				bridgeService.rollbackVaultsForBlock(ctx.block(), ctx.store());
			}
			if (!ctx.confirmation()) {
				rollbackLightClientState(ctx.block(), ctx.store());
			}
            anchorService.confirmAnchor(ctx.block(), ctx.confirmation(), ctx.store());
            // N4: confirmation only records the anchor. PegOutRetryService
            // performs the release afterwards, outside consensus confirmation,
            // so operator HTTP calls and release-block construction cannot
            // abort block confirmation.
        } catch (BlockStoreException e) {
            throw e;
        } catch (Exception e) {
            // A failed confirmation is not a verdict: surface it as retryable
            // so the block is re-evaluated. Never quarantine-and-record: that
            // node would report the anchor confirmed without its bridge effect
            // while peers applied it, diverging from the mesh.
            logger.error("Failed to process anchor at confirmation", e);
            throw new BlockStoreException("anchor confirmation failed", e);
        }
    }

	@Override
	public void connect(SolidityContext ctx) {
	}

	private void applyLightClientState(Block block, BlockStoreInterface store,
			NetworkParameters params) throws Exception {
		applyLightClientState(block, store, params, null);
	}

	/**
	 * C4 (latest review): confirmation verifies each anchor against the same
	 * branch-derived light-client states validation used, not the node's local
	 * current/history rows. Two anchors in one beacon then confirm in either
	 * order on every node.
	 */
	private void applyLightClientState(Block block, BlockStoreInterface store,
			NetworkParameters params, Sha256Hash confirmingBeacon) throws Exception {
		java.util.Map<String, java.util.List<
				net.bigtai.bridge.lightclient.BridgeLightClientState>> branchStates =
				confirmingBeacon == null ? null
						: branchStatesByChain(block, store, params, confirmingBeacon);
		applyLightClientState(block, store, params, branchStates, confirmingBeacon);
	}

	private java.util.Map<String, java.util.List<
			net.bigtai.bridge.lightclient.BridgeLightClientState>> branchStatesByChain(
			Block block, BlockStoreInterface store, NetworkParameters params,
			Sha256Hash confirmingBeacon) throws Exception {
		java.util.Map<String, java.util.List<
				net.bigtai.bridge.lightclient.BridgeLightClientState>> branchStatesByChain =
				new java.util.HashMap<>();
		if (params == null || !params.isBridgeLightClientEnabled() || block == null
				|| block.getTransactions() == null || confirmingBeacon == null) {
			return branchStatesByChain;
		}
		Sha256Hash prev = net.bigtai.bridge.lightclient.BridgeLightClientStore
				.previousRewardBeacon(confirmingBeacon, store);
		// Derived per source chain (all anchors in the block share its chain).
		for (Transaction tx : block.getTransactions()) {
			if (!"LayerAnchor".equals(tx.getDataClassName()) || tx.getData() == null) {
				continue;
			}
			LayerAnchor parsed = LayerAnchor.parseCanonical(tx.getData());
			java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states;
			if (prev == null) {
				states = net.bigtai.bridge.lightclient.BridgeLightClientStore
						.bootstrapStates(parsed.getChainId(), params, store);
			} else {
				states = net.bigtai.bridge.lightclient.BridgeLightClientStore
						.branchStates(parsed.getChainId(), prev, params, store);
			}
			if (states != null) {
				branchStatesByChain.put(parsed.getChainId(), states);
			}
		}
		return branchStatesByChain;
	}

	private void applyLightClientState(Block block, BlockStoreInterface store,
			NetworkParameters params,
			java.util.Map<String, java.util.List<
					net.bigtai.bridge.lightclient.BridgeLightClientState>> branchStatesByChain,
			Sha256Hash confirmingBeacon) throws Exception {
		if (params == null || !params.isBridgeLightClientEnabled() || block == null
				|| block.getTransactions() == null) {
			return;
		}
		for (Transaction tx : block.getTransactions()) {
			if (!"LayerAnchor".equals(tx.getDataClassName()) || tx.getData() == null) {
				continue;
			}
			LayerAnchor anchor = LayerAnchor.parseCanonical(tx.getData());
			net.bigtai.bridge.lightclient.BridgeLightClientState target;
			if (branchStatesByChain != null) {
				java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states =
						branchStatesByChain.get(anchor.getChainId());
				if (states == null || states.isEmpty()) {
					throw new net.bigtai.bridge.lightclient.BridgeLightClientException(
							"Cannot read branch light-client state for " + anchor.getChainId());
				}
				target = verifyAnchorFromBranchStates(anchor, states, params, store);
			} else if (confirmingBeacon != null) {
				throw new net.bigtai.bridge.lightclient.BridgeLightClientException(
						"Cannot read branch light-client state for " + anchor.getChainId());
			} else {
				target = net.bigtai.bridge.lightclient.BridgeLightClientStore.verifyFinalizedChain(
						anchor.getChainId(), anchor.getCertificates(),
						anchor.getCheckpointEpoch(), anchor.getL1RewardHeadHash(),
						anchor.getConfirmedRoot(), params, store);
			}
			// A later anchor in the same beacon may already have advanced the
			// state past this (valid) anchor's target. Confirmation order must
			// not abort the block: an older or already-applied target is a no-op.
			net.bigtai.bridge.lightclient.BridgeLightClientState current =
					net.bigtai.bridge.lightclient.BridgeLightClientStore.current(
							anchor.getChainId(), params, store);
			if (target.getEpoch() < current.getEpoch()
					|| (target.getEpoch() == current.getEpoch()
							&& target.getCheckpointHash().equals(current.getCheckpointHash()))) {
				continue;
			}
			net.bigtai.bridge.lightclient.BridgeLightClientStore.apply(
					anchor.getChainId(), target, block.getHash(), store);
		}
	}

	private net.bigtai.bridge.lightclient.BridgeLightClientState verifyAnchorFromBranchStates(
			LayerAnchor anchor,
			java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states,
			NetworkParameters params, BlockStoreInterface store)
			throws Exception {
		java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> trustedStarts =
				store == null ? null
						: net.bigtai.bridge.lightclient.BridgeLightClientStore
								.trustedBootstraps(anchor.getChainId(), params, store);
		return net.bigtai.bridge.lightclient.BridgeLightClientStore
				.verifyFinalizedFromStates(anchor.getChainId(), states, trustedStarts,
						anchor.getCertificates(), anchor.getCheckpointEpoch(),
						anchor.getL1RewardHeadHash(), anchor.getConfirmedRoot(), params);
	}

	private void rollbackLightClientState(Block block, BlockStoreInterface store)
			throws Exception {
		if (block == null || block.getTransactions() == null) {
			return;
		}
		for (Transaction tx : block.getTransactions()) {
			if (!"LayerAnchor".equals(tx.getDataClassName()) || tx.getData() == null) {
				continue;
			}
			LayerAnchor anchor = LayerAnchor.parseCanonical(tx.getData());
			net.bigtai.bridge.lightclient.BridgeLightClientStore.rollback(
					anchor.getChainId(), block.getHash(), store);
		}
	}
}
