package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.List;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * Branch-derived TOKEN_CREATION uniqueness.
 *
 * <p>The node-local {@code getTokenIssuingConfirmedBlock} /
 * {@code getDomainIssuingConfirmedBlock} indexes describe which issuance this
 * node happened to confirm. On a mesh where two nodes confirmed different
 * branches those indexes disagree, so validity must be a function of the
 * candidate block's own confirmed ancestry. The admission-time token fact
 * carries the issuance identity per block; the ancestry fold's confirmed set
 * selects the issuers that actually lie on the candidate's branch.
 *
 * <p>When the ancestry cannot be read the check throws a retryable
 * {@link TransientCheckException} rather than producing a permanent Invalid
 * verdict. The local index is only consulted as an explicit fallback when the
 * candidate's parent is a non-chain legacy fixture (genesis/zero anchor) with
 * no branch lineage recorded.
 */
public final class BranchIssuance {

    private BranchIssuance() {
    }

    /** Canonical issuance uniqueness key. */
    public record Identity(boolean domain, String tokenId, long index, String tokenName,
            String domainPred) {
        public static Identity forToken(String tokenId, long index) {
            return new Identity(false, tokenId, index, null, null);
        }

        public static Identity forDomain(String tokenName, String domainPred, long index) {
            return new Identity(true, null, index, tokenName, domainPred);
        }
    }

    /**
     * The confirmed issuer of {@code identity} on {@code candidate}'s parent
     * ancestry, or null when the branch has none. A result equal to the
     * candidate's own hash means re-validation of the issuing block itself.
     */
    public static Sha256Hash confirmedIssuer(Block candidate, Identity identity,
            BlockStoreInterface store) {
        return confirmedIssuer(candidate, identity, null, store);
    }

    /**
     * Branch-anchored variant used when a block is validated as a reference of
     * a confirming beacon. {@code branchAnchor} is that beacon's reward parent:
     * uniqueness must be a fact of the branch the block is being confirmed on,
     * not of the candidate's own (submitter-chosen) DAG parent. Otherwise a
     * second issuance block can pick an older parent that predates the first
     * confirmation and pass the replay check.
     */
    public static Sha256Hash confirmedIssuer(Block candidate, Identity identity,
            Sha256Hash branchAnchor, BlockStoreInterface store) {
        if (candidate == null || candidate.getHash() == null || identity == null || store == null) {
            return null;
        }
        Sha256Hash candidateHash = candidate.getHash();
        Sha256Hash anchor = branchAnchor != null ? branchAnchor : candidate.getPrevBlockHash();
        if (anchor == null) {
            throw new TransientCheckException(
                    "issuance ancestry is unavailable for " + candidateHash);
        }
        AncestryFold fold;
        try {
            fold = StakeService.branchFoldFor(anchor, store);
        } catch (TransientCheckException e) {
            if (StakeService.isLegacyAncestryAnchor(anchor, store)) {
                return legacyLocalIssuer(identity, candidateHash, store);
            }
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            if (StakeService.isLegacyAncestryAnchor(anchor, store)) {
                return legacyLocalIssuer(identity, candidateHash, store);
            }
            throw new TransientCheckException(
                    "issuance ancestry is not readable at " + anchor, e);
        } catch (RuntimeException e) {
            if (StakeService.isLegacyAncestryAnchor(anchor, store)) {
                return legacyLocalIssuer(identity, candidateHash, store);
            }
            throw e;
        }
        return resolveIssuer(candidateHash, identity, anchor, fold, store);
    }

    /**
     * Resolves the issuer against an already-built branch fold. Package-visible
     * so tests can exercise the windowed floor-window resolution without
     * weakening the live consensus walk (which defers on an imported floor).
     */
    static Sha256Hash resolveIssuer(Sha256Hash candidateHash, Identity identity,
            Sha256Hash anchor, AncestryFold fold, BlockStoreInterface store) {
        java.util.Map<Sha256Hash, Long> confirmed = fold.confirmedBlocks();
        String tokenId = identity.domain() ? null : identity.tokenId();
        List<Sha256Hash> indexed = BranchFacts.tokenIssuanceCandidates(tokenId, identity.index(),
                identity.domain(), identity.tokenName(), identity.domainPred(), store);
        List<Sha256Hash> candidates = new ArrayList<>();
        if (indexed != null) {
            candidates.addAll(indexed);
        }
        candidates.sort(java.util.Comparator.comparing(Sha256Hash::toString));
        for (Sha256Hash issuer : candidates) {
            if (issuer == null || issuer.equals(candidateHash)
                    || !confirmed.containsKey(issuer)) {
                continue;
            }
            BranchFacts.TokenIssuanceFact fact =
                    BranchFacts.readTokenIssuanceFact(issuer, store);
            if (fact == null || !matches(fact, identity)) {
                continue;
            }
            return issuer;
        }
        Sha256Hash local = localIssuerBlock(identity, store);
        if (fold.historyStart() > 0L) {
            return importedIssuer(candidateHash, identity, local, candidates, confirmed, store);
        }
        if (local != null) {
            if (local.equals(candidateHash)) {
                return null;
            }
            if (confirmed.containsKey(local)) {
                return local;
            }
            if (branchIsAuthoritative(anchor, fold, store)) {
                return null;
            }
            // Legacy fixture: no branch lineage exists at all, keep the
            // explicit local-index fixture fallback.
            return local;
        }
        return null;
    }

