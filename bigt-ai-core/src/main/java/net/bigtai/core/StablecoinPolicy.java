package net.bigtai.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Consensus state for a native stablecoin (Track B). The policy is stored in a
 * {@code BLOCKTYPE_STABLECOIN_POLICY} block and applies to one token id only.
 *
 * <p>The address list contains SHA-256 hashes of canonical address strings, so
 * raw holder addresses are not published on chain. The list root is a sorted
 * concatenation hash of the entries (not a Merkle tree in v1; entries travel
 * with the policy block).</p>
 */
public class StablecoinPolicy extends DataClass implements java.io.Serializable {

    private static final long serialVersionUID = 1L;

    public static final int ADDRESS_HASH_LENGTH = 32;
    public static final String DATA_CLASS_NAME = "StablecoinPolicy";

    private String tokenid;
    /** Block hash of the token creation/reissuance this policy applies to. */
    private Sha256Hash tokenBlockHash;
    private long policyversion;
    private Sha256Hash previousPolicyHash;
    private boolean paused;
    private int mode = StablecoinPolicyMode.DENYLIST.ordinal();
    private Sha256Hash listRoot = Sha256Hash.ZERO_HASH;
    private List<byte[]> entries = new ArrayList<>();
    private String legalRefHash;
    /** Transient lookup set for the current entries (never serialized). */
    private transient volatile Set<ByteArrayKey> entrySetCache;

    public String getTokenid() {
        return tokenid;
    }

    public void setTokenid(String tokenid) {
        this.tokenid = tokenid;
    }

    public Sha256Hash getTokenBlockHash() {
        return tokenBlockHash;
    }

    public void setTokenBlockHash(Sha256Hash tokenBlockHash) {
        this.tokenBlockHash = tokenBlockHash;
    }

    public long getPolicyversion() {
        return policyversion;
    }

    public void setPolicyversion(long policyversion) {
        this.policyversion = policyversion;
    }

    public Sha256Hash getPreviousPolicyHash() {
        return previousPolicyHash;
    }

    public void setPreviousPolicyHash(Sha256Hash previousPolicyHash) {
        this.previousPolicyHash = previousPolicyHash;
    }

    public boolean isPaused() {
        return paused;
    }

    public void setPaused(boolean paused) {
        this.paused = paused;
    }

    public int getMode() {
        return mode;
    }

    public void setMode(int mode) {
        this.mode = mode;
    }

    public StablecoinPolicyMode getModeEnum() {
        StablecoinPolicyMode[] values = StablecoinPolicyMode.values();
        if (mode < 0 || mode >= values.length) {
            return StablecoinPolicyMode.DENYLIST;
        }
        return values[mode];
    }

    public void setModeEnum(StablecoinPolicyMode mode) {
        this.mode = mode == null ? StablecoinPolicyMode.DENYLIST.ordinal() : mode.ordinal();
    }

    public Sha256Hash getListRoot() {
        return listRoot;
    }

    public void setListRoot(Sha256Hash listRoot) {
        this.listRoot = listRoot;
    }

    public List<byte[]> getEntries() {
        return entries;
    }

    public void setEntries(List<byte[]> entries) {
        this.entries = entries == null ? new ArrayList<>() : entries;
        this.entrySetCache = null;
    }

    public String getLegalRefHash() {
        return legalRefHash;
    }

    public void setLegalRefHash(String legalRefHash) {
        this.legalRefHash = legalRefHash;
    }

