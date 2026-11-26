package net.bigtai.ordermatch;

import java.math.BigDecimal;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

public class AVGMatchResult extends MatchResult {

    /**
     * 
     */
    private static final long serialVersionUID = 949271133615945378L;

    private BigDecimal avgprice;
    private String matchday;
    @JsonSerialize(using = ToStringSerializer.class)
    private long hignprice;
    @JsonSerialize(using = ToStringSerializer.class)
    private long lowprice;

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

    public long getHignprice() {
        return hignprice;
    }

    public void setHignprice(long hignprice) {
        this.hignprice = hignprice;
    }

    public long getLowprice() {
        return lowprice;
    }

    public void setLowprice(long lowprice) {
        this.lowprice = lowprice;
    }
}
