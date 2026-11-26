package net.bigtai.ordermatch;

import java.math.BigDecimal;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

import java.math.BigInteger;

public class AVGMatchResult extends MatchResult {

    /**
     * 
     */
    private static final long serialVersionUID = 949271133615945378L;

    private BigDecimal avgprice;
    private String matchday;
    @JsonSerialize(using = ToStringSerializer.class)
    private BigInteger hignprice;
    @JsonSerialize(using = ToStringSerializer.class)
    private BigInteger lowprice;

    public BigDecimal getAvgprice() {
        return avgprice;
    }

    public void setAvgprice(BigDecimal avgprice) {
        this.avgprice = avgprice;
    }

    public String getMatchday() {
        return matchday;
    }

    public void setMatchday(String matchday) {
        this.matchday = matchday;
    }

    public BigInteger getHignprice() {
        return hignprice;
    }

    public void setHignprice(BigInteger hignprice) {
        this.hignprice = hignprice;
    }

    public BigInteger getLowprice() {
        return lowprice;
    }

    public void setLowprice(BigInteger lowprice) {
        this.lowprice = lowprice;
    }
}
