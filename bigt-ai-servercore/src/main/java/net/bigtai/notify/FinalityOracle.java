package net.bigtai.notify;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Utils;
import net.bigtai.notify.model.FinalizedCheckpoint;

/**
 * Reads the chain's own Casper finalized checkpoint without booting the
 * consensus stack.
 *
 * <p>The source is exactly the data {@code CasperService.restoreState()} reads:
 * {@code pos_state} rows {@code service='casper', key='ckpt_<epoch>'} with value
 * {@code "<blockHash>,<justified>,<finalized>"}. The checkpoint's reward
 * chainlength comes from {@code txreward} (with a {@code blocks} fallback),
 * mirroring {@code BridgeService.isAnchorFinalized(...)}.
 *
 * <p>Fail-closed: any read error or missing checkpoint returns {@code null}, and
 * the scanner simply does nothing until finality is observable. That is the
 * correct behaviour for a payment notifier: never notify early.
 */
public class FinalityOracle {

    private static final Logger log = LoggerFactory.getLogger(FinalityOracle.class);

    private final DataSource dataSource;
    private final long cacheMs;

    private volatile FinalizedCheckpoint cached;
    private volatile long lastQueryAt;
    private volatile boolean missingWarned;
    private volatile long lastErrorLogAt;

    public FinalityOracle(DataSource dataSource, long cacheMs) {
        this.dataSource = dataSource;
        this.cacheMs = Math.max(250, cacheMs);
    }

    public FinalizedCheckpoint current() {
        long now = System.currentTimeMillis();
        if (now - lastQueryAt < cacheMs) {
            return cached;
        }
        synchronized (this) {
            if (now - lastQueryAt < cacheMs) {
                return cached;
            }
            cached = load();
            lastQueryAt = now;
            return cached;
        }
    }

    private FinalizedCheckpoint load() {
        String bestHash = null;
        long bestEpoch = -1;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT \"key\", \"value\" FROM pos_state "
                                + "WHERE service = 'casper' AND \"key\" LIKE 'ckpt_%'");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String key = rs.getString(1);
                if (key == null || !key.startsWith("ckpt_")) {
                    continue;
                }
                long epoch;
                try {
                    epoch = Long.parseLong(key.substring(5));
                } catch (NumberFormatException e) {
                    continue;
                }
                byte[] raw = rs.getBytes(2);
                if (raw == null) {
                    continue;
                }
                String[] parts = new String(raw, StandardCharsets.UTF_8).split(",");
                if (parts.length < 3 || !Boolean.parseBoolean(parts[2])) {
                    continue;
                }
                if (epoch > bestEpoch && parts[0] != null && !parts[0].isBlank()) {
                    bestEpoch = epoch;
                    bestHash = parts[0].trim();
                }
            }
        } catch (SQLException e) {
            logReadError("pos_state", e);
            return null;
        }
        if (bestHash == null) {
            if (!missingWarned) {
                missingWarned = true;
                log.info("notifier waiting for the first finalized Casper checkpoint");
            }
            return null;
        }
        long chainLength = rewardChainLength(bestHash);
        if (chainLength <= 0) {
            log.debug("finalized checkpoint {} has no reward chainlength yet", bestHash);
            return null;
        }
        return new FinalizedCheckpoint(bestEpoch, bestHash, chainLength);
    }

    private void logReadError(String table, SQLException e) {
        long now = System.currentTimeMillis();
        if (now - lastErrorLogAt > 60_000) {
            lastErrorLogAt = now;
            log.warn("finality read failed ({}); is the chain DB initialized? {}", table, e.getMessage());
        } else {
            log.debug("finality read failed ({}): {}", table, e.getMessage());
        }
    }

    private long rewardChainLength(String blockHash) {
        long chainLength = -1;
        boolean hasRewardRow = false;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT chainlength, confirmed FROM txreward WHERE blockhash = ?")) {
            ps.setBytes(1, Utils.HEX.decode(blockHash));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    hasRewardRow = true;
                    long v = rs.getLong(1);
                    boolean confirmed = rs.getBoolean(2);
                    if (confirmed && !rs.wasNull() && v > 0) {
                        chainLength = v;
                    }
                }
            }
        } catch (SQLException e) {
            log.debug("finality read failed (txreward): {}", e.getMessage());
            return -1; // unreadable: never announce finality on a guess
        }
        if (hasRewardRow) {
            // Review of d843bc856: a reward row exists, so the F8 canonical check
            // is authoritative. Falling back to blocks.confirmed bypassed it.
            return chainLength > 0 && isCanonicalConfirmed(blockHash, chainLength) ? chainLength : -1;
        }
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT chainlength FROM blocks WHERE hash = ? AND confirmed = true")) {
            ps.setBytes(1, Utils.HEX.decode(blockHash));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long v = rs.getLong(1);
                    if (!rs.wasNull() && v > 0) {
                        return v;
                    }
                }
            }
        } catch (SQLException e) {
            log.debug("finality read failed (blocks): {}", e.getMessage());
        }
        return -1;
    }

    /**
     * F8 (2026-12-05 review): a finalized checkpoint row is a claim, not proof
     * that the named block is on the confirmed canonical chain. Require the
     * reward row to be confirmed AND to be the only confirmed row at that
     * chainlength, so a rolled-back/off-chain checkpoint can never make the
     * notifier announce finality early.
     */
    private boolean isCanonicalConfirmed(String blockHash, long chainLength) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT blockhash FROM txreward WHERE confirmed = true AND chainlength = ?")) {
            ps.setLong(1, chainLength);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return false;
                }
                byte[] canonical = rs.getBytes(1);
                if (rs.next()) {
                    return false; // two confirmed rows at one height: not canonical yet
                }
                return canonical != null
                        && Utils.HEX.encode(canonical).equalsIgnoreCase(blockHash);
            }
        } catch (SQLException e) {
            log.debug("finality canonical check failed: {}", e.getMessage());
            return false;
        }
    }

    /** Visible for diagnostics / the health endpoint. */
    public Map<String, Object> describe() {
        FinalizedCheckpoint c = cached;
        return c == null
                ? Map.of("finality", "waiting")
                : Map.of("finality", "FINALIZED", "epoch", c.epoch(), "checkpointHash", c.blockHash(),
                        "checkpointChainLength", c.chainLength());
    }
}