    /**
     * Imported/windowed fold resolution (C5): the fold's confirmed set covers
     * only the W_confirmed window, so a pre-window issuance can only be decided
     * from the authenticated floor membership image. The local block's presence
     * is never evidence of being below the window (a late replay can store the
     * block row); the fold's window and the authenticated {@code tokens} image
     * decide. A node-local index that cannot be authenticated defers.
     */
    private static Sha256Hash importedIssuer(Sha256Hash candidateHash, Identity identity,
            Sha256Hash local, List<Sha256Hash> indexed, java.util.Map<Sha256Hash, Long> confirmed,
            BlockStoreInterface store) {
        AncestryCheckpointIndex.FloorBaseline floor = currentFloorBaseline(store);
        if (local != null) {
            if (local.equals(candidateHash)) {
                return null;
            }
            if (confirmed.containsKey(local)) {
                return local;
            }
            return authenticatedFloorIssuer(local, identity, floor, store);
        }
        // No node-local index row: an authenticated floor token member may
        // still be the unique pre-window issuer. Confirm any locally indexed
        // candidate through the same membership proof first.
        for (Sha256Hash issuer : indexed) {
            if (issuer == null || issuer.equals(candidateHash)) {
                continue;
            }
            if (confirmed.containsKey(issuer)) {
                BranchFacts.TokenIssuanceFact fact = BranchFacts.readTokenIssuanceFact(issuer, store);
                if (fact != null && matches(fact, identity)) {
                    return issuer;
                }
                continue;
            }
            BranchFacts.TokenIssuanceFact fact = BranchFacts.readTokenIssuanceFact(issuer, store);
            if (fact != null && matches(fact, identity)) {
                try {
                    return authenticatedFloorIssuer(issuer, identity, floor, store);
                } catch (TransientCheckException notMember) {
                    // A sibling/stale candidate is not proof of absence.
                }
            }
        }
        return floorTokenIssuer(identity, candidateHash, floor, store);
    }

    /**
     * Scans the authenticated floor {@code token} module image for the unique
     * token row matching {@code identity}. Every member leaf must have a
     * readable local token row to prove absence; an unreadable/missing row or
     * multiple matches defers instead of guessing.
     */
    private static Sha256Hash floorTokenIssuer(Identity identity, Sha256Hash candidateHash,
            AncestryCheckpointIndex.FloorBaseline floor, BlockStoreInterface store) {
        net.bigtai.state.SnapshotRecords.FloorMembershipImage image =
                floor.baseline().images.get("token");
        if (image == null) {
            throw new TransientCheckException(
                    "imported issuance has no verified floor token module image");
        }
        byte[] prefix = tokenLeafPrefix();
        Sha256Hash match = null;
        for (net.bigtai.state.SnapshotRecords.FloorMembershipImage.ImageLeaf leaf : image.leaves) {
            if (leaf == null || leaf.keyMaterial == null
                    || !startsWith(leaf.keyMaterial, prefix)) {
                continue;
            }
            int offset = prefix.length;
            if (leaf.keyMaterial.length - offset != 32) {
                continue;
            }
            byte[] issuerBytes = java.util.Arrays.copyOfRange(leaf.keyMaterial, offset,
                    leaf.keyMaterial.length);
            Sha256Hash issuer = Sha256Hash.wrap(issuerBytes);
            net.bigtai.core.Token token;
            try {
                token = store.getTokenByBlockHash(issuer);
            } catch (UnsupportedOperationException ignored) {
                throw new TransientCheckException(
                        "floor token rows are not readable for " + issuer);
            } catch (TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new TransientCheckException(
                        "floor token row is not readable for " + issuer, e);
            }
            if (token == null) {
                throw new TransientCheckException(
                        "floor token member row is missing locally for " + issuer);
            }
            if (!matchesToken(token, identity) || issuer.equals(candidateHash)) {
                continue;
            }
            if (match != null && !match.equals(issuer)) {
                throw new TransientCheckException(
                        "imported issuance has multiple floor token members");
            }
            match = issuer;
        }
        return match;
    }

    private static byte[] tokenLeafPrefix() {
        return net.bigtai.state.StateTree.keyMaterial("tokens", new byte[0]);
    }

