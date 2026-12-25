package net.bigtai.bridge;

import java.util.Arrays;

import net.bigtai.core.Address;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.wallet.FreeStandingTransactionOutput;

/**
 * C4 (2026-12-25 review): deterministic vault-release transaction builder
 * shared by {@link BridgeService} and independent operators.
 *
 * <p>Every byte of the unsigned transaction comes from chain facts:</p>
 * <ul>
 *   <li>the exact locked vault outpoint ({@code pegInBlockHash:0}) and its
 *       peg-in transaction hash;</li>
 *   <li>the anchor burn's recipient, amount and token;</li>
 *   <li>the {@link VaultReleaseInfo} record binding the spend to the burn;</li>
 *   <li>fixed version, locktime and sequence fields.</li>
 * </ul>
 *
 * <p>No node-local value (height, time, mempool fee, random id) is included,
 * so every operator derives the same {@code txDigest} and an arbitrary
 * threshold of independent partial signatures combines into one valid P2SH
 * spend.</p>
 */
public final class VaultReleaseTransactionBuilder {

    /** Fixed release transaction version (matches the legacy release builder). */
    public static final int RELEASE_VERSION = 1;
    /** Fixed release transaction locktime. */
    public static final long RELEASE_LOCKTIME = 0L;

    private VaultReleaseTransactionBuilder() {
    }

    /**
     * Builds the unsigned deterministic release transaction. The input
     * scriptSig is left empty; the caller signs or combines operator partial
     * signatures over {@link #releaseSighash(Transaction, Script, Script)}.
     */
    public static Transaction build(NetworkParameters params, Script vaultScript,
            Sha256Hash pegInBlockHash, Sha256Hash pegInTxHash, long amountSat,
            String tokenIdHex, Address recipient, VaultReleaseInfo releaseInfo)
            throws VaultReleaseException {
        if (params == null || vaultScript == null || pegInBlockHash == null
                || pegInTxHash == null || recipient == null || releaseInfo == null) {
            throw new VaultReleaseException("missing release transaction inputs");
        }
        if (amountSat <= 0L) {
            throw new VaultReleaseException("release amount must be positive");
        }
        if (releaseInfo.getAmount() != amountSat
                || !java.util.Objects.equals(releaseInfo.getTokenIdHex(), tokenIdHex)
                || !java.util.Objects.equals(releaseInfo.getRecipient(),
                        recipient.toBase58())) {
            throw new VaultReleaseException("VaultReleaseInfo does not match release outputs");
        }
        if (!java.util.Objects.equals(releaseInfo.getVaultRef(),
                VaultReleaseInfo.canonicalVaultRef(pegInBlockHash, 0L))) {
            throw new VaultReleaseException("VaultReleaseInfo vaultRef does not match release input");
        }
        byte[] tokenId;
        try {
            tokenId = Utils.HEX.decode(tokenIdHex);
        } catch (Exception invalid) {
            throw new VaultReleaseException("invalid release token id", invalid);
        }
        Address vaultAddress = addressForScript(params, vaultScript);
        UTXO vaultUtxo = new UTXO();
        vaultUtxo.setBlockHash(pegInBlockHash);
        vaultUtxo.setHash(pegInTxHash);
        vaultUtxo.setIndex(0L);
        vaultUtxo.setValue(Coin.valueOf(amountSat, tokenId));
        vaultUtxo.setTokenid(tokenIdHex);
        vaultUtxo.setAddress(vaultAddress == null ? null : vaultAddress.toBase58());
        vaultUtxo.setScript(vaultScript);
        vaultUtxo.setConfirmed(true);
        vaultUtxo.setSpent(false);

        Transaction tx = new Transaction(params);
        tx.setVersion(RELEASE_VERSION);
        tx.setLockTime(RELEASE_LOCKTIME);
        tx.addInput(pegInBlockHash, new FreeStandingTransactionOutput(params, vaultUtxo));
        TransactionInput input = tx.getInput(0);
        input.setSequenceNumber(TransactionInput.NO_SEQUENCE);
        tx.addOutput(Coin.valueOf(amountSat, tokenId), recipient);
        tx.setDataClassName(VaultReleaseInfo.DATA_CLASS);
        try {
            tx.setData(releaseInfo.toBytes());
        } catch (Exception e) {
            throw new VaultReleaseException("cannot encode VaultReleaseInfo", e);
        }
        tx.resetHash();
        return tx;
    }

    /**
     * The exact release-input sighash. A P2SH vault signs the redeem script
     * program (the current M-of-N rule); a legacy P2PKH vault signs its
     * scriptPubKey program.
     */
    public static Sha256Hash releaseSighash(Transaction tx, Script vaultScript, Script redeemScript)
            throws VaultReleaseException {
        if (tx == null || vaultScript == null || tx.getInputs() == null
                || tx.getInputs().isEmpty()) {
            throw new VaultReleaseException("missing release transaction for sighash");
        }
        if (vaultScript.isPayToScriptHash()) {
            if (redeemScript == null) {
                throw new VaultReleaseException(
                        "P2SH vault release requires the vault redeem script");
            }
            if (!Arrays.equals(
                    net.bigtai.script.ScriptBuilder.createP2SHOutputScript(redeemScript).getProgram(),
                    vaultScript.getProgram())) {
                throw new VaultReleaseException(
                        "vault redeem script does not match the genesis vault script");
            }
            return tx.hashForSignature(0, redeemScript.getProgram(),
                    Transaction.SigHash.ALL, false);
        }
        return tx.hashForSignature(0, vaultScript.getProgram(),
                Transaction.SigHash.ALL, false);
    }

    /** Canonical hex digest of the release sighash. */
    public static String releaseDigestHex(Transaction tx, Script vaultScript, Script redeemScript)
            throws VaultReleaseException {
        return Utils.HEX.encode(releaseSighash(tx, vaultScript, redeemScript).getBytes())
                .toLowerCase(java.util.Locale.ROOT);
    }

    private static Address addressForScript(NetworkParameters params, Script script) {
        if (params == null || script == null) {
            return null;
        }
        if (script.isPayToScriptHash()) {
            return Address.fromP2SHScript(params, script);
        }
        byte[] pubKeyHash = script.getPubKeyHash();
        return pubKeyHash == null ? null : Address.fromHash160(params, pubKeyHash);
    }
}
