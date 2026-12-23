package net.bigtai.l1.order.token;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.store.BlockStoreInterface;

/**
 * H-B: two nodes must read the same token row whatever order the database
 * returns them in, and an issuance that is not accepted on the branch must not
 * influence the choice even when it has a lower block hash.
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

    private static List<Sha256Hash> sortedHashes() {
        List<Sha256Hash> hashes = new ArrayList<>();
        for (String name : List.of("issuance-one", "issuance-two", "issuance-three")) {
            hashes.add(Sha256Hash.of(name.getBytes(StandardCharsets.UTF_8)));
        }
        hashes.sort(Comparator.comparing(Sha256Hash::toString));
        return hashes;
    }

    @Test
    void unconfirmedLowerHashRowIsIgnoredByStoreLookup() throws Exception {
        List<Sha256Hash> hashes = sortedHashes();
        Token losing = row("placeholder", 0, false, 8);
        losing.setBlockHash(hashes.get(0)); // lower hash, but not branch-confirmed
        Token accepted = row("placeholder", 0, true, 2);
        accepted.setBlockHash(hashes.get(1));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("tok")).thenReturn(new ArrayList<>(List.of(losing, accepted)));
        assertEquals(accepted, CanonicalToken.of(store, "tok"));

        when(store.getTokenID("tok")).thenReturn(new ArrayList<>(List.of(accepted, losing)));
        assertEquals(accepted, CanonicalToken.of(store, "tok"));
    }

    @Test
    void selectionAmongBranchAcceptedRowsIsDeterministic() {
        List<Sha256Hash> hashes = sortedHashes();
        Token a = row("placeholder", 0, true, 8);
        a.setBlockHash(hashes.get(1));
        Token b = row("placeholder", 0, true, 2);
        b.setBlockHash(hashes.get(2));
        Token reissue = row("placeholder", 1, true, 2);
        reissue.setBlockHash(hashes.get(0));

        List<Token> rows = new ArrayList<>(List.of(a, reissue, b));
        for (int i = 0; i < rows.size(); i++) {
            Collections.rotate(rows, 1);
            assertEquals(a, CanonicalToken.of(rows));
            Collections.reverse(rows);
            assertEquals(a, CanonicalToken.of(rows));
        }
    }

    @Test
    void aSingleLegacyUnconfirmedRowStillResolves() throws Exception {
        Token only = row("legacy-token", 0, false, 6);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("tok")).thenReturn(List.of(only));
        assertEquals(only, CanonicalToken.of(store, "tok"));
    }

    @Test
    void multipleUnconfirmedRowsWithoutBranchContextFailClosed() throws Exception {
        Token a = row("issuance-a", 0, false, 8);
        Token b = row("issuance-b", 0, false, 2);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTokenID("tok")).thenReturn(List.of(a, b));
        assertNull(CanonicalToken.of(store, "tok"),
                "without branch data, choosing between unconfirmed rows would read the raw local table");
    }

    @Test
    void anUnknownTokenHasNoRow() {
        assertNull(CanonicalToken.of(List.of()));
        assertNull(CanonicalToken.of((List<Token>) null));
    }
}
