package net.bigtangle.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

/**
 * Typed payload of a {@code BLOCKTYPE_SECURITY_ACTION} block.
 *
 * <p>One block carries one corporate action for one security token. The
 * action type is a {@link SecurityActionType} name; the concrete terms are
 * committed by {@code termsHash} and the entitlement set by
 * {@code entitlementRoot}. Issuer/trustee signatures live in the transaction
 * data signature (the existing M-of-N mechanism), not in this payload.</p>
 */
public class SecurityActionInfo extends DataClass implements java.io.Serializable {

    private static final long serialVersionUID = 1L;

    public static final String DATA_CLASS_NAME = "SecurityActionInfo";
    public static final String SIGNING_PREFIX = "security-action-v1";

    private String actionType;
    private String assetClass;
    private String tokenId;
    private long sequence;
    private long recordChainlength;
    private long exChainlength;
    private long payChainlength;

    private String termsHash;
    private String legalDocHash;
    private String entitlementRoot;
    private BigInteger entitlementTotal = BigInteger.ZERO;

    private String payoutTokenId;
    private BigInteger payoutPool = BigInteger.ZERO;
    private String successorTokenId;

    // Action terms. All are optional in the wire format and validated by
    // SecurityActionRules for the concrete action type.
    private BigInteger numerator = BigInteger.ZERO;
    private BigInteger denominator = BigInteger.ZERO;
    private BigInteger amountPerUnit = BigInteger.ZERO;
    private long periodStart;
    private long periodEnd;
    private int couponRateBps;
    private String dayCount;
    private BigInteger oldPrincipalFactor = BigInteger.ZERO;
    private BigInteger newPrincipalFactor = BigInteger.ZERO;
    private BigInteger strikePrice = BigInteger.ZERO;
    private BigInteger consideration = BigInteger.ZERO;

    public SecurityActionInfo() {
    }

    public SecurityActionType actionTypeEnum() {
        return SecurityActionType.fromName(actionType);
    }

