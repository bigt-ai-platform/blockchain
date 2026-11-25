package net.bigtai.utils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.apps.data.SignedData;
import net.bigtai.core.PQKey;
import net.bigtai.core.KeyValue;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.Token;
import net.bigtai.core.TokenType;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.crypto.ECIESCoder;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.GetBalancesResponse;
import net.bigtai.response.OrderdataResponse;

public class WalletUtil {
    public static void orderMap(OrderdataResponse orderdataResponse, List<MarketOrderItem> orderData,
            NetworkParameters params, String buy, String sell) {
        for (OrderRecord orderRecord : orderdataResponse.getAllOrdersSorted()) {
            MarketOrderItem marketOrderItem = MarketOrderItem.build(orderRecord, orderdataResponse.getTokennames(),
                    params, buy, sell);
            orderData.add(marketOrderItem);

        }
    }

    public static List<MarketOrderItem> resetOrderList(List<MarketOrderItem> orderList) {
        List<MarketOrderItem> list = new ArrayList<MarketOrderItem>();

        Map<String, Map<String, List<MarketOrderItem>>> orderMap = new HashMap<String, Map<String, List<MarketOrderItem>>>();

        for (MarketOrderItem map : orderList) {
            String tokenname = map.getTokenName();
            String type = map.getType();
            if (!orderMap.containsKey(tokenname)) {
                orderMap.put(tokenname, new HashMap<String, List<MarketOrderItem>>());
            }
            if (!orderMap.get(tokenname).containsKey(type)) {
                orderMap.get(tokenname).put(type, new ArrayList<MarketOrderItem>());
            }

            orderMap.get(tokenname).get(type).add(map);
        }
        for (String tokenname : orderMap.keySet()) {
            Map<String, List<MarketOrderItem>> subMap = orderMap.get(tokenname);
            List<MarketOrderItem> buys = subMap.get("buy");
            if (buys != null) {
                Collections.sort(buys, new Comparator<MarketOrderItem>() {
                    @Override
                    public int compare(MarketOrderItem order1, MarketOrderItem order2) {

                        return order2.getPrice().compareTo(order1.getPrice());
                    }
                });
            }

            List<MarketOrderItem> sells = subMap.get("sell");
            if (sells != null) {
                Collections.sort(sells, new Comparator<MarketOrderItem>() {
                    @Override
                    public int compare(MarketOrderItem order1, MarketOrderItem order2) {
                        return order1.getPrice().compareTo(order2.getPrice());
                    }
                });
            }

            if ("BIG".equals(tokenname)) {
                if (buys != null && !buys.isEmpty()) {
                    list.addAll(0, buys);
                    if (sells != null && !sells.isEmpty()) {
                        list.addAll(buys.size(), sells);
                    }
                } else {
                    if (sells != null && !sells.isEmpty()) {
                        list.addAll(0, sells);
                    }
                }

            } else {
                if (buys != null && !buys.isEmpty()) {
                    list.addAll(buys);
                    if (sells != null && !sells.isEmpty()) {
                        list.addAll(sells);
                    }
                } else {
                    if (sells != null && !sells.isEmpty()) {
                        list.addAll(sells);
                    }
                }
            }
        }
        return list;
    }

    /*
     * return all decrypted SignedData list of the given keys and token type
     */
    public static List<SignedDataWithToken> signedTokenList(List<PQKey> userKeys, TokenType tokenType, String serverurl)
            throws Exception {
        List<SignedDataWithToken> signedTokenList = new ArrayList<SignedDataWithToken>();
        List<String> keys = new ArrayList<String>();
        for (PQKey k : userKeys) {
            keys.add(Utils.HEX.encode(k.getPubKeyHash()));
        }
        byte[] response = OkHttp3Util.post(serverurl + ReqCmd.getBalances.name(),
                Json.jsonmapper().writeValueAsString(keys).getBytes());

        GetBalancesResponse balancesResponse = Json.jsonmapper().readValue(response, GetBalancesResponse.class);

        for (UTXO utxo : balancesResponse.getOutputs()) {
            Token token = balancesResponse.getTokennames().get(utxo.getTokenId());
            if (tokenType.ordinal() == token.getTokentype()) {
                signedTokenListAdd(utxo, userKeys, token, signedTokenList);
            }
        }
        return signedTokenList;
    }

    private static void signedTokenListAdd(UTXO utxo, List<PQKey> userkeys, Token token,
            List<SignedDataWithToken> signedTokenList) throws Exception {
        if (token == null || token.getTokenKeyValues() == null) {
            return;
        }
        for (KeyValue kvtemp : token.getTokenKeyValues().getKeyvalues()) {
            PQKey signerKey = getSignedKey(userkeys, kvtemp.getKey());
                if (signerKey != null) {

                    byte[] decryptedPayload = Utils.HEX.decode(kvtemp.getValue());
                    signedTokenList.add(new SignedDataWithToken(new SignedData().parse(decryptedPayload), token));
                    // sdata.verify();
                    break;

            }
        }
    }

    private static PQKey getSignedKey(List<PQKey> userkeys, String pubKey) {
        for (PQKey userkey : userkeys) {
            if (userkey.getPublicKeyAsHex().equals(pubKey)) {
                return userkey;
            }
        }
        return null;
    }

}
