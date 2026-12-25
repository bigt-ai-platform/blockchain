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
        // C1/C2: a certificate is a real supermajority link and may skip
        // epochs (a finality catch-up or a quiet period votes from the last
        // justified source to the current target). It must advance the trusted
        // epoch, never stay at or go behind it.
        if (certificate.getEpoch() <= trusted.getEpoch()) {
            throw new BridgeLightClientException(
                    "certificate must advance the trusted epoch (trusted " + trusted.getEpoch()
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
        ValidatorSetSnapshot trustedSet = trusted.getValidatorSet();
        ValidatorSetSnapshot nextSet = certificate.getNextValidatorSet();
        // H2: enforce the shared validator maximum at activation, not only in
        // the certificate builder. A verifier that accepts a larger trusted or
        // next set would activate a checkpoint whose later links cannot fit
        // the consensus proof budget.
        if (trustedSet == null || trustedSet.getValidators() == null
                || trustedSet.getValidators().isEmpty()) {
            throw new BridgeLightClientException("trusted validator set is missing");
        }
        if (trustedSet.getValidators().size() > ValidatorSetSnapshot.MAX_VALIDATORS) {
            throw new BridgeLightClientException(
                    "trusted validator set has " + trustedSet.getValidators().size()
                            + " validators, exceeding the shared maximum of "
                            + ValidatorSetSnapshot.MAX_VALIDATORS);
        }
        if (nextSet == null) {
            // C3: an omitted snapshot means the validator set did not rotate.
            if (!trustedSet.getHash().equals(certificate.getNextValidatorSetHash())) {
                throw new BridgeLightClientException(
                        "certificate next validator set hash does not match the trusted set");
            }
            nextSet = trustedSet;
        } else if (!nextSet.getHash().equals(certificate.getNextValidatorSetHash())) {
            throw new BridgeLightClientException(
                    "certificate next validator set does not match its committed hash");
        }
        if (nextSet.getValidators() == null || nextSet.getValidators().isEmpty()
                || nextSet.getValidators().size() > ValidatorSetSnapshot.MAX_VALIDATORS) {
            throw new BridgeLightClientException(
                    "certificate next validator set exceeds the shared maximum of "
                            + ValidatorSetSnapshot.MAX_VALIDATORS);
        }

        Set<String> counted = new HashSet<>();
        BigInteger signedWeight = BigInteger.ZERO;
        Sha256Hash digest = certificate.signingDigest();
        for (BridgeCheckpointCertificate.Signature signature : certificate.getSignatures()) {
            if (signature == null) {
                throw new BridgeLightClientException("null certificate signature");
            }
            ValidatorSetSnapshot.Validator validator;
            if (signature.hasValidatorIndex()) {
                int index = signature.getValidatorIndex();
                if (index < 0 || index >= trustedSet.getValidators().size()) {
                    throw new BridgeLightClientException(
                            "certificate signer index is out of range: " + index);
                }
                validator = trustedSet.getValidators().get(index);
                byte[] explicit = signature.getValidatorPubkey();
                if (explicit != null && !java.util.Arrays.equals(
                        explicit, validator.getPubkey())) {
                    throw new BridgeLightClientException(
                            "certificate signer index/pubkey mismatch at " + index);
                }
            } else {
                byte[] pubkey = signature.getValidatorPubkey();
                validator = trustedSet.find(pubkey);
                if (validator == null) {
                    throw new BridgeLightClientException(
                            "certificate signer is not in the trusted validator set: "
                                    + Utils.HEX.encode(pubkey));
                }
            }
            byte[] pubkey = validator.getPubkey();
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
