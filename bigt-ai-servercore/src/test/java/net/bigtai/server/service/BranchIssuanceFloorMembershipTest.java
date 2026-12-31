package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateRows;
import net.bigtai.state.StateTree;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapshotStateRowSource;
import net.bigtai.store.VerifiedFloorFixture;

/**
 * C5: an imported node must not decide an issuance from its node-local index on
 * a windowed/imported fold. The issuer must be an authenticated floor
 * membership token row; missing or mismatched membership defers.
 */
class BranchIssuanceFloorMembershipTest {

    private static final long SLOTS = 8L;
    private static final long CL = 10_000L;
    private static final long TIP = 10_240L;

    private static NetworkParameters params() {
        TestParams p = new TestParams();
        p.setSlotsPerEpoch(SLOTS);
        return p;
    }

    private static Sha256Hash beacon(long cl) {
        return Sha256Hash.of(ByteBuffer.allocate(8).putLong(cl).array());
    }

    private static String fact(long cl) {
        return "C|1\nR|" + cl + "|" + (cl % SLOTS == 0 ? '1' : '0') + "|" + beacon(cl - 1) + "\n";
    }

    private static VerifiedFloorFixture fixture(List<StateTree.Leaf> tokenLeaves) throws Exception {
        Map<String, List<StateTree.Leaf>> extra = new LinkedHashMap<>();
        if (tokenLeaves != null && !tokenLeaves.isEmpty()) {
            extra.put("token", tokenLeaves);
        }
        VerifiedFloorFixture f = new VerifiedFloorFixture(params(), CL, CL / SLOTS, CL * SLOTS, 0L,
                beacon(CL), SnapshotFloor.FLOOR_SOURCE_SNAPSHOT,
                List.of(new FloorTerminator.BeaconRow(beacon(CL).getBytes(), CL, CL / SLOTS, true)),
                List.of(), List.of(), extra).seed();
        for (long cl = CL + 1; cl <= TIP; cl++) {
            f.pos.put(BranchFacts.SERVICE + "/" + BranchFacts.key(beacon(cl)),
                    fact(cl).getBytes(StandardCharsets.UTF_8));
        }
        return f;
    }

    private static List<Object> tokenValues(String tokenid, long tokenindex) {
        ArrayList<Object> values = new ArrayList<>(
                Collections.nCopies(VerifiedFloorFixture.TOKEN_INCLUDED_COLUMNS.size(), null));
        values.set(0, tokenid);
        values.set(1, tokenindex);
        values.set(6, 0L);
        values.set(7, net.bigtai.core.TokenType.token.ordinal());
        values.set(10, false);
        values.set(16, "");
        return values;
    }

    private static StateTree.Leaf tokenLeaf(Sha256Hash issuer, String tokenid, long tokenindex) {
        return StateRows.rowLeaf("tokens", VerifiedFloorFixture.TOKEN_KEY_COLUMNS,
                List.of((Object) issuer.getBytes()), VerifiedFloorFixture.TOKEN_INCLUDED_COLUMNS,
                tokenValues(tokenid, tokenindex));
    }

    private static void seedTokenRow(VerifiedFloorFixture f, Sha256Hash issuer, String tokenid,
            long tokenindex) {
        f.putTokenRow(issuer, tokenValues(tokenid, tokenindex));
    }

    private static BlockStoreInterface storeWithLocalIssuer(VerifiedFloorFixture f,
            Sha256Hash issuer) throws Exception {
        BlockStoreInterface store = f.store();
        BlockWrap wrap = mock(BlockWrap.class);
        when(wrap.getBlockHash()).thenReturn(issuer);
        when(store.getTokenIssuingConfirmedBlock("tok", 0L)).thenReturn(wrap);
        return store;
    }

    private static Block candidate(Sha256Hash candidateHash, Sha256Hash anchor) {
        Block candidate = mock(Block.class);
        when(candidate.getHash()).thenReturn(candidateHash);
        when(candidate.getPrevBlockHash()).thenReturn(anchor);
        return candidate;
    }

    private static Sha256Hash resolveOnImportedWindow(Block candidate,
            BranchIssuance.Identity identity, BlockStoreInterface store) throws Exception {
        AncestryFold window = AncestryFold.walkFromVerifiedFloor(beacon(TIP), TIP, store,
                params(), 0L);
        assertEquals(CL - net.bigtai.state.SnapshotConstants.wConfirmed(SLOTS), window.historyStart(),
                "precondition: the snapshot-root fold is windowed");
        return BranchIssuance.resolveIssuer(candidate.getHash(), identity, beacon(TIP), window,
                store);
    }

    @Test
    void localSiblingIssuerAbsentFromFloorMembershipDefers() throws Exception {
        Sha256Hash issuer = Sha256Hash.of("losing-sibling".getBytes(StandardCharsets.UTF_8));
        VerifiedFloorFixture f = fixture(List.of());
        BlockStoreInterface store = storeWithLocalIssuer(f, issuer);
        Block candidate = candidate(Sha256Hash.of("candidate".getBytes(StandardCharsets.UTF_8)),
                beacon(TIP));
        assertThrows(TransientCheckException.class,
                () -> resolveOnImportedWindow(candidate,
                        BranchIssuance.Identity.forToken("tok", 0L), store));
    }

