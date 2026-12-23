package net.bigtai.l1.order.token;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;

/**
 * H-B: two nodes must read the same token row whatever order the database
 * returns them in. The node-local {@code isConfirmed} flag must not affect
 * the choice, because two nodes can disagree on it.
 */
class CanonicalTokenTest {

    private static Token row(String name, long index, boolean confirmed, int decimals) {
        Token t = new Token();
        t.setBlockHash(Sha256Hash.of(name.getBytes(StandardCharsets.UTF_8)));
        t.setTokenindex(index);
        t.setConfirmed(confirmed);
        t.setDecimals(decimals);
        return t;
    }

    @Test
    void theLocalConfirmedFlagDoesNotAffectTheChoice() {
        Token conflicting = row("conflicting-issuance", 0, false, 8);
        Token confirmed = row("confirmed-issuance", 0, true, 2);
        Token reissue = row("reissue", 1, true, 2);
        Token expectedFirstIndex = conflicting.getBlockHash().toString()
                .compareTo(confirmed.getBlockHash().toString()) < 0 ? conflicting : confirmed;
        List<Token> rows = new ArrayList<>(List.of(conflicting, reissue, confirmed));
        for (int i = 0; i < rows.size(); i++) {
            Collections.rotate(rows, 1);
            assertEquals(expectedFirstIndex, CanonicalToken.of(rows));
            Collections.reverse(rows);
            assertEquals(expectedFirstIndex, CanonicalToken.of(rows));
        }
        // Flipping the node-local flags must not change the selected row.
        conflicting.setConfirmed(true);
        confirmed.setConfirmed(false);
        assertEquals(expectedFirstIndex, CanonicalToken.of(rows));
        if (!expectedFirstIndex.getBlockHash().equals(conflicting.getBlockHash())) {
            // (sanity: the expected row is one of the two; flipping both flags still selects it)
            assertEquals(expectedFirstIndex, CanonicalToken.of(List.of(confirmed, reissue, conflicting)));
        }
    }

    @Test
    void unconfirmedConflictsBreakOnTheLowerBlockHash() {
        Token a = row("issuance-a", 0, false, 8);
        Token b = row("issuance-b", 0, false, 2);
        Token expected = a.getBlockHash().toString().compareTo(b.getBlockHash().toString()) < 0 ? a : b;
        assertEquals(expected, CanonicalToken.of(List.of(a, b)));
        assertEquals(expected, CanonicalToken.of(List.of(b, a)));
    }

    @Test
    void anUnknownTokenHasNoRow() {
        assertNull(CanonicalToken.of(List.of()));
        assertNull(CanonicalToken.of((List<Token>) null));
    }
}
