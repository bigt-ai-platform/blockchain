package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * Item 1 (2026-12-26 review): a vault release confirms its burn anchor from the
 * branch outcome summary, not by walking every beacon body. Store reads must
 * therefore be constant whether the branch has 100 or 10,000 beacons.
 */
class ReferenceSummaryConstantReadsTest {

    private static int readsForBranch(int beaconCount) throws Exception {
        Sha256Hash tip = Sha256Hash.of(("tip-" + beaconCount).getBytes());
        Sha256Hash anchor = Sha256Hash.of(("anchor-" + beaconCount).getBytes());
        String key = "crosstangle-anchor-burn:ordermatch:aa:0:1000:token:recipient";
        String keyHash = Sha256Hash.of(key.getBytes(StandardCharsets.UTF_8)).toString();
        byte[] summary = ReferenceVerdicts.frameSummary(
                "B|1\nW|" + keyHash + "|" + anchor + "\nA|" + anchor + "\n");
        String summaryPosKey = ReferenceVerdicts.OUTCOME_SERVICE + "\u0000sum|"
                + Utils.HEX.encode(tip.getBytes());
        AtomicInteger reads = new AtomicInteger();
        TestParams params = new TestParams();
        BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                ReferenceSummaryConstantReadsTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getPosState".equals(name)) {
                        reads.incrementAndGet();
                        String posKey = args[0] + "\u0000" + args[1];
                        return summaryPosKey.equals(posKey) ? summary : null;
                    }
                    if ("get".equals(name) || "getBlockWrap".equals(name)) {
                        // Any ancestry walk would read beacon bodies here.
                        reads.incrementAndGet();
                        return null;
                    }
                    if ("getPosStateByServicePrefix".equals(name)
                            || "getPosStateKeysByServicePrefix".equals(name)) {
                        reads.incrementAndGet();
                        return java.util.Collections.emptyMap();
                    }
                    if ("getParams".equals(name)) {
                        return params;
                    }
                    if ("getRewardChainLength".equals(name)) {
                        return (long) beaconCount;
                    }
                    if ("getRewardConfirmed".equals(name)) {
                        return true;
                    }
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return -1L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    return null;
                });
        ReferenceVerdicts.BranchRecorded recorded =
                ReferenceVerdicts.recordedOnBranch(store, tip);
        assertTrue(recorded.isAccepted(anchor),
                "the summary direct read must expose the accepted anchor");
        assertEquals(anchor, ReferenceVerdicts.branchConflictWinner(store, tip, key),
                "the conflict winner comes from the same summary");
        return reads.get();
    }

    @Test
    void storeReadsAreConstantBetweenHundredAndTenThousandBeacons() throws Exception {
        int reads100 = readsForBranch(100);
        int reads10000 = readsForBranch(10_000);
        assertEquals(reads100, reads10000,
                "store reads must not grow with the number of beacons (100 vs 10,000)");
        assertTrue(reads100 <= 8, "the summary path is a bounded number of reads: " + reads100);
    }
}
