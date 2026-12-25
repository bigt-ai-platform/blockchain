package net.bigtai.bridge;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;

/**
 * C4 (2026-12-25 review): verifies independent operator partial signatures and
 * combines any {@code threshold} of them into the standard ordered P2SH
 * multisig {@code scriptSig} for the deterministic vault release transaction.
 */
public final class VaultReleaseCombiner {

    private VaultReleaseCombiner() {
    }

    /**
     * Verifies one partial signature against the vault redeem pubkeys and the
     * request's {@code txDigest}. Returns the signer's normalized public-key
     * hex so callers can deduplicate one signature per operator.
     */
    public static String verifyPartial(VaultReleaseRequest request,
            VaultReleasePartialSignature partial, List<PQKey> redeemPubKeys)
            throws VaultReleaseException {
        if (request == null || !request.structurallyValid()) {
            throw new VaultReleaseException("invalid vault release request");
        }
        if (partial == null || !partial.structurallyValid()) {
            throw new VaultReleaseException("invalid vault release partial signature");
        }
        if (redeemPubKeys == null || redeemPubKeys.isEmpty()) {
            throw new VaultReleaseException("no vault redeem pubkeys configured");
        }
        PQKey signer;
        try {
            signer = PQKey.fromPublicOnly(Utils.HEX.decode(partial.getOperatorPubkey()));
        } catch (Exception invalid) {
            throw new VaultReleaseException("malformed operator public key", invalid);
        }
        String signerHex = Utils.HEX.encode(signer.getPublicKeyBytes())
                .toLowerCase(java.util.Locale.ROOT);
        boolean authorized = false;
        for (PQKey pub : redeemPubKeys) {
            if (pub != null && signerHex.equals(Utils.HEX.encode(pub.getPublicKeyBytes())
                    .toLowerCase(java.util.Locale.ROOT))) {
                authorized = true;
                break;
            }
        }
        if (!authorized) {
            throw new VaultReleaseException(
                    "operator key " + signerHex + " is not in the vault redeem script");
        }
        byte[] signature;
        try {
            signature = Utils.HEX.decode(partial.getSignature());
        } catch (Exception invalid) {
            throw new VaultReleaseException("malformed operator signature", invalid);
        }
        Sha256Hash digest;
        try {
            digest = Sha256Hash.wrap(request.getTxDigest().toLowerCase(java.util.Locale.ROOT));
        } catch (RuntimeException invalid) {
            throw new VaultReleaseException("malformed release txDigest", invalid);
        }
        boolean valid;
        try {
            valid = PQScriptUtils.verifyPQ(signer.getPublicKeyBytes(), signature, digest);
        } catch (Exception invalid) {
            valid = false;
        }
        if (!valid) {
            throw new VaultReleaseException(
                    "operator signature from " + signerHex + " does not verify the release txDigest");
        }
        return signerHex;
    }

    /**
     * Verifies and combines at least {@code threshold} partial signatures into
     * {@code unsignedTx}'s vault input. Signatures are ordered by the signer's
     * position in the sorted redeem script (OP_CHECKMULTISIG is order
     * sensitive). The returned transaction is the same deterministic unsigned
     * transaction plus the combined {@code scriptSig}.
     */
    public static Transaction combine(VaultReleaseRequest request, Transaction unsignedTx,
            Script vaultScript, Script redeemScript, int threshold,
            List<PQKey> redeemPubKeys, List<VaultReleasePartialSignature> partials)
            throws VaultReleaseException {
        if (request == null || !request.structurallyValid()) {
            throw new VaultReleaseException("invalid vault release request");
        }
        if (unsignedTx == null || vaultScript == null || redeemScript == null) {
            throw new VaultReleaseException("missing release transaction or redeem script");
        }
        if (threshold <= 0 || redeemPubKeys == null || redeemPubKeys.size() < threshold) {
            throw new VaultReleaseException("invalid vault threshold configuration");
        }
        String actualDigest = VaultReleaseTransactionBuilder.releaseDigestHex(
                unsignedTx, vaultScript, redeemScript);
        if (!actualDigest.equalsIgnoreCase(request.getTxDigest())) {
            throw new VaultReleaseException(
                    "request txDigest does not match the deterministic release transaction");
        }
        List<PQKey> pubkeys = new ArrayList<>(redeemPubKeys);
        pubkeys.sort(PQKey.PUBKEY_COMPARATOR);
        Map<String, Integer> indexByKey = new HashMap<>();
        for (int i = 0; i < pubkeys.size(); i++) {
            indexByKey.put(Utils.HEX.encode(pubkeys.get(i).getPublicKeyBytes())
                    .toLowerCase(java.util.Locale.ROOT), i);
        }
        Map<Integer, byte[]> signaturesByIndex = new HashMap<>();
        Set<String> seenSigners = new HashSet<>();
        if (partials != null) {
            for (VaultReleasePartialSignature partial : partials) {
                if (partial == null) {
                    continue;
                }
                String signerHex = verifyPartial(request, partial, pubkeys);
                if (!seenSigners.add(signerHex)) {
                    continue; // dedupe by operator public key
                }
                Integer index = indexByKey.get(signerHex);
                if (index == null) {
                    throw new VaultReleaseException(
                            "verified signer is absent from the sorted redeem script");
                }
                signaturesByIndex.put(index, Utils.HEX.decode(partial.getSignature()));
            }
        }
        if (signaturesByIndex.size() < threshold) {
            throw new VaultReleaseException("need " + threshold + " vault signatures but have "
                    + signaturesByIndex.size());
        }
        List<Integer> ordered = new ArrayList<>(signaturesByIndex.keySet());
        ordered.sort(Comparator.naturalOrder());
        List<byte[]> signatures = new ArrayList<>();
        for (int i = 0; i < threshold; i++) {
            signatures.add(signaturesByIndex.get(ordered.get(i)));
        }
        unsignedTx.getInput(0).setScriptSig(
                ScriptBuilder.createMultiSigInputScriptBytes(signatures, redeemScript.getProgram()));
        unsignedTx.resetHash();
        return unsignedTx;
    }
}
