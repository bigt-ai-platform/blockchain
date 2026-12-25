package net.bigtai.bridge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.bigtai.core.PQKey;

/**
 * C4 (2026-12-25 review): in-memory partial-signature store keyed by the exact
 * release request ({@code chainId|anchorBlockHash|vaultRef|txDigest}).
 *
 * <p>Every accepted partial is verified against the vault redeem pubkeys before
 * it is retained and is deduplicated by operator public key. Entries are
 * dropped when the request is completed or the vault is spent/reorged; a node
 * restart simply re-requests signatures from the operators.</p>
 */
public class VaultReleaseSignatureStore {

    private final Map<String, Map<String, VaultReleasePartialSignature>> byRequest =
            new ConcurrentHashMap<>();

    /** Verifies and stores a partial; returns this request's distinct signer count. */
    public synchronized int add(VaultReleaseRequest request,
            VaultReleasePartialSignature partial, List<PQKey> redeemPubKeys)
            throws VaultReleaseException {
        if (request == null || !request.structurallyValid()) {
            throw new VaultReleaseException("invalid vault release request");
        }
        String signerHex = VaultReleaseCombiner.verifyPartial(request, partial, redeemPubKeys);
        Map<String, VaultReleasePartialSignature> signatures =
                byRequest.computeIfAbsent(request.key(), k -> new LinkedHashMap<>());
        signatures.putIfAbsent(signerHex, partial);
        return signatures.size();
    }

    public synchronized int count(VaultReleaseRequest request) {
        if (request == null) {
            return 0;
        }
        Map<String, VaultReleasePartialSignature> signatures = byRequest.get(request.key());
        return signatures == null ? 0 : signatures.size();
    }

    public synchronized List<VaultReleasePartialSignature> signaturesFor(
            VaultReleaseRequest request) {
        if (request == null) {
            return List.of();
        }
        Map<String, VaultReleasePartialSignature> signatures = byRequest.get(request.key());
        return signatures == null ? List.of() : new ArrayList<>(signatures.values());
    }

    public synchronized void clear(VaultReleaseRequest request) {
        if (request != null) {
            byRequest.remove(request.key());
        }
    }

    /** Drops cached partials for a spent/settled vault across any anchor/txDigest. */
    public synchronized void clearForVault(String chainId, String vaultRef) {
        if (chainId == null || vaultRef == null) {
            return;
        }
        String prefix = chainId + "|";
        byRequest.keySet().removeIf(key -> key.startsWith(prefix) && key.contains("|" + vaultRef + "|"));
    }

    public synchronized int size() {
        return byRequest.size();
    }
}
