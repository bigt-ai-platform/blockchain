package net.bigtai.l1.order.token;

import java.util.Comparator;
import java.util.List;

import net.bigtai.core.Token;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.store.BlockStoreInterface;

/**
 * Deterministic choice of the token row a consensus rule reads.
 *
 * <p>{@code getTokenID(id)} returns every row for a token id, in no defined
 * order, and including conflicting issuances of the same token index and
 * every reissue. Reading {@code get(0)} let two nodes price an order or settle
 * a market with different rows. Conflict resolution confirms at most one
 * issuance per token index, so the confirmed row with the lowest token index
 * is chain-derived. Before anything is confirmed the lowest index, then the
 * lowest block hash, is at least independent of database row order.</p>
 */
public final class CanonicalToken {

    private static final Comparator<Token> ORDER = Comparator
            .comparing((Token t) -> !t.isConfirmed())
            .thenComparingLong(Token::getTokenindex)
            .thenComparing(t -> t.getBlockHash() == null ? "" : t.getBlockHash().toString());

    private CanonicalToken() {
    }

    /** The canonical row for {@code tokenid}, or null when the token is unknown. */
    public static Token of(BlockStoreInterface store, String tokenid) throws BlockStoreException {
        if (store == null || tokenid == null) {
            return null;
        }
        return of(store.getTokenID(tokenid));
    }

    /** The canonical row among {@code rows}, or null when there are none. */
    public static Token of(List<Token> rows) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        return rows.stream().min(ORDER).orElse(null);
    }
}
