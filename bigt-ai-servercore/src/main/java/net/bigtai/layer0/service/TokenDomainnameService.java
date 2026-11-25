package net.bigtai.layer0.service;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.PQKey;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.PermissionDomainname;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.GetDomainTokenResponse;
import net.bigtai.response.PermissionedAddressesResponse;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.DomainnameUtil;

@Service
public class TokenDomainnameService {

   
 
    @Autowired
    private NetworkParameters networkParameters;

    /**
     * query token type is domainname
     *
     */

    public PermissionedAddressesResponse queryDomainnameTokenPermissionedAddresses(String domainNameBlockHash,BlockStoreInterface store)
            throws BlockStoreException {
        if (domainNameBlockHash.equals(UtilGeneseBlock.createGenesis(networkParameters ) .getHashAsString())) {
            List<MultiSignAddress> multiSignAddresses = new ArrayList<>();
            for (PermissionDomainname permissionDomainname : networkParameters.getPermissionDomainnameList()) {
                PQKey ecKey = permissionDomainname.getOutKey();
                multiSignAddresses.add(new MultiSignAddress("", "", ecKey.getPublicKeyAsHex()));
            }
            return (PermissionedAddressesResponse) PermissionedAddressesResponse
                    .create("", false, multiSignAddresses);
        } else {
            Token token =  store.getTokenByBlockHash(Sha256Hash.wrap(domainNameBlockHash));
            final String domainName = token.getTokenname();

            List<MultiSignAddress> multiSignAddresses = this
                    .queryDomainnameTokenMultiSignAddresses(token.getBlockHash(),store);

            return (PermissionedAddressesResponse) PermissionedAddressesResponse
                    .create(domainName, false, multiSignAddresses);
        }
    }

    /**
     * get domainname token multi sign address
     *
     */
    public List<MultiSignAddress> queryDomainnameTokenMultiSignAddresses(Sha256Hash domainNameBlockHash,BlockStoreInterface store)
            throws BlockStoreException {
        if (domainNameBlockHash.equals(UtilGeneseBlock.createGenesis(networkParameters ).getHash())) {
            List<MultiSignAddress> multiSignAddresses = new ArrayList<>();
            for (PermissionDomainname permissionDomainname : networkParameters.getPermissionDomainnameList()) {
                PQKey ecKey = permissionDomainname.getOutKey();
                multiSignAddresses.add(new MultiSignAddress("", "", ecKey.getPublicKeyAsHex()));
            }
            return multiSignAddresses;
        } else {
            Token token = store.queryDomainnameToken(domainNameBlockHash);
            if (token == null)
                throw new BlockStoreException("token not found");

            final String tokenid = token.getTokenid();
            return store
                    .getMultiSignAddressListByTokenidAndBlockHashHex(tokenid, token.getBlockHash());
        }
    }

    public AbstractResponse queryParentDomainnameBlockHash(String domainname,BlockStoreInterface store) throws BlockStoreException {
        domainname = DomainnameUtil.matchParentDomainname(domainname);
        return queryDomainnameBlockHash(domainname,store);
    }

    public AbstractResponse queryDomainnameBlockHash(String domainname,BlockStoreInterface store) throws BlockStoreException {
        AbstractResponse response;

        if (Utils.isBlank(domainname)) {

            response = GetDomainTokenResponse.createGetDomainBlockHashResponse(Token.genesisToken(networkParameters));
        } else {
            Token token =  store.getTokensByDomainname(domainname);
            if (token == null) {
                throw new BlockStoreException("token domain name not found : " + domainname);
            }

            response = GetDomainTokenResponse.createGetDomainBlockHashResponse(token);
        }
        return response;
    }
}
