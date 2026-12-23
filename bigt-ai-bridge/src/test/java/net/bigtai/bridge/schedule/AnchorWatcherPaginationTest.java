package net.bigtai.bridge.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import net.bigtai.bridge.TestBridgeStore;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.utils.Json;

/**
 * C-5 regression: L0 anchor paging must be ordered deterministically by
 * (l1Height, blockHash) and advance with a cursor, so a confirmed anchor behind
 * a full page of same-height rows is not skipped forever.
 */
class AnchorWatcherPaginationTest {

    @Test
    void confirmedAnchorAfterAFullSameHeightPageIsFetchedByTheCursor() throws Exception {
        NetworkParameters params = TestParams.get();
        String chainId = params.getChainId();
        long height = 7L;
        List<AnchorRecord> rows = new ArrayList<>();
        for (int i = 1; i <= 101; i++) {
            Sha256Hash blockHash = Sha256Hash.wrap(String.format("%064x", i));
            boolean confirmed = i == 101;
            AnchorRecord row = new AnchorRecord(chainId, Sha256Hash.of(("head-" + i).getBytes()),
                    height, Sha256Hash.of(("root-" + i).getBytes()), "sig", blockHash, confirmed);
            row.setSpvProofHex(null);
            rows.add(row);
        }
        AtomicInteger cursorRequests = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/getAnchors", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            @SuppressWarnings("unchecked")
            Map<String, Object> request = (Map<String, Object>) Json.jsonmapper().readValue(body, Map.class);
            long sinceHeight = ((Number) request.get("sinceHeight")).longValue();
            String sinceBlockHash = (String) request.get("sinceBlockHash");
            int limit = ((Number) request.get("limit")).intValue();
            if (sinceBlockHash != null) {
                cursorRequests.incrementAndGet();
            }
            List<AnchorRecord> page = new ArrayList<>();
            for (AnchorRecord row : rows) {
                if (!row.getChainId().equals(request.get("chainId"))) {
                    continue;
                }
                if (sinceBlockHash == null) {
                    if (row.getL1Height() >= sinceHeight) {
                        page.add(row);
                    }
                } else if (row.getL1Height() > sinceHeight
                        || (row.getL1Height() == sinceHeight
                                && row.getBlockHash().toString().compareTo(sinceBlockHash) > 0)) {
                    page.add(row);
                }
            }
            page.sort(Comparator.comparingLong(AnchorRecord::getL1Height)
                    .thenComparing(a -> a.getBlockHash().toString()));
            if (page.size() > limit) {
                page = new ArrayList<>(page.subList(0, limit));
            }
            byte[] response = Json.jsonmapper().writeValueAsBytes(page);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            AnchorWatcherService watcher = new AnchorWatcherService();
            set(watcher, "networkParameters", params);
            set(watcher, "jsonmapper", Json.jsonmapper());
            List<AnchorRecord> fetched = watcher.fetchAnchorsFromL0Pages(
                    List.of("http://127.0.0.1:" + server.getAddress().getPort()), height);
            assertEquals(101, fetched.size(),
                    "the cursor must continue past the first full same-height page");
            assertTrue(fetched.stream().anyMatch(AnchorRecord::isConfirmed),
                    "the confirmed post-boundary anchor must be fetched");
            assertNotNull(fetched.stream().filter(AnchorRecord::isConfirmed).findFirst().orElse(null));
            assertTrue(cursorRequests.get() >= 1, "the second page must carry a (height, hash) cursor");
        } finally {
            server.stop(0);
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = AnchorWatcherService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
