package net.bigtai.l1.order.token;

import java.util.List;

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
 * a market with different rows. The ordering is by token index and then block
 * hash only: the row's {@code isConfirmed} column is node-local and must never
 * decide a consensus read.</p>
 */
public final class CanonicalToken {

    private CanonicalToken() {
    }

    /** The canonical row for {@code tokenid}, or null when the token is unknown. */
    public static Token of(BlockStoreInterface store, String tokenid) throws BlockStoreException {
        return OrderRecordDerivation.canonicalToken(store, tokenid);
    }

    /** The canonical row among {@code rows}, or null when there are none. */
    public static Token of(List<Token> rows) {
        return OrderRecordDerivation.canonicalToken(rows);
    }
}
