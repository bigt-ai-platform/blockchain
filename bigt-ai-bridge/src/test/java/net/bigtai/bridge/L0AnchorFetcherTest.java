package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import com.sun.net.httpserver.HttpServer;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.ReqCmd;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.utils.Json;

/**
 * R2 (2026-12-25 review): merged L0 anchor rows are endpoint-order independent;
 * exact duplicates collapse and conflicting copies (same block hash, different
 * confirmed claim) are both retained for per-row verification.
 */
class L0AnchorFetcherTest {

    private static AnchorRecord record(Sha256Hash block, int height, boolean confirmed) {
        return new AnchorRecord("L0", Sha256Hash.of(("head-" + height).getBytes()), height,
                Sha256Hash.of(("root-" + height).getBytes()), "sig", block, confirmed);
    }

    @Test
    void mergedRowsAreOrderIndependentAndKeepConflictingCopies() {
        Sha256Hash block = Sha256Hash.of("block-1".getBytes());
        AnchorRecord unconfirmed = record(block, 1, false);
        AnchorRecord confirmed = record(block, 1, true);

        List<AnchorRecord> forward = L0AnchorFetcher.mergeRows(List.of(unconfirmed, confirmed));
        List<AnchorRecord> reversed = L0AnchorFetcher.mergeRows(List.of(confirmed, unconfirmed));

        assertEquals(2, forward.size(), "conflicting confirmed claims must both be retained");
        assertEquals(2, reversed.size());
        assertTrue(forward.get(0).isConfirmed(),
                "confirmed copy sorts before the unconfirmed copy regardless of endpoint order");
        assertEquals(forward.get(0).isConfirmed(), reversed.get(0).isConfirmed());
        assertEquals(forward.get(1).isConfirmed(), reversed.get(1).isConfirmed());
        assertEquals(forward.get(0).getBlockHash(), reversed.get(0).getBlockHash());
    }

    @Test
    void exactDuplicateRowsFromTwoEndpointsCollapse() {
        Sha256Hash block = Sha256Hash.of("block-2".getBytes());
        List<AnchorRecord> merged = L0AnchorFetcher.mergeRows(List.of(
                record(block, 2, true), record(block, 2, true)));
        assertEquals(1, merged.size(),
                "identical rows returned by two endpoints are one anchor record");
    }

    private static HttpServer serveRows(List<AnchorRecord> rows) throws Exception {
        byte[] body = Json.jsonmapper().writeValueAsBytes(rows);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/" + ReqCmd.getAnchors.name(), exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static String base(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void emptyFirstEndpointCannotHideTheHonestAnchorInEitherOrder() throws Exception {
        AnchorRecord honestRecord = record(Sha256Hash.of("honest-block".getBytes()), 7, true);
        HttpServer empty = serveRows(List.of());
        HttpServer honest = serveRows(List.of(honestRecord));
        try {
            for (List<String> urls : List.of(
                    List.of(base(empty), base(honest)),
                    List.of(base(honest), base(empty)))) {
                List<AnchorRecord> rows = L0AnchorFetcher.fetchAllPages(urls, "L0", 0L,
                        Json.jsonmapper());
                assertEquals(1, rows.size(),
                        "R2: a lying empty endpoint must not hide the honest row (order "
                                + urls + ")");
                assertEquals(honestRecord.getBlockHash(), rows.get(0).getBlockHash());
            }
        } finally {
            empty.stop(0);
            honest.stop(0);
        }
    }

