package net.bigtai.core;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * C1 (2026-12-26 review): one pre-reset L1 bridge lock committed into the L1
 * genesis hash. A listed lock is never minted again:
 *
 * <ul>
 *   <li>{@code CARRIED}: the lock's wrapped value is represented in the
 *       genesis carry-over. Minting is forbidden and the lock may be burned
 *       exactly once for its exact amount and token so the carried value can
 *       release its still-locked L0 collateral.</li>
 *   <li>{@code CONSUMED}: the lock was already burned/released. Both minting
 *       and burning are forbidden.</li>
 * </ul>
 *
 * <p>Unlisted locks are unaffected: a never-minted lock still mints once, as
 * before. The list is part of the genesis hash (see
 * {@code NetworkParameters.bridgeGenesisLocksDigest()}), so every node of the
 * chain enforces the same rows regardless of any local replay file.</p>
 */
public final class BridgeGenesisLock {

    public enum Status {
        CARRIED,
        CONSUMED
    }

    private static final java.util.regex.Pattern BLOCK_HASH =
            java.util.regex.Pattern.compile("[0-9a-f]{64}");
    private static final java.util.regex.Pattern TOKEN_ID =
            java.util.regex.Pattern.compile("([0-9a-f]{2}){1,32}");

    private final Sha256Hash lockBlockHash;
    private final long lockIndex;
    private final long amount;
    private final String tokenIdHex;
    private final Status status;

    public BridgeGenesisLock(Sha256Hash lockBlockHash, long lockIndex, long amount,
            String tokenIdHex, Status status) {
        if (lockBlockHash == null) {
            throw new IllegalArgumentException("lock block hash is required");
        }
        if (lockIndex < 0) {
            throw new IllegalArgumentException("lock index must be non-negative");
        }
        if (amount <= 0) {
            throw new IllegalArgumentException("lock amount must be positive");
        }
        String token = tokenIdHex == null ? "" : tokenIdHex.trim()
                .toLowerCase(Locale.ROOT);
        if (!TOKEN_ID.matcher(token).matches()) {
            throw new IllegalArgumentException("invalid lock token id: " + tokenIdHex);
        }
        if (status == null) {
            throw new IllegalArgumentException("lock status is required");
        }
        this.lockBlockHash = lockBlockHash;
        this.lockIndex = lockIndex;
        this.amount = amount;
        this.tokenIdHex = token;
        this.status = status;
    }

    public Sha256Hash getLockBlockHash() {
        return lockBlockHash;
    }

    public long getLockIndex() {
        return lockIndex;
    }

    public long getAmount() {
        return amount;
    }

    public String getTokenIdHex() {
        return tokenIdHex;
    }

    public Status getStatus() {
        return status;
    }

    public boolean isCarried() {
        return status == Status.CARRIED;
    }

    public boolean isConsumed() {
        return status == Status.CONSUMED;
    }

    /** Canonical outpoint key {@code <lower-hex-blockhash>:<index>}. */
    public String outpoint() {
        return outpoint(lockBlockHash, lockIndex);
    }

    public static String outpoint(Sha256Hash blockHash, long index) {
        return blockHash.toString().toLowerCase(Locale.ROOT) + ":" + index;
    }

    /** Canonical row used in the genesis digest and CSV. */
    public String canonicalRow() {
        return outpoint() + "|" + amount + "|" + tokenIdHex + "|"
                + status.name().toLowerCase(Locale.ROOT);
    }

    /**
     * Parses the CSV used by the production reset tooling: one optional header
     * {@code outpoint,amount,token,status} then rows
     * {@code <64hex>:<index>,<amount>,<tokenIdHex>,carried|consumed}. Blank
     * lines and {@code #} comments are ignored. Any malformed row throws so a
     * broken lock list can never silently become a genesis input.
     */
    public static List<BridgeGenesisLock> readCsv(String path) {
        List<BridgeGenesisLock> out = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new FileReader(path, StandardCharsets.UTF_8))) {
            String line;
            int lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                if (lineNo == 1 && trimmed.equalsIgnoreCase("outpoint,amount,token,status")) {
                    continue;
                }
                String[] cols = trimmed.split(",", -1);
                if (cols.length != 4) {
                    throw new IllegalArgumentException(
                            "malformed bridge lock row " + path + ":" + lineNo
                                    + " (expected outpoint,amount,token,status)");
                }
                out.add(parseRow(path + ":" + lineNo, cols[0], cols[1], cols[2], cols[3]));
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot read bridge lock list: " + path, e);
        }
        return out;
    }

    private static BridgeGenesisLock parseRow(String where, String outpoint, String amount,
            String token, String status) {
        String op = outpoint.trim();
        int sep = op.lastIndexOf(':');
        if (sep <= 0 || sep == op.length() - 1) {
            throw new IllegalArgumentException(
                    "malformed bridge lock outpoint at " + where + ": " + outpoint);
        }
        String hashHex = op.substring(0, sep).toLowerCase(Locale.ROOT);
        if (!BLOCK_HASH.matcher(hashHex).matches()) {
            throw new IllegalArgumentException(
                    "malformed bridge lock block hash at " + where + ": " + outpoint);
        }
        long index;
        long value;
        try {
            index = Long.parseLong(op.substring(sep + 1).trim());
            value = Long.parseLong(amount.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "malformed bridge lock number at " + where, e);
        }
        Status parsedStatus;
        switch (status.trim().toLowerCase(Locale.ROOT)) {
            case "carried":
                parsedStatus = Status.CARRIED;
                break;
            case "consumed":
                parsedStatus = Status.CONSUMED;
                break;
            default:
                throw new IllegalArgumentException(
                        "malformed bridge lock status at " + where + ": " + status);
        }
        return new BridgeGenesisLock(Sha256Hash.wrap(hashHex), index, value, token,
                parsedStatus);
    }

    /**
     * Canonical digest of a lock collection. Empty when no locks are listed so
     * a chain that never used the mechanism keeps its historical genesis hash.
     * Rows are sorted by outpoint, then amount, token and status.
     */
    public static String canonicalDigest(Collection<BridgeGenesisLock> locks) {
        if (locks == null || locks.isEmpty()) {
            return "";
        }
        List<String> rows = new ArrayList<>();
        for (BridgeGenesisLock lock : locks) {
            if (lock != null) {
                rows.add(lock.canonicalRow());
            }
        }
        if (rows.isEmpty()) {
            return "";
        }
        rows.sort(String::compareTo);
        StringBuilder canonical = new StringBuilder("bridgelocks|");
        boolean first = true;
        for (String row : rows) {
            if (!first) {
                canonical.append(';');
            }
            first = false;
            canonical.append(row);
        }
        try {
            java.security.MessageDigest digest =
                    java.security.MessageDigest.getInstance("SHA-256");
            return Utils.HEX.encode(digest.digest(
                    canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
