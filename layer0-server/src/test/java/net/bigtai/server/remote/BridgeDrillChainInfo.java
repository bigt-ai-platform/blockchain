package net.bigtai.server.remote;

import java.util.Map;

import net.bigtai.params.ReqCmd;
import net.bigtai.response.GetTXRewardResponse;
import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;

/**
 * Chain finality and confirmed reward-chain tip read from the shared
 * {@code getChainNumber} dispatcher command.
 *
 * <p>Both L0 and L1 serve this command through
 * {@code BaseDispatcherController}; L1 does not implement the L0-only
 * {@code getOptimisticFinality} diagnostic and rejects it with error code 100.
 * The response omits {@code finalizedEpoch} only when a node cannot report a
 * Casper checkpoint; callers must fail closed instead of silently treating
 * that as epoch 0.</p>
 */
final class BridgeDrillChainInfo {

    record Snapshot(long finalizedEpoch, long confirmedChainLength) {
    }

    private BridgeDrillChainInfo() {
    }

    static Snapshot fetch(String baseUrl) throws Exception {
        byte[] raw = OkHttp3Util.post(baseUrl + ReqCmd.getChainNumber.name(),
                Json.jsonmapper().writeValueAsBytes(Map.of()));
        return parse(raw);
    }

    static Snapshot parse(byte[] raw) throws Exception {
        if (raw == null || raw.length == 0) {
            throw new IllegalStateException(
                    "getChainNumber returned an empty response; cannot read finalizedEpoch");
        }
        GetTXRewardResponse response =
                Json.jsonmapper().readValue(raw, GetTXRewardResponse.class);
        if (response == null) {
            throw new IllegalStateException(
                    "getChainNumber returned no response object; cannot read finalizedEpoch");
        }
        if (response.getErrorcode() != null && response.getErrorcode() > 0) {
            throw new IllegalStateException("getChainNumber failed with error code "
                    + response.getErrorcode() + ": " + response.getMessage());
        }
        Long finalizedEpoch = response.getFinalizedEpoch();
        if (finalizedEpoch == null) {
            throw new IllegalStateException(
                    "getChainNumber response has no finalizedEpoch; refusing to treat "
                            + "missing finality as epoch 0");
        }
        if (response.getTxReward() == null) {
            throw new IllegalStateException(
                    "getChainNumber response has no txReward; cannot read the confirmed "
                            + "reward-chain length");
        }
        long confirmedChainLength = response.getTxReward().getChainLength();
        if (confirmedChainLength < 0) {
            throw new IllegalStateException(
                    "getChainNumber response has a negative confirmed chainLength: "
                            + confirmedChainLength);
        }
        return new Snapshot(finalizedEpoch, confirmedChainLength);
    }
}
