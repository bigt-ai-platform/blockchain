package net.bigtangle.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Typed payload of a {@code BLOCKTYPE_SECURITY_CLAIM} block.
 *
 * <p>A claim proves that the transaction owner is entitled to a specific
 * action amount. The Merkle proof is verified against the root committed by
 * the action; the nullifier prevents a second claim. The payout itself is a
 * normal UTXO transfer from a claim vault, so the standard value-conservation
 * checks still apply.</p>
 */
public class SecurityClaimInfo extends DataClass implements java.io.Serializable {

    private static final long serialVersionUID = 1L;

    public static final String DATA_CLASS_NAME = "SecurityClaimInfo";
    public static final String NULLIFIER_PREFIX = "security-claim-v1";

    private String actionId;
    private String claimType;
    private String addressHash;
    private BigInteger amount = BigInteger.ZERO;
    private String payoutTokenId;
    private BigInteger payoutAmount = BigInteger.ZERO;
    private List<String> proof = new ArrayList<>();
    private String nullifier;

    public SecurityClaimInfo() {
    }

    public SecurityClaimType claimTypeEnum() {
        return SecurityClaimType.fromName(claimType);
    }

    /**
     * Deterministic nullifier. A claim may be spent at most once per
     * (action, address, claim type).
     */
    public String computeNullifier() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeUtf8(out, NULLIFIER_PREFIX);
        writeUtf8(out, actionId);
        writeUtf8(out, addressHash);
        writeUtf8(out, claimType);
        return Utils.HEX.encode(Sha256Hash.of(out.toByteArray()).getBytes());
    }

    private static void writeUtf8(ByteArrayOutputStream out, String value) {
        if (value == null) {
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.write(bytes, 0, bytes.length);
    }

    @Override
    public byte[] toByteArray() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.write(super.toByteArray());
            Utils.writeNBytesString(dos, actionId);
            Utils.writeNBytesString(dos, claimType);
            Utils.writeNBytesString(dos, addressHash);
            Utils.writeNBytes(dos, amount == null ? null : amount.toByteArray());
            Utils.writeNBytesString(dos, payoutTokenId);
            Utils.writeNBytes(dos, payoutAmount == null ? null : payoutAmount.toByteArray());
            dos.writeInt(proof == null ? 0 : proof.size());
            if (proof != null) {
                for (String p : proof) {
                    Utils.writeNBytesString(dos, p);
                }
            }
            Utils.writeNBytesString(dos, nullifier);
            dos.close();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public SecurityClaimInfo parseDIS(DataInputStream dis) throws IOException {
        super.parseDIS(dis);
        actionId = Utils.readNBytesString(dis);
        claimType = Utils.readNBytesString(dis);
        addressHash = Utils.readNBytesString(dis);
        byte[] a = Utils.readNBytes(dis);
        amount = a == null ? BigInteger.ZERO : new BigInteger(a);
        payoutTokenId = Utils.readNBytesString(dis);
        byte[] p = Utils.readNBytes(dis);
        payoutAmount = p == null ? BigInteger.ZERO : new BigInteger(p);
        int size = dis.readInt();
        proof = new ArrayList<>(Math.max(0, size));
        for (int i = 0; i < size; i++) {
            proof.add(Utils.readNBytesString(dis));
        }
        nullifier = Utils.readNBytesString(dis);
        return this;
    }

    public SecurityClaimInfo parse(byte[] buf) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(buf))) {
            parseDIS(dis);
        }
        return this;
    }

    public SecurityClaimInfo parseChecked(byte[] buf) {
        try {
            return parse(buf);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public String getActionId() {
        return actionId;
    }

    public void setActionId(String actionId) {
        this.actionId = actionId;
    }

    public String getClaimType() {
        return claimType;
    }

    public void setClaimType(String claimType) {
        this.claimType = claimType;
    }

    public String getAddressHash() {
        return addressHash;
    }

    public void setAddressHash(String addressHash) {
        this.addressHash = addressHash;
    }

    public BigInteger getAmount() {
        return amount;
    }

    public void setAmount(BigInteger amount) {
        this.amount = amount == null ? BigInteger.ZERO : amount;
    }

    public String getPayoutTokenId() {
        return payoutTokenId;
    }

    public void setPayoutTokenId(String payoutTokenId) {
        this.payoutTokenId = payoutTokenId;
    }

    public BigInteger getPayoutAmount() {
        return payoutAmount;
    }

    public void setPayoutAmount(BigInteger payoutAmount) {
        this.payoutAmount = payoutAmount == null ? BigInteger.ZERO : payoutAmount;
    }

    public List<String> getProof() {
        return proof;
    }

    public void setProof(List<String> proof) {
        this.proof = proof == null ? new ArrayList<>() : proof;
    }

    public String getNullifier() {
        return nullifier;
    }

    public void setNullifier(String nullifier) {
        this.nullifier = nullifier;
    }

    @Override
    public String toString() {
        return "SecurityClaimInfo [actionId=" + actionId + ", claimType=" + claimType + ", addressHash="
                + addressHash + ", amount=" + amount + ", payoutTokenId=" + payoutTokenId
                + ", payoutAmount=" + payoutAmount + ", proofSize=" + (proof == null ? 0 : proof.size())
                + ", nullifier=" + nullifier + "]";
    }
}