    private static boolean startsWith(byte[] value, byte[] prefix) {
        if (value.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (value[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Resolves an imported issuer from the verified floor membership image.
     * The floor baseline is loaded fail-closed with the store's configured
     * snapshot era; the issuer must be an authenticated {@code tokens} floor
     * member and, when the local row is readable, must still match the requested
     * issuance identity. Any missing baseline/membership or mismatch defers.
     */
    private static Sha256Hash authenticatedFloorIssuer(Sha256Hash issuer, Identity identity,
            AncestryCheckpointIndex.FloorBaseline floor, BlockStoreInterface store) {
        if (floor == null) {
            throw new TransientCheckException(
                    "imported issuance has no verified floor baseline for " + issuer);
        }
        byte[] keyMaterial = net.bigtai.state.StateTree.keyMaterial("tokens",
                issuer.getBytes());
        if (floor.baseline().valueHash("token", keyMaterial) == null) {
            throw new TransientCheckException(
                    "issuer " + issuer + " is not an authenticated floor token member");
        }
        try {
            net.bigtai.core.Token token = store.getTokenByBlockHash(issuer);
            if (token != null && !matchesToken(token, identity)) {
                throw new TransientCheckException(
                        "local token row " + issuer + " disagrees with the requested issuance");
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (UnsupportedOperationException ignored) {
            // Fixture without token rows: the authenticated floor leaf stands.
        } catch (Exception e) {
            throw new TransientCheckException(
                    "local token row is not readable for " + issuer, e);
        }
        return issuer;
    }

    private static AncestryCheckpointIndex.FloorBaseline currentFloorBaseline(
            BlockStoreInterface store) {
        net.bigtai.params.NetworkParameters params;
        try {
            params = store.getParams();
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "issuance floor parameters are not readable", e);
        }
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        if (slots <= 0L) {
            throw new TransientCheckException(
                    "imported issuance requires slotsPerEpoch");
        }
        AncestryCheckpointIndex.FloorBaseline floor;
        try {
            floor = AncestryCheckpointIndex.loadCurrentFloorBaseline(store, slots, null);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "imported issuance floor baseline is unavailable", e);
        }
        if (floor == null) {
            throw new TransientCheckException(
                    "imported issuance has no verified floor baseline");
        }
        return floor;
    }

    private static boolean matchesToken(net.bigtai.core.Token token, Identity id) {
        if (token.getTokenindex() != id.index()) {
            return false;
        }
        if (id.domain()) {
            return Boolean.TRUE.equals(token.isTokenDomainname())
                    && java.util.Objects.equals(token.getTokenname(), id.tokenName())
                    && java.util.Objects.equals(token.getDomainNameBlockHash(), id.domainPred());
        }
        return java.util.Objects.equals(token.getTokenid(), id.tokenId());
    }

    private static boolean matches(BranchFacts.TokenIssuanceFact fact, Identity id) {
        if (fact.tokenIndex() != id.index()) {
            return false;
        }
        if (id.domain()) {
            return fact.domain()
                    && java.util.Objects.equals(fact.tokenName(), id.tokenName())
                    && java.util.Objects.equals(fact.domainPred(), id.domainPred());
        }
        // Token identity is (tokenid, index) whether or not the issuance is
        // also a domain token; the fact keeps both identities.
        return java.util.Objects.equals(fact.tokenId(), id.tokenId());
    }

    private static boolean branchIsAuthoritative(Sha256Hash anchor, AncestryFold fold,
            BlockStoreInterface store) {
        if (fold != null && !fold.confirmedBlocks().isEmpty()) {
            return true;
        }
        try {
            if (BranchFacts.read(anchor, store) != null) {
                return true;
            }
            Block a = store.get(anchor);
            // A stored anchor block (including the chain's BLOCKTYPE_INITIAL
            // genesis) defines a real branch ancestry with no confirmed issuer
            // for this identity. Only an unresolvable synthetic anchor (zero
            // hash) is a legacy fixture that may consult the local index.
            return a != null;
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "issuance branch authority is not readable at " + anchor, e);
        }
    }

    private static Sha256Hash legacyLocalIssuer(Identity identity, Sha256Hash candidateHash,
            BlockStoreInterface store) {
        Sha256Hash local = localIssuerBlock(identity, store);
        if (local == null || local.equals(candidateHash)) {
            return null;
        }
        return local;
    }

    private static Sha256Hash localIssuerBlock(Identity identity, BlockStoreInterface store) {
        try {
            net.bigtai.server.core.BlockWrap wrap = identity.domain()
                    ? store.getDomainIssuingConfirmedBlock(identity.tokenName(),
                            identity.domainPred(), identity.index())
                    : store.getTokenIssuingConfirmedBlock(identity.tokenId(), identity.index());
            return wrap == null ? null : wrap.getBlockHash();
        } catch (TransientCheckException e) {
            throw e;
        } catch (UnsupportedOperationException unsupported) {
            return null;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "local issuance index is not readable for " + identity, e);
        }
    }
}
