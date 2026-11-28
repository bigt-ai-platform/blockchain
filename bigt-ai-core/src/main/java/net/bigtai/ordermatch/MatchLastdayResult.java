package net.bigtai.ordermatch;

import java.io.Serializable;
import java.math.BigInteger;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

public class MatchLastdayResult implements Serializable {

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

    @JsonSerialize(using = ToStringSerializer.class)
    private BigInteger lastdayprice;
    @JsonSerialize(using = ToStringSerializer.class)
    private BigInteger lastdayQuantity;

    public MatchLastdayResult() {
        super();

    }

    public MatchLastdayResult(String txhash, String tokenid, String basetokenid, BigInteger price,
            BigInteger executedQuantity, long inserttime, BigInteger lastdayprice, BigInteger lastdayQuantity) {
        super();
        this.price = price;
        this.executedQuantity = executedQuantity;
        this.txhash = txhash;
        this.tokenid = tokenid;
        this.basetokenid = basetokenid;
        this.inserttime = inserttime;
        this.lastdayprice = lastdayprice;
        this.lastdayQuantity = lastdayQuantity;
    }

    public MatchLastdayResult(String txhash, String tokenid, String basetokenid, BigInteger price,
            BigInteger executedQuantity, long inserttime) {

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

    @Override
    public String toString() {
        return "MatchResult [price=" + price + ", executedQuantity=" + executedQuantity + ", txhash=" + txhash
                + ", tokenid=" + tokenid + ", basetokenid=" + basetokenid + ", inserttime=" + inserttime + "]";
    }

    public BigInteger getLastdayprice() {
        return lastdayprice;
    }

    public void setLastdayprice(BigInteger lastdayprice) {
        this.lastdayprice = lastdayprice;
    }

    public BigInteger getLastdayQuantity() {
        return lastdayQuantity;
    }

    public void setLastdayQuantity(BigInteger lastdayQuantity) {
        this.lastdayQuantity = lastdayQuantity;
    }

}
