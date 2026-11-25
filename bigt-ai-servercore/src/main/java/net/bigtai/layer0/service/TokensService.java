/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.layer0.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenType;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.GetTokensResponse;
import net.bigtai.store.BlockStoreInterface;

@Service
public class TokensService {

    public AbstractResponse getTokenById(String tokenid, BlockStoreInterface store) throws BlockStoreException {
        List<Token> tokens = store.getTokenID(tokenid);
        return GetTokensResponse.create(tokens);
    }

    public AbstractResponse getToken(String blockhashString, BlockStoreInterface store) throws BlockStoreException {
        List<Token> tokens = new ArrayList<>();
        tokens.add(store.getTokenByBlockHash(Sha256Hash.wrap(blockhashString)));
        return GetTokensResponse.create(tokens);
    }

    public AbstractResponse getWebTokensList(BlockStoreInterface store) throws BlockStoreException {
        List<Token> list = new ArrayList<>(store.getTokenTypeList(TokenType.web.ordinal()));
        return GetTokensResponse.create(list);
    }
    public GetTokensResponse searchTokens(String name, BlockStoreInterface store) throws BlockStoreException {
        List<Token> list = new ArrayList<>(store.getTokensList(name));
        Map<String, BigInteger> map = store.getTokenAmountMap();
        return GetTokensResponse.create(list, map);
    }

    /**
     * All confirmed contract tokens (TokenType.contract). The prediction market
     * contract tokens carry the market config in their key-values, so the app
     * uses this to list markets on the L1-prediction chain.
     */
    public GetTokensResponse searchContractTokens(BlockStoreInterface store) throws BlockStoreException {
        List<Token> list = new ArrayList<>(store.getTokenTypeList(TokenType.contract.ordinal()));
        return GetTokensResponse.create(list, null);
    }

    public GetTokensResponse searchExchangeTokens(String name, BlockStoreInterface store)
            throws BlockStoreException {
        List<Token> list = new ArrayList<>();
        if (name != null && !name.trim().isEmpty()) {
            list.addAll(store.getTokensList(name));
        }
        //Map<String, BigInteger> map = store.getTokenAmountMap();
        return GetTokensResponse.create(list, null);
    }

    /**
     * Search confirmed tokens by name OR token id (case-insensitive substring),
     * capped at 500 results. Used by the wallet's order/balance token selectors.
     */
    public GetTokensResponse searchTokensByNameOrId(String keyword, BlockStoreInterface store)
            throws BlockStoreException {
        return GetTokensResponse.create(store.getTokensByNameOrId(keyword), null);
    }


}
