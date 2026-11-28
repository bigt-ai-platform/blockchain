/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/

package net.bigtai.core;

import java.math.BigInteger;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

public class OrderRecord extends SpentBlock {


	// order matching block
	private Sha256Hash issuingMatcherBlockHash;
	/** Money: the same value a {@link Coin} carries. Serialized as a decimal string for JS clients. */
	@JsonSerialize(using = ToStringSerializer.class)
	private BigInteger offerValue;
	private String offerTokenid;

	/** Money: the same value a {@link Coin} carries. Serialized as a decimal string for JS clients. */
	@JsonSerialize(using = ToStringSerializer.class)
	private BigInteger targetValue;
	private String targetTokenid;
	// owner public key of the order
	private byte[] beneficiaryPubKey;
	// owner public address of the order for query
	private String beneficiaryAddress;

	// order will be traded until this time
	private Long validToTime;
	// order will be traded after this time
	private Long validFromTime;
	// Side can be calculated as Big Coin as only base trading coin
	private Side side;

	// price from the order open
	private String orderBaseToken;
	private int tokenDecimals;
	// Base token for the order
	// Bounded tick, but still a 64-bit value: a JS client must read it as a
	// decimal string to stay exact above 2^53.
	@JsonSerialize(using = ToStringSerializer.class)
	private BigInteger price;

	/*
	 * for wallet set the order status from cancel
	 */

	private boolean cancelPending;

    public OrderRecord() {
	}

	public OrderRecord(Sha256Hash initialBlockHash, Sha256Hash issuingMatcherBlockHash, BigInteger offerValue,
			String offerTokenid, boolean confirmed, boolean spent, Sha256Hash spenderBlockHash, BigInteger targetValue,
			String targetTokenid, byte[] beneficiaryPubKey, Long validToTime, Long validFromTime, String side,
			String beneficiaryAddress, String orderBaseToken, BigInteger price, int tokenDecimals) {
		super();
		this.setBlockHash(initialBlockHash);
		this.issuingMatcherBlockHash = issuingMatcherBlockHash;
		this.offerValue = offerValue;
		this.offerTokenid = offerTokenid;
		this.setConfirmed(confirmed);
		this.setSpent(spent);
		this.setSpenderBlockHash(spenderBlockHash);
		this.targetValue = targetValue;
		this.targetTokenid = targetTokenid;
		this.beneficiaryPubKey = beneficiaryPubKey;
		this.validToTime = validToTime;

		this.validFromTime = validFromTime;
		this.side = Side.valueOf(side);
		this.beneficiaryAddress = beneficiaryAddress;
		this.orderBaseToken = orderBaseToken;
		this.price = price;
		this.tokenDecimals = tokenDecimals;
	}

	public static OrderRecord cloneOrderRecord(OrderRecord old) {
		return new OrderRecord(old.getBlockHash(), old.issuingMatcherBlockHash, old.offerValue, old.offerTokenid,
				old.isConfirmed(), old.isSpent(), old.getSpenderBlockHash(), old.targetValue, old.targetTokenid,
				old.beneficiaryPubKey, old.validToTime, old.validFromTime, old.side.name(), old.beneficiaryAddress,
				old.getOrderBaseToken(), old.getPrice(), old.getTokenDecimals());
	}

	public BigInteger getPrice() {
		return price;
	}

	public void setPrice(BigInteger price) {
		this.price = price;
	}

	public boolean isTimeouted(long blockTime) {
		return blockTime > validToTime;
	}

	public boolean isValidYet(long blockTime) {
		return blockTime >= validFromTime;
	}

	public Sha256Hash getIssuingMatcherBlockHash() {
		return issuingMatcherBlockHash;
	}

	public void setIssuingMatcherBlockHash(Sha256Hash issuingMatcherBlockHash) {
		this.issuingMatcherBlockHash = issuingMatcherBlockHash;
	}

	public BigInteger getOfferValue() {
		return offerValue;
	}

	public void setOfferValue(BigInteger offerValue) {
		this.offerValue = offerValue;
	}

	public String getOfferTokenid() {
		return offerTokenid;
	}

	public void setOfferTokenid(String offerTokenid) {
		this.offerTokenid = offerTokenid;
	}

	public BigInteger getTargetValue() {
		return targetValue;
	}

	public void setTargetValue(BigInteger targetValue) {
		this.targetValue = targetValue;
	}

	public String getTargetTokenid() {
		return targetTokenid;
	}

	public void setTargetTokenid(String targetTokenid) {
		this.targetTokenid = targetTokenid;
	}

	public byte[] getBeneficiaryPubKey() {
		return beneficiaryPubKey;
	}

	public Long getValidToTime() {
		return validToTime;
	}

	public void setValidToTime(Long validToTime) {
		this.validToTime = validToTime;
	}


	public Long getValidFromTime() {
		return validFromTime;
	}

	public void setValidFromTime(Long validFromTime) {
		this.validFromTime = validFromTime;
	}

	public Side getSide() {
		return side;
	}

	public void setSide(Side side) {
		this.side = side;
	}

	public String getBeneficiaryAddress() {
		return beneficiaryAddress;
	}

	public void setBeneficiaryAddress(String beneficiaryAddress) {
		this.beneficiaryAddress = beneficiaryAddress;
	}

	public boolean isCancelPending() {
		return cancelPending;
	}

	public void setCancelPending(boolean cancelPending) {
		this.cancelPending = cancelPending;
	}

	public String getOrderBaseToken() {
		return orderBaseToken;
	}

	public void setOrderBaseToken(String orderBaseToken) {
		this.orderBaseToken = orderBaseToken;
	}

	public int getTokenDecimals() {
		return tokenDecimals;
	}

	@Override
	public String toString() {
		return "OrderRecord [  price " + price  + ", side=" + side+ " , offerValue=" + offerValue
				+ ", offerTokenid=" + offerTokenid + ", targetValue=" + targetValue + ", targetTokenid=" + targetTokenid
				+ ", beneficiaryAddress=" + beneficiaryAddress + ", validToTime=" + validToTime + ", validFromTime="
				+ validFromTime  +", issuingMatcherBlockHash=" + issuingMatcherBlockHash 
				+  super.toString()
				+ "]";
	}

}
