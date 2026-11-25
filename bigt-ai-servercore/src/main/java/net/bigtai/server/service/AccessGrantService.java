package net.bigtai.server.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.Address;
import net.bigtai.core.PQKey;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;

@Service
public class AccessGrantService {

    @Autowired
    protected NetworkParameters networkParameters;
    @Autowired
    protected  StoreService storeService;
    
    public void addAccessGrant(String pubKey,BlockStoreInterface store) throws BlockStoreException {
        byte[] buf = Utils.HEX.decode(pubKey);
        PQKey ecKey = PQKey.fromPublicOnly(buf);
        String address = ecKey.toAddress(networkParameters).toBase58(); 
        store.insertAccessGrant(address);
    
    }

    public void deleteAccessGrant(String pubKey,BlockStoreInterface store) throws BlockStoreException 
    {
        byte[] buf = Utils.HEX.decode(pubKey);
        PQKey ecKey = PQKey.fromPublicOnly(buf);
        String address = ecKey.toAddress(networkParameters).toBase58();
        store.deleteAccessGrant(address);
    }

    public int getCountAccessGrantByAddress(String address, BlockStoreInterface store) {
        try {
            return store.getCountAccessGrantByAddress(address);
        } catch (Exception e) {
            return 0;
        }
    }
}
