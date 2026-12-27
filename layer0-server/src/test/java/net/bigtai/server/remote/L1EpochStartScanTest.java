package net.bigtai.server.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.TXReward;
import net.bigtai.params.TestParams;
import net.bigtai.response.GetTXRewardListResponse;
import net.bigtai.utils.Json;

/**
 * The drill must locate a confirmed L1 epoch-start beacon after the baseline
 * chainlength by paging the confirmed reward chain, not by trusting a single
 * page or a stale epoch-boundary checkpoint.
 */
class L1EpochStartScanTest {

    private static final long SLOTS_PER_EPOCH = 32L;

    @Test
    void rewardListJsonRoundTripsBlockHash() throws Exception {
        Sha256Hash hash = Sha256Hash.of("reward-row-hash".getBytes());
        TXReward row = new TXReward(hash, true, false,
                Sha256Hash.of("reward-row-prev".getBytes()), null, 77L);
        GetTXRewardListResponse encoded =
                GetTXRewardListResponse.create(List.of(row));
        byte[] json = Json.jsonmapper().writeValueAsBytes(encoded);
        GetTXRewardListResponse decoded =
                Json.jsonmapper().readValue(json, GetTXRewardListResponse.class);
        assertNotNull(decoded.getTxReward());
        assertEquals(1, decoded.getTxReward().size());
        assertEquals(77L, decoded.getTxReward().get(0).getChainLength());
        assertNotNull(decoded.getTxReward().get(0).getBlockHash(),
                "the drill scans reward rows by blockHash: " + new String(json));
        assertEquals(hash, decoded.getTxReward().get(0).getBlockHash());
    }

    @Test
    void findsTheLatestEpochStartBeaconAfterTheBaselineChainlength() throws Exception {
        TestParams params = new TestParams();
        List<TXReward> rows = new ArrayList<>();
        Map<String, Block> blocksByHash = new HashMap<>();
        String floorBlockHash = null;
        for (long chainLength = 0; chainLength <= 999; chainLength++) {
            Sha256Hash hash;
            if (chainLength >= 995 && chainLength <= 999) {
                long slot = chainLength == 997 ? 64L
                        : chainLength == 999 ? 96L
                        : chainLength == 996 ? 65L
                        : chainLength == 998 ? 66L : 64L;
                Block beacon = beacon(params, chainLength, slot, "cl-" + chainLength);
                hash = beacon.getHash();
                blocksByHash.put(hash.toString(), beacon);
                if (chainLength == 995) {
                    floorBlockHash = hash.toString();
                }
            } else {
                hash = Sha256Hash.of(("dummy-" + chainLength).getBytes());
            }
            rows.add(new TXReward(hash, true, false,
                    Sha256Hash.of(("prev-" + chainLength).getBytes()), null, chainLength));
        }
        AtomicInteger rewardRequests = new AtomicInteger();
        List<String> blockRequests = new ArrayList<>();

        long found = L1EpochStartScan.latestConfirmedEpochStartAfter(995L, 1000L,
                SLOTS_PER_EPOCH,
                (offset, count) -> page(rows, offset, count, rewardRequests),
                hashes -> {
                    blockRequests.addAll(hashes);
                    List<Block> out = new ArrayList<>();
                    for (String hash : hashes) {
                        Block block = blocksByHash.get(hash);
                        if (block != null) {
                            out.add(block);
                        }
                    }
                    return out;
                });

        assertEquals(999L, found, "the newest epoch-start beacon after the baseline is 999");
        assertFalse(blockRequests.contains(floorBlockHash),
                "the row at the baseline chainlength itself is not after the baseline");
        assertTrue(rewardRequests.get() < 40,
                "the scan must binary-search the sorted reward chain, not page from zero: "
                        + rewardRequests.get() + " requests");
    }

    @Test
    void ignoresOldRowsAndNonEpochStartSlots() throws Exception {
        TestParams params = new TestParams();
        List<TXReward> rows = new ArrayList<>();
        Map<String, Block> blocksByHash = new HashMap<>();
        for (long chainLength = 0; chainLength <= 5; chainLength++) {
            Block beacon = beacon(params, chainLength, chainLength == 3 ? 64L : 65L,
                    "quiet-" + chainLength);
            Sha256Hash hash = beacon.getHash();
            blocksByHash.put(hash.toString(), beacon);
            rows.add(new TXReward(hash, true, false,
                    Sha256Hash.of(("prev-" + chainLength).getBytes()), null, chainLength));
        }

        long found = L1EpochStartScan.latestConfirmedEpochStartAfter(3L, 5L,
                SLOTS_PER_EPOCH,
                (offset, count) -> page(rows, offset, count, new AtomicInteger()),
                hashes -> {
                    List<Block> out = new ArrayList<>();
                    for (String hash : hashes) {
                        Block block = blocksByHash.get(hash);
                        if (block != null) {
                            out.add(block);
                        }
                    }
                    return out;
                });

        assertEquals(-1L, found,
                "chainlength 3 is at the baseline floor and the later slots are not epoch starts");
    }

    private static GetTXRewardListResponse page(List<TXReward> rows, int offset, int count,
            AtomicInteger requests) {
        requests.incrementAndGet();
        int from = Math.min(Math.max(0, offset), rows.size());
        int to = Math.min(rows.size(), from + Math.max(1, count));
        List<TXReward> slice = new ArrayList<>(rows.subList(from, to));
        GetTXRewardListResponse response = GetTXRewardListResponse.create(slice);
        response.setHasMore(to < rows.size());
        response.setNextOffset((long) to);
        return response;
    }

    private static Block beacon(TestParams params, long chainLength, long slot, String salt)
            throws Exception {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, chainLength);
        RewardInfo rewardInfo = new RewardInfo();
        rewardInfo.setChainlength(chainLength);
        rewardInfo.setPrevRewardHash(Sha256Hash.of(("reward-prev-" + salt).getBytes()));
        rewardInfo.setBlocks(new HashSet<>());
        net.bigtai.core.Transaction rewardTx = new net.bigtai.core.Transaction(params);
        rewardTx.setData(rewardInfo.toByteArray());
        block.addTransaction(rewardTx);
        SlotData slotData = new SlotData(slot, slot / params.getSlotsPerEpoch(), 0,
                Sha256Hash.of(("slot-parent-" + salt).getBytes()));
        // A confirmed beacon carries attester votes whose pubkeys are not in
        // this test JVM's node-local index. The scan only needs the slot and
        // must not fail on the missing index.
        byte[] unindexedPubkey = new byte[2592];
        java.util.Arrays.fill(unindexedPubkey,
                (byte) (salt.hashCode() ^ 0x5a));
        net.bigtai.core.AttestationData att = new net.bigtai.core.AttestationData();
        att.setSlot(slot);
        att.setEpoch(slot / params.getSlotsPerEpoch());
        att.setValidatorPubkey(unindexedPubkey);
        slotData.setAttestations(java.util.List.of(att));
        block.addTransaction(SlotDataCodec.toTransaction(params, slotData));
        block.invalidateTransactionHashes();
        return block;
    }
}
