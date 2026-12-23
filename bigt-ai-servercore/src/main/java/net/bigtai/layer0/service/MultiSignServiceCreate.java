package net.bigtai.layer0.service;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.MultiSign;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.MultiSignBy;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.NoBlockException;
import net.bigtai.exception.VerificationException.InsufficientSignaturesException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;
import net.bigtai.utils.UUIDUtil;

@Service
public class MultiSignServiceCreate {

    @Autowired(required = false)
    protected net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry handlerRegistry;

    private static final Logger log = LoggerFactory.getLogger(MultiSignServiceCreate.class);
    @Autowired
    protected TokenDomainnameService tokenDomainnameService;
    @Autowired
    protected CacheBlockService cacheBlockService;
    @Autowired
    protected CacheBlockPrototypeService cacheBlockPrototypeService;
    @Autowired
    protected ServerConfiguration serverConfiguration;
    @Autowired
    private BlockSaveService blockSaveService;
    @Autowired
    protected ObjectMapper jsonmapper;

    @Autowired
    private NetworkParameters networkParameters;

    public void saveMultiSign(Block block, BlockStoreInterface store) throws Exception {
        try {
            store.beginDatabaseBatchWrite();
            Transaction transaction = block.getTransactions().get(0);
            byte[] buf = transaction.getData();
            TokenInfo tokenInfo = new TokenInfo().parse(buf);
            final Token token = tokenInfo.getToken();

            List<MultiSignAddress> multiSignAddresses = tokenInfo.getMultiSignAddresses();

            multiSignAddresses.addAll(tokenDomainnameService
                    .queryDomainnameTokenMultiSignAddresses(Sha256Hash.wrap(token.getDomainNameBlockHash()), store));

            for (MultiSignAddress multiSignAddress : multiSignAddresses) {
                byte[] pubKey = Utils.HEX.decode(multiSignAddress.getPubKeyHex());
                multiSignAddress.setAddress(PQKey.fromPublicOnly(pubKey).toAddress(networkParameters).toBase58());

                String tokenid = token.getTokenid();
                long tokenindex = token.getTokenindex();
                String address = multiSignAddress.getAddress();
                int count = store.getCountMultiSignAlready(tokenid, tokenindex, address);
                if (count == 0) {
                    MultiSign multiSign = new MultiSign();
                    multiSign.setTokenid(tokenid);
                    multiSign.setTokenindex(tokenindex);
                    multiSign.setAddress(address);
                    multiSign.setBlockbytes(block.bitcoinSerialize());
                    multiSign.setId(UUIDUtil.randomUUID());
                    multiSign.setSign(0);
                    store.saveMultiSign(multiSign);
                }
            }
            if (transaction.getDataSignature() != null) {
                String jsonStr = new String(transaction.getDataSignature());
                MultiSignByRequest multiSignByRequest = Json.jsonmapper().readValue(jsonStr, MultiSignByRequest.class);
                for (MultiSignBy multiSignBy : multiSignByRequest.getMultiSignBies()) {
                    String tokenid = multiSignBy.getTokenid();
                    int tokenindex = (int) multiSignBy.getTokenindex();
                    String address = multiSignBy.getAddress();
                    store.updateMultiSign(tokenid, tokenindex, address, block.bitcoinSerialize(), 1);
                }
            }
            store.updateMultiSignBlockBitcoinSerialize(token.getTokenid(), token.getTokenindex(),
                    block.bitcoinSerialize());
            store.commitDatabaseBatchWrite();
        } catch (Exception e) {
            log.error("", e);
            store.abortDatabaseBatchWrite();
        } finally {
            store.defaultDatabaseBatchWrite();
        }
    }

    public void deleteMultiSign(Block block, BlockStoreInterface store) {
        try {

            Transaction transaction = block.getTransactions().get(0);
            byte[] buf = transaction.getData();
            TokenInfo tokenInfo = new TokenInfo().parse(buf);
            final Token token = tokenInfo.getToken();
            store.deleteMultiSign(token.getTokenid());
        } catch (Exception e) {
            // ignore
        }
    }

    public void signTokenAndSaveBlock(Block block, BlockStoreInterface store) throws Exception {
        try {
            ServiceBaseCheck serviceBase = new ServiceBaseCheck(serverConfiguration, networkParameters, cacheBlockService,
                    jsonmapper, handlerRegistry);
            if (serviceBase.checkFullTokenSolidity(block, 0, true, store) == SolidityState.getSuccessState()) {
                this.saveMultiSign(block, store);
                blockSaveService.saveBlockPermissive(checkBlockPrototype(block, store), store);
                deleteMultiSign(block, store);
            } else {
                this.saveMultiSign(block, store);
            }
        } catch (InsufficientSignaturesException e) {
            this.saveMultiSign(block, store);
        }
    }

    /**
     * Always re-parents onto the CURRENT tips: clients build token-creation
     * blocks locally (possibly with placeholder parents — signatures cover
     * only the transaction), so the server owns the DAG attachment point.
     */
    private Block checkBlockPrototype(Block oldBlock, BlockStoreInterface store)
            throws BlockStoreException, NoBlockException {

        Block block = cacheBlockPrototypeService.getBlockPrototype(store);
        block.setBlockType(oldBlock.getBlockType());
        for (Transaction transaction : oldBlock.getTransactions()) {
            block.addTransaction(transaction);
        }
        return block;
    }
}