    @Test
    void authenticatedFloorMemberIssuerIsAcceptedWithOrWithoutLocalBlock() throws Exception {
        Sha256Hash issuer = Sha256Hash.of("floor-member".getBytes(StandardCharsets.UTF_8));
        VerifiedFloorFixture f = fixture(List.of(tokenLeaf(issuer, "tok", 0L)));
        seedTokenRow(f, issuer, "tok", 0L);
        BlockStoreInterface store = storeWithLocalIssuer(f, issuer);
        Block candidate = candidate(Sha256Hash.of("candidate".getBytes(StandardCharsets.UTF_8)),
                beacon(TIP));
        assertEquals(issuer, resolveOnImportedWindow(candidate,
                BranchIssuance.Identity.forToken("tok", 0L), store));

        // A late replay can store the issuer block row after import; membership
        // must still decide identically instead of falling through to null.
        Block present = mock(Block.class);
        when(store.get(issuer)).thenReturn(present);
        assertEquals(issuer, resolveOnImportedWindow(candidate,
                BranchIssuance.Identity.forToken("tok", 0L), store),
                "presence of the issuer block row must not change the imported verdict");
    }

    @Test
    void missingLocalIssuerIndexResolvesFromFloorMembership() throws Exception {
        Sha256Hash issuer = Sha256Hash.of("floor-member-no-index".getBytes(StandardCharsets.UTF_8));
        VerifiedFloorFixture f = fixture(List.of(tokenLeaf(issuer, "tok", 0L)));
        seedTokenRow(f, issuer, "tok", 0L);
        BlockStoreInterface store = f.store();
        Block candidate = candidate(Sha256Hash.of("candidate".getBytes(StandardCharsets.UTF_8)),
                beacon(TIP));
        assertEquals(issuer, resolveOnImportedWindow(candidate,
                BranchIssuance.Identity.forToken("tok", 0L), store),
                "a missing node-local index row must still resolve the authenticated floor issuer");
    }

    @Test
    void missingLocalIndexWithNoMatchingFloorTokenIsAllowed() throws Exception {
        Sha256Hash other = Sha256Hash.of("other-floor-token".getBytes(StandardCharsets.UTF_8));
        VerifiedFloorFixture f = fixture(List.of(tokenLeaf(other, "other", 0L)));
        seedTokenRow(f, other, "other", 0L);
        BlockStoreInterface store = f.store();
        Block candidate = candidate(Sha256Hash.of("candidate".getBytes(StandardCharsets.UTF_8)),
                beacon(TIP));
        assertNull(resolveOnImportedWindow(candidate,
                BranchIssuance.Identity.forToken("tok", 0L), store),
                "a proven absent floor identity allows the first post-import issuance");
    }

    @Test
    void unreadableFloorTokenRowDefersInsteadOfAllowingDuplicate() throws Exception {
        Sha256Hash unknown = Sha256Hash.of("unknown-floor-token".getBytes(StandardCharsets.UTF_8));
        VerifiedFloorFixture f = fixture(List.of(tokenLeaf(unknown, "tok", 0L)));
        BlockStoreInterface store = f.store();
        Block candidate = candidate(Sha256Hash.of("candidate".getBytes(StandardCharsets.UTF_8)),
                beacon(TIP));
        assertThrows(TransientCheckException.class,
                () -> resolveOnImportedWindow(candidate,
                        BranchIssuance.Identity.forToken("tok", 0L), store));
    }

    @Test
    void mismatchedLocalTokenRowDefers() throws Exception {
        Sha256Hash issuer = Sha256Hash.of("mismatched".getBytes(StandardCharsets.UTF_8));
        VerifiedFloorFixture f = fixture(List.of(tokenLeaf(issuer, "tok", 0L)));
        seedTokenRow(f, issuer, "other-token", 0L);
        BlockStoreInterface store = storeWithLocalIssuer(f, issuer);
        Block candidate = candidate(Sha256Hash.of("candidate".getBytes(StandardCharsets.UTF_8)),
                beacon(TIP));
        assertThrows(TransientCheckException.class,
                () -> resolveOnImportedWindow(candidate,
                        BranchIssuance.Identity.forToken("tok", 0L), store));
    }

    @Test
    void publicImportedIssuanceDefersUntilLiveHistoryIsApproved() throws Exception {
        Sha256Hash issuer = Sha256Hash.of("floor-member".getBytes(StandardCharsets.UTF_8));
        VerifiedFloorFixture f = fixture(List.of(tokenLeaf(issuer, "tok", 0L)));
        seedTokenRow(f, issuer, "tok", 0L);
        BlockStoreInterface store = storeWithLocalIssuer(f, issuer);
        Block candidate = candidate(Sha256Hash.of("candidate".getBytes(StandardCharsets.UTF_8)),
                beacon(TIP));
        assertThrows(TransientCheckException.class,
                () -> BranchIssuance.confirmedIssuer(candidate,
                        BranchIssuance.Identity.forToken("tok", 0L), store),
                "the live walk must defer on an imported floor while C1/I3 is open");
    }