    /** Hash of the canonical address string. */
    public static byte[] addressHash(String address) {
        if (address == null || address.isEmpty()) {
            return null;
        }
        return Sha256Hash.hashTwice(address.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] addressHash(byte[] addressBytes) {
        if (addressBytes == null || addressBytes.length == 0) {
            return null;
        }
        return Sha256Hash.hashTwice(addressBytes);
    }

    /**
     * Hash the issuer authority signs. It covers ONLY the policy payload and
     * the chain id, deliberately excluding the transaction inputs/outputs, so
     * the fee payer can add the fee after the issuer signed. The chain-id
     * prefix prevents replaying a policy on another chain.
     */
    public static Sha256Hash signingHash(String chainId, StablecoinPolicy policy) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] prefix = DATA_CLASS_NAME.getBytes(StandardCharsets.UTF_8);
        out.write(prefix, 0, prefix.length);
        if (chainId != null) {
            byte[] chain = chainId.getBytes(StandardCharsets.UTF_8);
            out.write(chain, 0, chain.length);
        }
        byte[] body = policy.toByteArray();
        out.write(body, 0, body.length);
        return Sha256Hash.of(out.toByteArray());
    }

    /**
     * Deterministic commitment to the entry set. Entries are sorted
     * lexicographically, concatenated and double-hashed. An empty set has the
     * zero hash.
     */
    public static Sha256Hash computeListRoot(List<byte[]> entries) {
        if (entries == null || entries.isEmpty()) {
            return Sha256Hash.ZERO_HASH;
        }
        List<byte[]> sorted = new ArrayList<>(entries);
        sorted.sort(StablecoinPolicy::compareBytes);
        ByteArrayOutputStream out = new ByteArrayOutputStream(sorted.size() * ADDRESS_HASH_LENGTH);
        for (byte[] entry : sorted) {
            if (entry == null || entry.length != ADDRESS_HASH_LENGTH) {
                throw new IllegalArgumentException("stablecoin policy entry must be 32 bytes");
            }
            out.write(entry, 0, entry.length);
        }
        return Sha256Hash.twiceOf(out.toByteArray());
    }

    private static int compareBytes(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = a[i] & 0xff;
            int y = b[i] & 0xff;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return Integer.compare(a.length, b.length);
    }

    /**
     * True when the address hash is eligible under this policy. An empty
     * allowlist denies everyone; an empty denylist allows everyone.
     */
    public boolean isEligible(byte[] addressHash) {
        if (addressHash == null || addressHash.length != ADDRESS_HASH_LENGTH) {
            return false;
        }
        boolean present = entrySet().contains(new ByteArrayKey(addressHash));
        return getModeEnum() == StablecoinPolicyMode.ALLOWLIST ? present : !present;
    }

    private Set<ByteArrayKey> entrySet() {
        Set<ByteArrayKey> set = entrySetCache;
        if (set == null) {
            set = new HashSet<>();
            if (entries != null) {
                for (byte[] entry : entries) {
                    if (entry != null) {
                        set.add(new ByteArrayKey(entry));
                    }
                }
            }
            entrySetCache = set;
        }
        return set;
    }

    /** Validates sorted, unique, fixed-size entries and the committed root. */
    public boolean isValidList() {
        if (entries == null) {
            return false;
        }
        byte[] previous = null;
        for (byte[] entry : entries) {
            if (entry == null || entry.length != ADDRESS_HASH_LENGTH) {
                return false;
            }
            if (previous != null && compareBytes(previous, entry) >= 0) {
                return false;
            }
            previous = entry;
        }
        return computeListRoot(entries).equals(listRoot == null ? Sha256Hash.ZERO_HASH : listRoot);
    }

    @Override
    public byte[] toByteArray() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            Utils.writeNBytesString(dos, tokenid);
            Utils.writeNBytes(dos, tokenBlockHash == null ? null : tokenBlockHash.getBytes());
            dos.writeLong(policyversion);
            Utils.writeNBytes(dos, previousPolicyHash == null ? null : previousPolicyHash.getBytes());
            dos.writeBoolean(paused);
            dos.writeInt(mode);
            Utils.writeNBytes(dos, listRoot == null ? null : listRoot.getBytes());
            dos.writeInt(entries == null ? 0 : entries.size());
            if (entries != null) {
                for (byte[] entry : entries) {
                    Utils.writeNBytes(dos, entry);
                }
            }
            Utils.writeNBytesString(dos, legalRefHash);
            dos.close();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public StablecoinPolicy parse(byte[] buf) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(buf))) {
            tokenid = Utils.readNBytesString(dis);
            byte[] tokenBlock = Utils.readNBytes(dis);
            tokenBlockHash = tokenBlock == null ? null : Sha256Hash.wrap(tokenBlock);
            policyversion = dis.readLong();
            byte[] previous = Utils.readNBytes(dis);
            previousPolicyHash = previous == null ? null : Sha256Hash.wrap(previous);
            paused = dis.readBoolean();
            mode = dis.readInt();
            byte[] root = Utils.readNBytes(dis);
            listRoot = root == null ? Sha256Hash.ZERO_HASH : Sha256Hash.wrap(root);
            int size = dis.readInt();
            entries = new ArrayList<>(Math.max(0, size));
            for (int i = 0; i < size; i++) {
                entries.add(Utils.readNBytes(dis));
            }
            entrySetCache = null;
            legalRefHash = Utils.readNBytesString(dis);
            return this;
        }
    }

    public StablecoinPolicy parseChecked(byte[] buf) {
        try {
            return parse(buf);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public String toString() {
        return "StablecoinPolicy [tokenid=" + tokenid + ", tokenBlockHash=" + tokenBlockHash
                + ", policyversion=" + policyversion
                + ", previousPolicyHash=" + previousPolicyHash + ", paused=" + paused
                + ", mode=" + getModeEnum() + ", listRoot=" + listRoot
                + ", entries=" + (entries == null ? 0 : entries.size())
                + ", legalRefHash=" + legalRefHash + "]";
    }

    private static final class ByteArrayKey {
        private final byte[] bytes;
        private final int hash;

        private ByteArrayKey(byte[] bytes) {
            this.bytes = Arrays.copyOf(bytes, bytes.length);
            this.hash = Arrays.hashCode(this.bytes);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof ByteArrayKey other && Arrays.equals(bytes, other.bytes);
        }
    }

    /** Convenience for callers that need an immutable empty policy list. */
    public static List<byte[]> emptyEntries() {
        return Collections.emptyList();
    }
}
