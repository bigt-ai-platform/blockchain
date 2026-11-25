package net.bigtai.layer0.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.OutputsMulti;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.core.PayMultiSign;
import net.bigtai.core.PayMultiSignAddress;
import net.bigtai.core.PayMultiSignExt;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.PayMultiSignAddressListResponse;
import net.bigtai.response.PayMultiSignDetailsResponse;
import net.bigtai.response.PayMultiSignListResponse;
import net.bigtai.response.PayMultiSignResponse;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

@Service
public class PayMultiSignService {
 

    @Autowired
    private NetworkParameters networkParameters;

    public AbstractResponse getPayMultiSignDetails(String orderid, BlockStoreInterface store) throws BlockStoreException {
        PayMultiSign payMultiSign =  store.getPayMultiSignWithOrderid(orderid);
        return PayMultiSignDetailsResponse.create(payMultiSign);
    }
 

    public void launchPayMultiSign(byte[] data, BlockStoreInterface store) throws Exception {
        PayMultiSign payMultiSign = convertTransactionDataToPayMultiSign(data);

        String hashhex = payMultiSign.getOutputHashHex();
        long index = payMultiSign.getOutputindex();
        List<OutputsMulti> outputsMultis =  store.queryOutputsMultiByHashAndIndex(Utils.HEX.decode(hashhex), index);

        if (outputsMultis.isEmpty()) {
            throw new BlockStoreException("multisignaddress list is empty");
        }
        // check param
         store.insertPayPayMultiSign(payMultiSign);
        int i = 0;
        for (OutputsMulti outputsMulti : outputsMultis) {
            PayMultiSignAddress payMultiSignAddress = new PayMultiSignAddress();
            payMultiSignAddress.setOrderid(payMultiSign.getOrderid());
            payMultiSignAddress.setSign(0);
            payMultiSignAddress.setPubKey(outputsMulti.getToAddress());
            payMultiSignAddress.setSignIndex(i);
             store.insertPayMultiSignAddress(payMultiSignAddress);
            i++;
        }
    }

 
    public AbstractResponse payMultiSign(Map<String, Object> request, BlockStoreInterface store) throws Exception {
        String orderid = (String) request.get("orderid");

        PayMultiSign payMultiSign_ =  store.getPayMultiSignWithOrderid(orderid);

        List<PayMultiSignAddress> payMultiSignAddresses_ =  store.getPayMultiSignAddressWithOrderid(orderid);
        HashMap<String, PayMultiSignAddress> payMultiSignAddresseRes = new HashMap<>();
        for (PayMultiSignAddress payMultiSignAddress : payMultiSignAddresses_)
            payMultiSignAddresseRes.put(payMultiSignAddress.getPubKey(), payMultiSignAddress);
        if (payMultiSignAddresseRes.isEmpty()) {
            throw new BlockStoreException("pay multisign addresse res is empty");
        }

        String pubKey0 = (String) request.get("pubKey");
        String address0 = PQKey.fromPublicOnly(Utils.HEX.decode(pubKey0)).toAddress(networkParameters).toHex();
        if (!payMultiSignAddresseRes.containsKey(address0)) {
            throw new BlockStoreException("pay multisign addresse list is empty");
        }

        Transaction transaction = networkParameters.getDefaultSerializer()
                .makeTransaction(payMultiSign_.getBlockhash());

        byte[] pubKey = Utils.HEX.decode(pubKey0);
        byte[] data = transaction.getHash().getBytes();
        byte[] signature = Utils.HEX.decode((String) request.get("signature"));
        boolean success = PQScriptUtils.verifyPQ(pubKey, signature, Sha256Hash.wrap(data));
        if (!success) {
            throw new BlockStoreException("multisign signature error");
        }

        byte[] signInputData = Utils.HEX.decode((String) request.get("signInputData"));
         store.updatePayMultiSignAddressSign(orderid, address0, 1, signInputData);

        int count = store.getCountPayMultiSignAddressStatus(orderid);
        if (payMultiSign_.getMinsignnumber() <= count) {
            return PayMultiSignResponse.create(true);
        } else {
            return PayMultiSignResponse.create(false);
        }
    }

    private PayMultiSign convertTransactionDataToPayMultiSign(byte[] data) throws Exception {
        String jsonStr = new String(data);
        PayMultiSign payMultiSign = Json.jsonmapper().readValue(jsonStr, PayMultiSign.class);
        payMultiSign.setBlockhash(Utils.HEX.decode(payMultiSign.getBlockhashHex()));
        return payMultiSign;
    }

    public AbstractResponse getPayMultiSignList(List<String> pubKeys, BlockStoreInterface store) throws BlockStoreException {
        List<PayMultiSign> payMultiSigns = store.getPayMultiSignList(pubKeys);
        List<PayMultiSignExt> payMultiSignExts = new ArrayList<>();
        for (PayMultiSign payMultiSign : payMultiSigns) {
            PayMultiSignExt payMultiSignExt = new PayMultiSignExt();
            payMultiSignExt.setAmount(payMultiSign.getAmount());
            payMultiSignExt.setBlockhash(payMultiSign.getBlockhash());
            payMultiSignExt.setBlockhashHex(payMultiSign.getBlockhashHex());
            payMultiSignExt.setMinsignnumber(payMultiSign.getMinsignnumber());
            payMultiSignExt.setOrderid(payMultiSign.getOrderid());
            payMultiSignExt.setToaddress(payMultiSign.getToaddress());
            payMultiSignExt.setTokenid(payMultiSign.getTokenid());
            payMultiSignExt.setOutputHashHex(payMultiSign.getOutputHashHex());
            payMultiSignExt.setOutputindex(  payMultiSign.getOutputindex());
            payMultiSignExt.setSign(payMultiSign.getSign());
            payMultiSignExt.setRealSignnumber(payMultiSign.getSigncount());
            payMultiSignExts.add(payMultiSignExt);
        }
        return PayMultiSignListResponse.create(payMultiSignExts);
    }

    public AbstractResponse getPayMultiSignAddressList(String orderid, BlockStoreInterface store) throws BlockStoreException {
        List<PayMultiSignAddress> payMultiSignAddresses =  store.getPayMultiSignAddressWithOrderid(orderid);
        return PayMultiSignAddressListResponse.create(payMultiSignAddresses);
    }
}
