package net.bigtai.server.service;

import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.SubtangleResponse;
import net.bigtai.server.data.SubtangleStatus;
import net.bigtai.store.BlockStoreInterface;

@Service
public class SubtanglePermissionService {

  

    public boolean savePubkey(String pubkey, String signHex, BlockStoreInterface store) throws BlockStoreException {
        PQKey key = PQKey.fromPublicOnly(Utils.HEX.decode(pubkey));

        byte[] signOutput = Utils.HEX.decode(signHex);
        boolean flag = net.bigtai.crypto.pq.PQScriptUtils.verifyPQ(key.getPubKey(), signOutput, Sha256Hash.ZERO_HASH);
        if (flag) {
            store.deleteSubtanglePermission(pubkey);
            store.insertSubtanglePermission(pubkey, "", SubtangleStatus.wait);
        }
        return flag;

    }

    public void updateSubtanglePermission(String pubkey, String signHex, String userdataPubkey, String status, BlockStoreInterface store)
            throws BlockStoreException {

            store.updateSubtanglePermission(pubkey, userdataPubkey, status);
 

    }

    public AbstractResponse getSubtanglePermissionList(List<String> pubkeys, BlockStoreInterface store) throws BlockStoreException {

        List<Map<String, String>> maps = store.getSubtanglePermissionListByPubkeys(pubkeys);
        return SubtangleResponse.createUserDataResponse(maps);
    }

    public AbstractResponse getAllSubtanglePermissionList(  BlockStoreInterface store) throws BlockStoreException {

        List<Map<String, String>> maps = store.getAllSubtanglePermissionList();
        return SubtangleResponse.createUserDataResponse(maps);
    }

    public AbstractResponse getSubtanglePermissionList(String pubkey, BlockStoreInterface store) throws BlockStoreException {

        List<Map<String, String>> maps = store.getSubtanglePermissionListByPubkey(pubkey);
        return SubtangleResponse.createUserDataResponse(maps);
    }
}