    @Test
    void missingLocalIndexWithMismatchedFloorMemberDefers() throws Exception {
        Sha256Hash issuer = Sha256Hash.of("floor-member-mismatch".getBytes(StandardCharsets.UTF_8));
        VerifiedFloorFixture f = fixture(List.of(tokenLeaf(issuer, "tok", 0L)));
        // The local canonical row no longer hashes to the authenticated floor leaf.
        seedTokenRow(f, issuer, "tampered", 0L);
        BlockStoreInterface store = f.store();
        Block candidate = candidate(Sha256Hash.of("candidate".getBytes(StandardCharsets.UTF_8)),
                beacon(TIP));
        assertThrows(TransientCheckException.class,
                () -> resolveOnImportedWindow(candidate,
                        BranchIssuance.Identity.forToken("tok", 0L), store));
    }

    @Test
    void missingLocalIndexWithUnreadableFloorMemberDefers() throws Exception {
        Sha256Hash issuer = Sha256Hash.of("floor-member-unreadable".getBytes(StandardCharsets.UTF_8));
        VerifiedFloorFixture f = fixture(List.of(tokenLeaf(issuer, "tok", 0L)));
        seedTokenRow(f, issuer, "tok", 0L);
        BlockStoreInterface store = f.store();
        org.mockito.Mockito.doThrow(new SnapshotStateRowSource.RowSourceException("boom"))
                .when((SnapshotStateRowSource) store).readTable(org.mockito.ArgumentMatchers.eq("tokens"),
                        org.mockito.ArgumentMatchers.any(SnapshotStateRowSource.RowFilter.class));
        Block candidate = candidate(Sha256Hash.of("candidate".getBytes(StandardCharsets.UTF_8)),
                beacon(TIP));
        assertThrows(TransientCheckException.class,
                () -> resolveOnImportedWindow(candidate,
                        BranchIssuance.Identity.forToken("tok", 0L), store));
    }

    @Test
    void floorImageValueHashMismatchDefers() throws Exception {
        Sha256Hash issuer = Sha256Hash.of("floor-image-mismatch".getBytes(StandardCharsets.UTF_8));
        VerifiedFloorFixture f = fixture(List.of(tokenLeaf(issuer, "other", 0L)));
        seedTokenRow(f, issuer, "tok", 0L);
        BlockStoreInterface store = storeWithLocalIssuer(f, issuer);
        Block candidate = candidate(Sha256Hash.of("candidate".getBytes(StandardCharsets.UTF_8)),
                beacon(TIP));
        assertThrows(TransientCheckException.class,
                () -> resolveOnImportedWindow(candidate,
                        BranchIssuance.Identity.forToken("tok", 0L), store),
                "a local row that matches identity but not the authenticated leaf value must defer");
    }

    @Test
    void siblingNotMemberFallsThroughToAuthenticatedFloorScan() throws Exception {
        Sha256Hash member = Sha256Hash.of("floor-member".getBytes(StandardCharsets.UTF_8));
        Sha256Hash sibling = Sha256Hash.of("losing-sibling".getBytes(StandardCharsets.UTF_8));
        VerifiedFloorFixture f = fixture(List.of(tokenLeaf(member, "tok", 0L)));
        seedTokenRow(f, member, "tok", 0L);
        String identity = "T|" + Base64.getEncoder().encodeToString(
                "tok".getBytes(StandardCharsets.UTF_8)) + "|0|"
                + Base64.getEncoder().encodeToString(new byte[0]) + "|"
                + Base64.getEncoder().encodeToString(new byte[0]);
        String indexPrefix = "tx_" + Sha256Hash.of(identity.getBytes(StandardCharsets.UTF_8)) + "_";
        f.pos.put(BranchFacts.SERVICE + "/" + indexPrefix
                        + net.bigtai.core.Utils.HEX.encode(sibling.getBytes()),
                sibling.getBytes());
        f.pos.put(BranchFacts.SERVICE + "/ti_"
                        + net.bigtai.core.Utils.HEX.encode(sibling.getBytes()),
                ("F2|" + Base64.getEncoder().encodeToString(
                        "tok".getBytes(StandardCharsets.UTF_8)) + "|0|0|"
                        + Base64.getEncoder().encodeToString(new byte[0]) + "|"
                        + Base64.getEncoder().encodeToString(new byte[0]))
                        .getBytes(StandardCharsets.UTF_8));
        BlockStoreInterface store = f.store();
        Block candidate = candidate(Sha256Hash.of("candidate".getBytes(StandardCharsets.UTF_8)),
                beacon(TIP));
        assertEquals(member, resolveOnImportedWindow(candidate,
                BranchIssuance.Identity.forToken("tok", 0L), store),
                "a non-member sibling candidate must fall through to the authenticated floor scan");
    }
}
