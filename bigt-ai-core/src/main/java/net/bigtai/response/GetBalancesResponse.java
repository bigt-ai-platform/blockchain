/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.response;

import java.util.List;
import java.util.Map;

import net.bigtai.core.Coin;
import net.bigtai.core.Token;
import net.bigtai.core.UTXO;

public class GetBalancesResponse extends AbstractResponse {

    private List<UTXO> outputs;

    private List<Coin> balance;

    private Map<String, Token> tokennames;

    /** Review fix: stable-cursor page metadata for bounded balance reads. */
    private Boolean hasMore;
    private String nextTxHash;
    private Long nextIndex;
    
    public static AbstractResponse create(List<Coin> coinbalance, List<UTXO> outputs, Map<String, Token> tokennames ) {
        GetBalancesResponse res = new GetBalancesResponse();
        res.outputs = outputs;
        res.balance = coinbalance;
        res.tokennames = tokennames;
        return res;
    }

    public List<UTXO> getOutputs() {
        return outputs;
    }

    public void setOutputs(List<UTXO> outputs) {
        this.outputs = outputs;
    }

    public List<Coin> getBalance() {
        return balance;
        
    }

    public void setBalance(List<Coin> balance) {
        this.balance = balance;
    }

    public Map<String, Token> getTokennames() {
        return tokennames;
    }

    public void setTokennames(Map<String, Token> tokennames) {
        this.tokennames = tokennames;
    }

    public Boolean getHasMore() {
        return hasMore;
    }

    public void setHasMore(Boolean hasMore) {
        this.hasMore = hasMore;
    }

    public String getNextTxHash() {
        return nextTxHash;
    }

    public void setNextTxHash(String nextTxHash) {
        this.nextTxHash = nextTxHash;
    }

    public Long getNextIndex() {
        return nextIndex;
    }

    public void setNextIndex(Long nextIndex) {
        this.nextIndex = nextIndex;
    }
}