    @Test
    void falseConfirmedClaimAndHonestRowAreBothRetained() throws Exception {
        Sha256Hash block = Sha256Hash.of("conflicting-claim-block".getBytes());
        AnchorRecord falseConfirmed = record(block, 9, true);
        AnchorRecord honest = record(block, 9, false);
        HttpServer lying = serveRows(List.of(falseConfirmed));
        HttpServer real = serveRows(List.of(honest));
        try {
            for (List<String> urls : List.of(
                    List.of(base(lying), base(real)),
                    List.of(base(real), base(lying)))) {
                List<AnchorRecord> rows = L0AnchorFetcher.fetchAllPages(urls, "L0", 0L,
                        Json.jsonmapper());
                assertEquals(2, rows.size(),
                        "R2: conflicting confirmed/unconfirmed copies must both survive for verification");
                assertTrue(rows.stream().anyMatch(AnchorRecord::isConfirmed));
                assertTrue(rows.stream().anyMatch(row -> !row.isConfirmed()));
            }
        } finally {
            lying.stop(0);
            real.stop(0);
        }
    }

    @Test
    void oversizedReplyPageIsRejectedInsteadOfMaterializedAsEvidence() throws Exception {
        List<AnchorRecord> flood = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            flood.add(record(Sha256Hash.of(("flood-" + i).getBytes()), i, true));
        }
        HttpServer server = serveRows(flood);
        try {
            List<AnchorRecord> rows = L0AnchorFetcher.fetchAllPages(List.of(base(server)), "L0",
                    0L, Json.jsonmapper());
            assertEquals(0, rows.size(),
                    "a reply larger than the requested page limit is ignored");
        } finally {
            server.stop(0);
        }
    }
    @Test
    void slowFirstEndpointDoesNotStarveTheHonestSecondEndpoint() throws Exception {
        String chainId = "L0";
        AtomicInteger slowRequests = new AtomicInteger();
        AtomicInteger honestRequests = new AtomicInteger();
        HttpServer slow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slow.createContext("/" + ReqCmd.getAnchors.name(), exchange -> {
            exchange.getRequestBody().readAllBytes();
            int page = slowRequests.incrementAndGet();
            try {
                Thread.sleep(1_600L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            List<AnchorRecord> rows = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                Sha256Hash blockHash = Sha256Hash.of(
                        ("slow-" + page + "-" + i).getBytes());
                rows.add(new AnchorRecord(chainId, Sha256Hash.of(("head-" + i).getBytes()),
                        7L, Sha256Hash.of(("root-" + i).getBytes()), "sig", blockHash, false));
            }
            byte[] body = Json.jsonmapper().writeValueAsBytes(rows);
            try {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Exception ignored) {
                // client moved on when its per-endpoint budget expired
            } finally {
                exchange.close();
            }
        });
        slow.start();
        Sha256Hash honestHash = Sha256Hash.of("honest-second-endpoint".getBytes());
        AnchorRecord honestRow = new AnchorRecord(chainId,
                Sha256Hash.of("honest-head".getBytes()), 8L,
                Sha256Hash.of("honest-root".getBytes()), "sig", honestHash, true);
        HttpServer honest = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        honest.createContext("/" + ReqCmd.getAnchors.name(), exchange -> {
            exchange.getRequestBody().readAllBytes();
            honestRequests.incrementAndGet();
            byte[] body = Json.jsonmapper().writeValueAsBytes(List.of(honestRow));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        honest.start();
        try {
            L0AnchorFetcher.FetchResult result = L0AnchorFetcher.fetchAllPagesWithStatus(
                    List.of(base(slow), base(honest)), chainId, 0L, Json.jsonmapper());

            assertTrue(honestRequests.get() >= 1,
                    "the honest endpoint must still be queried after the slow first endpoint");
            assertTrue(result.getRows().stream()
                            .anyMatch(row -> honestHash.equals(row.getBlockHash())),
                    "the honest row must survive the slow first endpoint");
            assertEquals(Boolean.FALSE, result.getEndpointComplete().get(base(slow)),
                    "the slow endpoint's truncated scan must be reported incomplete");
            assertEquals(Boolean.TRUE, result.getEndpointComplete().get(base(honest)));
        } finally {
            slow.stop(0);
            honest.stop(0);
        }
    }

}
