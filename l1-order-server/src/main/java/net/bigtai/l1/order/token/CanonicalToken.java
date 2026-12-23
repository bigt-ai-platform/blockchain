package net.bigtai.l1.order.token;

import java.util.List;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.service.base.OrderRecordDerivation;
import net.bigtai.store.BlockStoreInterface;

/**
 * Deterministic choice of the token row a consensus rule reads.
 *
 * <p>{@code getTokenID(id)} returns every row for a token id, in no defined
 * order, and including conflicting issuances of the same token index and
 * every reissue. Reading {@code get(0)} let two nodes price an order or settle
 * a market with different rows. Selection first restricts to rows accepted or
 * confirmed on the branch (never a row whose issuance lost on the branch), then
 * orders the remaining rows by token index and block hash only: the row's
 * {@code isConfirmed} column is not used as an ordering tie-break.</p>
 */
public final class CanonicalToken {

    private CanonicalToken() {
    }

    /** The canonical branch row for {@code tokenid}, or null when the token is unknown. */
    public static Token of(BlockStoreInterface store, String tokenid) throws BlockStoreException {
        return OrderRecordDerivation.canonicalToken(store, tokenid);
    }

    /** The canonical row on the branch ending at {@code branchAnchor}, or null. */
    public static Token of(BlockStoreInterface store, String tokenid, Sha256Hash branchAnchor)
            throws BlockStoreException {
        return OrderRecordDerivation.canonicalToken(store, tokenid, branchAnchor);
    }

    /** The canonical row among {@code rows}, or null when there are none. */
    public static Token of(List<Token> rows) {
        return OrderRecordDerivation.canonicalToken(rows);
    }
}
