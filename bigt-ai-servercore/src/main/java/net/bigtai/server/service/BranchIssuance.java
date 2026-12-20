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
        java.util.Map<Sha256Hash, Long> confirmed = fold.confirmedBlocks();
        String tokenId = identity.domain() ? null : identity.tokenId();
        List<Sha256Hash> indexed = BranchFacts.tokenIssuanceCandidates(tokenId, identity.index(),
                identity.domain(), identity.tokenName(), identity.domainPred(), store);
        if (indexed != null) {
            List<Sha256Hash> sorted = new ArrayList<>(indexed);
            sorted.sort(java.util.Comparator.comparing(Sha256Hash::toString));
            for (Sha256Hash issuer : sorted) {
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
        }
        Sha256Hash local = localIssuerBlock(identity, store);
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
        if (!branchIsAuthoritative(anchor, fold, store)) {
            return null;
        }
        return null;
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
