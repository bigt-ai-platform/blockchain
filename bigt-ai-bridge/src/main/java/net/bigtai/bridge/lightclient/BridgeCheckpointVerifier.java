package net.bigtai.bridge.lightclient;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.Set;

import net.bigtai.core.PQKey;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;

/**
 * Verifies one-epoch, supermajority bridge checkpoint transitions against a
 * previously trusted light-client state. No chain store or HTTP endpoint is
 * consulted: only the trusted state and the self-contained certificate.
 */
public final class BridgeCheckpointVerifier {

    private BridgeCheckpointVerifier() {
    }

    public static BridgeLightClientState advance(BridgeLightClientState trusted,
            BridgeCheckpointCertificate certificate) throws BridgeLightClientException {
        if (trusted == null) {
            throw new BridgeLightClientException("missing trusted light-client state");
        }
        if (certificate == null) {
            throw new BridgeLightClientException("missing bridge checkpoint certificate");
        }
        if (!trusted.getChainId().equals(certificate.getChainId())) {
            throw new BridgeLightClientException("certificate chain does not match trusted chain");
        }
        if (certificate.getPreviousEpoch() != trusted.getEpoch()) {
            throw new BridgeLightClientException(
                    "certificate previous epoch " + certificate.getPreviousEpoch()
                            + " does not match trusted epoch " + trusted.getEpoch());
        }
        if (certificate.getEpoch() != trusted.getEpoch() + 1) {
            throw new BridgeLightClientException(
                    "certificate must advance exactly one epoch (trusted " + trusted.getEpoch()
                            + ", target " + certificate.getEpoch() + ")");
        }
        if (!trusted.getCheckpointHash().equals(certificate.getPreviousCheckpointHash())) {
            throw new BridgeLightClientException(
                    "certificate does not extend the trusted checkpoint");
        }
        if (certificate.getBlockHash() == null) {
            throw new BridgeLightClientException("certificate has no target block hash");
        }
        if (certificate.getConfirmedBlocksRoot() == null) {
            throw new BridgeLightClientException("certificate has no confirmed-block root");
        }
        if (Sha256Hash.ZERO_HASH.equals(certificate.getConfirmedBlocksRoot())) {
            throw new BridgeLightClientException("certificate confirmed-block root is empty");
        }
        ValidatorSetSnapshot nextSet = certificate.getNextValidatorSet();
        if (nextSet == null || !nextSet.getHash().equals(certificate.getNextValidatorSetHash())) {
            throw new BridgeLightClientException(
                    "certificate next validator set does not match its committed hash");
        }

        Set<String> counted = new HashSet<>();
        BigInteger signedWeight = BigInteger.ZERO;
        Sha256Hash digest = certificate.signingDigest();
        ValidatorSetSnapshot trustedSet = trusted.getValidatorSet();
        for (BridgeCheckpointCertificate.Signature signature : certificate.getSignatures()) {
            if (signature == null) {
                throw new BridgeLightClientException("null certificate signature");
            }
            byte[] pubkey = signature.getValidatorPubkey();
            ValidatorSetSnapshot.Validator validator = trustedSet.find(pubkey);
            if (validator == null) {
                throw new BridgeLightClientException(
                        "certificate signer is not in the trusted validator set: "
                                + Utils.HEX.encode(pubkey));
            }
            String keyHex = Utils.HEX.encode(pubkey);
            if (!counted.add(keyHex)) {
                throw new BridgeLightClientException(
                        "duplicate certificate signer: " + keyHex);
            }
            boolean valid;
            try {
                valid = PQScriptUtils.verifyPQ(
                        PQKey.fromPublicOnly(pubkey).getPublicKeyBytes(),
                        signature.getSignature(), digest);
            } catch (Exception e) {
                throw new BridgeLightClientException(
                        "invalid certificate signature encoding for " + keyHex, e);
            }
            if (!valid) {
                throw new BridgeLightClientException(
                        "invalid certificate signature for " + keyHex);
            }
            signedWeight = signedWeight.add(validator.getWeight());
        }
        if (!trustedSet.hasSupermajority(signedWeight)) {
            throw new BridgeLightClientException(
                    "certificate has no strict supermajority: signed=" + signedWeight
                            + " total=" + trustedSet.getTotalWeight());
        }
        return new BridgeLightClientState(trusted.getChainId(), certificate.getEpoch(),
                certificate.getBlockHash(), certificate.getConfirmedBlocksRoot(), nextSet);
    }
}