    /**
     * Stable action id derived from the action identity. Claims reference this
     * id. It deliberately excludes the entitlement root/total so the root can
     * be computed from the action id without a circular dependency.
     */
    public String computeActionId() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeUtf8(out, SIGNING_PREFIX);
        writeUtf8(out, tokenId);
        writeUtf8(out, actionType);
        writeLong(out, sequence);
        writeLong(out, recordChainlength);
        writeUtf8(out, termsHash);
        return Utils.HEX.encode(Sha256Hash.of(out.toByteArray()).getBytes());
    }

    /**
     * Hash signed by the issuer/trustee authority. It covers only this payload
     * and the chain id, so a fee payer can add the fee transaction after the
     * issuer signed.
     */
    public static Sha256Hash signingHash(String chainId, SecurityActionInfo info) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeUtf8(out, DATA_CLASS_NAME);
        if (chainId != null) {
            writeUtf8(out, chainId);
        }
        byte[] body = info.toByteArray();
        out.write(body, 0, body.length);
        return Sha256Hash.of(out.toByteArray());
    }

    private static void writeUtf8(ByteArrayOutputStream out, String value) {
        if (value == null) {
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeLong(ByteArrayOutputStream out, long value) {
        for (int i = 7; i >= 0; i--) {
            out.write((int) (value >>> (i * 8)) & 0xff);
        }
    }

    @Override
    public byte[] toByteArray() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.write(super.toByteArray());
            Utils.writeNBytesString(dos, actionType);
            Utils.writeNBytesString(dos, assetClass);
            Utils.writeNBytesString(dos, tokenId);
            dos.writeLong(sequence);
            dos.writeLong(recordChainlength);
            dos.writeLong(exChainlength);
            dos.writeLong(payChainlength);
            Utils.writeNBytesString(dos, termsHash);
            Utils.writeNBytesString(dos, legalDocHash);
            Utils.writeNBytesString(dos, entitlementRoot);
            Utils.writeNBytes(dos, entitlementTotal == null ? null : entitlementTotal.toByteArray());
            Utils.writeNBytesString(dos, payoutTokenId);
            Utils.writeNBytes(dos, payoutPool == null ? null : payoutPool.toByteArray());
            Utils.writeNBytesString(dos, successorTokenId);
            Utils.writeNBytes(dos, numerator == null ? null : numerator.toByteArray());
            Utils.writeNBytes(dos, denominator == null ? null : denominator.toByteArray());
            Utils.writeNBytes(dos, amountPerUnit == null ? null : amountPerUnit.toByteArray());
            dos.writeLong(periodStart);
            dos.writeLong(periodEnd);
            dos.writeInt(couponRateBps);
            Utils.writeNBytesString(dos, dayCount);
            Utils.writeNBytes(dos, oldPrincipalFactor == null ? null : oldPrincipalFactor.toByteArray());
            Utils.writeNBytes(dos, newPrincipalFactor == null ? null : newPrincipalFactor.toByteArray());
            Utils.writeNBytes(dos, strikePrice == null ? null : strikePrice.toByteArray());
            Utils.writeNBytes(dos, consideration == null ? null : consideration.toByteArray());
            dos.close();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public SecurityActionInfo parseDIS(DataInputStream dis) throws IOException {
        super.parseDIS(dis);
        actionType = Utils.readNBytesString(dis);
        assetClass = Utils.readNBytesString(dis);
        tokenId = Utils.readNBytesString(dis);
        sequence = dis.readLong();
        recordChainlength = dis.readLong();
        exChainlength = dis.readLong();
        payChainlength = dis.readLong();
        termsHash = Utils.readNBytesString(dis);
        legalDocHash = Utils.readNBytesString(dis);
        entitlementRoot = Utils.readNBytesString(dis);
        byte[] total = Utils.readNBytes(dis);
        entitlementTotal = total == null ? BigInteger.ZERO : new BigInteger(total);
        payoutTokenId = Utils.readNBytesString(dis);
        byte[] pool = Utils.readNBytes(dis);
        payoutPool = pool == null ? BigInteger.ZERO : new BigInteger(pool);
        successorTokenId = Utils.readNBytesString(dis);
        byte[] num = Utils.readNBytes(dis);
        numerator = num == null ? BigInteger.ZERO : new BigInteger(num);
        byte[] den = Utils.readNBytes(dis);
        denominator = den == null ? BigInteger.ZERO : new BigInteger(den);
        byte[] amount = Utils.readNBytes(dis);
        amountPerUnit = amount == null ? BigInteger.ZERO : new BigInteger(amount);
        periodStart = dis.readLong();
        periodEnd = dis.readLong();
        couponRateBps = dis.readInt();
        dayCount = Utils.readNBytesString(dis);
        byte[] oldFactor = Utils.readNBytes(dis);
        oldPrincipalFactor = oldFactor == null ? BigInteger.ZERO : new BigInteger(oldFactor);
        byte[] newFactor = Utils.readNBytes(dis);
        newPrincipalFactor = newFactor == null ? BigInteger.ZERO : new BigInteger(newFactor);
        byte[] strike = Utils.readNBytes(dis);
        strikePrice = strike == null ? BigInteger.ZERO : new BigInteger(strike);
        byte[] cons = Utils.readNBytes(dis);
        consideration = cons == null ? BigInteger.ZERO : new BigInteger(cons);
        return this;
    }

    public SecurityActionInfo parse(byte[] buf) throws IOException {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(buf))) {
            parseDIS(dis);
        }
        return this;
    }

    public SecurityActionInfo parseChecked(byte[] buf) {
        try {
            return parse(buf);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public String getActionType() {
        return actionType;
    }

    public void setActionType(String actionType) {
        this.actionType = actionType;
    }

    public String getAssetClass() {
        return assetClass;
    }

    public void setAssetClass(String assetClass) {
        this.assetClass = assetClass;
    }

    public String getTokenId() {
        return tokenId;
    }

    public void setTokenId(String tokenId) {
        this.tokenId = tokenId;
    }

    public long getSequence() {
        return sequence;
    }

    public void setSequence(long sequence) {
        this.sequence = sequence;
    }

    public long getRecordChainlength() {
        return recordChainlength;
    }

    public void setRecordChainlength(long recordChainlength) {
        this.recordChainlength = recordChainlength;
    }

    public long getExChainlength() {
        return exChainlength;
    }

    public void setExChainlength(long exChainlength) {
        this.exChainlength = exChainlength;
    }

    public long getPayChainlength() {
        return payChainlength;
    }

    public void setPayChainlength(long payChainlength) {
        this.payChainlength = payChainlength;
    }

    public String getTermsHash() {
        return termsHash;
    }

    public void setTermsHash(String termsHash) {
        this.termsHash = termsHash;
    }

    public String getLegalDocHash() {
        return legalDocHash;
    }

    public void setLegalDocHash(String legalDocHash) {
        this.legalDocHash = legalDocHash;
    }

    public String getEntitlementRoot() {
        return entitlementRoot;
    }

    public void setEntitlementRoot(String entitlementRoot) {
        this.entitlementRoot = entitlementRoot;
    }

    public BigInteger getEntitlementTotal() {
        return entitlementTotal;
    }

    public void setEntitlementTotal(BigInteger entitlementTotal) {
        this.entitlementTotal = entitlementTotal == null ? BigInteger.ZERO : entitlementTotal;
    }

    public String getPayoutTokenId() {
        return payoutTokenId;
    }

    public void setPayoutTokenId(String payoutTokenId) {
        this.payoutTokenId = payoutTokenId;
    }

    public BigInteger getPayoutPool() {
        return payoutPool;
    }

    public void setPayoutPool(BigInteger payoutPool) {
        this.payoutPool = payoutPool == null ? BigInteger.ZERO : payoutPool;
    }

    public String getSuccessorTokenId() {
        return successorTokenId;
    }

    public void setSuccessorTokenId(String successorTokenId) {
        this.successorTokenId = successorTokenId;
    }

    public BigInteger getNumerator() {
        return numerator;
    }

    public void setNumerator(BigInteger numerator) {
        this.numerator = numerator == null ? BigInteger.ZERO : numerator;
    }

    public BigInteger getDenominator() {
        return denominator;
    }

    public void setDenominator(BigInteger denominator) {
        this.denominator = denominator == null ? BigInteger.ZERO : denominator;
    }

    public BigInteger getAmountPerUnit() {
        return amountPerUnit;
    }

    public void setAmountPerUnit(BigInteger amountPerUnit) {
        this.amountPerUnit = amountPerUnit == null ? BigInteger.ZERO : amountPerUnit;
    }

    public long getPeriodStart() {
        return periodStart;
    }

    public void setPeriodStart(long periodStart) {
        this.periodStart = periodStart;
    }

    public long getPeriodEnd() {
        return periodEnd;
    }

    public void setPeriodEnd(long periodEnd) {
        this.periodEnd = periodEnd;
    }

    public int getCouponRateBps() {
        return couponRateBps;
    }

    public void setCouponRateBps(int couponRateBps) {
        this.couponRateBps = couponRateBps;
    }

    public String getDayCount() {
        return dayCount;
    }

    public void setDayCount(String dayCount) {
        this.dayCount = dayCount;
    }

    public BigInteger getOldPrincipalFactor() {
        return oldPrincipalFactor;
    }

    public void setOldPrincipalFactor(BigInteger oldPrincipalFactor) {
        this.oldPrincipalFactor = oldPrincipalFactor == null ? BigInteger.ZERO : oldPrincipalFactor;
    }

    public BigInteger getNewPrincipalFactor() {
        return newPrincipalFactor;
    }

    public void setNewPrincipalFactor(BigInteger newPrincipalFactor) {
        this.newPrincipalFactor = newPrincipalFactor == null ? BigInteger.ZERO : newPrincipalFactor;
    }

    public BigInteger getStrikePrice() {
        return strikePrice;
    }

    public void setStrikePrice(BigInteger strikePrice) {
        this.strikePrice = strikePrice == null ? BigInteger.ZERO : strikePrice;
    }

    public BigInteger getConsideration() {
        return consideration;
    }

    public void setConsideration(BigInteger consideration) {
        this.consideration = consideration == null ? BigInteger.ZERO : consideration;
    }

    @Override
    public String toString() {
        return "SecurityActionInfo [actionType=" + actionType + ", assetClass=" + assetClass + ", tokenId="
                + tokenId + ", sequence=" + sequence + ", recordChainlength=" + recordChainlength
                + ", exChainlength=" + exChainlength + ", payChainlength=" + payChainlength
                + ", entitlementTotal=" + entitlementTotal + ", payoutTokenId=" + payoutTokenId
                + ", payoutPool=" + payoutPool + "]";
    }
}
