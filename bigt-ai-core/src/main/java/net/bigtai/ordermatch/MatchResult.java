package net.bigtai.ordermatch;

import java.io.Serializable;
import java.math.BigInteger;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

public class MatchResult implements Serializable {

    /**
     * 
     */
    private static final long serialVersionUID = 1L;
    @JsonSerialize(using = ToStringSerializer.class)
    private BigInteger price;
    @JsonSerialize(using = ToStringSerializer.class)
    private BigInteger executedQuantity;
    private String txhash;
    private String tokenid;
    private String basetokenid;
    private long inserttime;
    /**
     * Confirming block owner for the additive {@code matching.blockhash}
     * column (R18/A.6). Null for legacy/direct inserts that have no owner.
     */
    private byte[] blockhash;
    /**
     * Reward-chain position of the confirming block for the additive
     * {@code matching.chainlength} column (R18/A.6). Null when unknown.
     */
    private Long chainlength;


    public MatchResult() {
        super();

    }



    public MatchResult(String txhash, String tokenid, String basetokenid, BigInteger price, BigInteger executedQuantity,
            long inserttime) {

        this.price = price;
        this.executedQuantity = executedQuantity;
        this.inserttime = inserttime;
        this.tokenid = tokenid;
        this.basetokenid = basetokenid;
        this.txhash = txhash;
    }

    public BigInteger getPrice() {
        return price;
    }

    public void setPrice(BigInteger price) {
        this.price = price;
    }

    public BigInteger getExecutedQuantity() {
        return executedQuantity;
    }

    public void setExecutedQuantity(BigInteger executedQuantity) {
        this.executedQuantity = executedQuantity;
    }

    public String getTokenid() {
        return tokenid;
    }

    public void setTokenid(String tokenid) {
        this.tokenid = tokenid;
    }

    public long getInserttime() {
        return inserttime;
    }

    public void setInserttime(long inserttime) {
        this.inserttime = inserttime;
    }

    public String getTxhash() {
        return txhash;
    }

    public void setTxhash(String txhash) {
        this.txhash = txhash;
    }

    public String getBasetokenid() {
        return basetokenid;
    }

    public void setBasetokenid(String basetokenid) {
        this.basetokenid = basetokenid;
    }

    public byte[] getBlockhash() {
        return blockhash;
    }

    public void setBlockhash(byte[] blockhash) {
        this.blockhash = blockhash;
    }

    public Long getChainlength() {
        return chainlength;
    }

    public void setChainlength(Long chainlength) {
        this.chainlength = chainlength;
    }

    @Override
    public String toString() {
        return "MatchResult [price=" + price + ", executedQuantity=" + executedQuantity + ", txhash=" + txhash
                + ", tokenid=" + tokenid + ", basetokenid=" + basetokenid + ", inserttime=" + inserttime + "]";
    }



}
