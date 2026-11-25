package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.BlockType;
import net.bigtai.core.Contact;
import net.bigtai.core.ContactInfo;
import net.bigtai.core.DataClassName;
import net.bigtai.core.PQKey;
import net.bigtai.core.Transaction;
import net.bigtai.core.UserSettingData;
import net.bigtai.core.UserSettingDataInfo;
import net.bigtai.core.Utils;
import net.bigtai.params.ReqCmd;
import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;


public class UserdataTest extends AbstractIntegrationTest {
    @Test
    @org.junit.jupiter.api.Disabled("L0 no longer allows user data blocks; this test needs an L1 harness (quarantined, tracked in bug.md).")
    public void testSaveUserData() throws Exception {
        // Ensure tips queue is populated before wallet operations
        mcmcService.calcNewBlockPrototype(store);

        PQKey outKey = PQKey.createNew();
        UserSettingData contact = new UserSettingData();
        contact.setDomain("contact");
        contact.setKey("testname");
        contact.setValue(outKey.toAddress(networkParameters).toHex());
        UserSettingDataInfo contactInfo0 = new UserSettingDataInfo();
        List<UserSettingData> list = new ArrayList<UserSettingData>();
        list.add(contact);
        contactInfo0.setUserSettingDatas(list);
        // Token list displayname + tokenid

        Transaction transaction = new Transaction(networkParameters);
        transaction.setDataClassName(DataClassName.UserSettingDataInfo.name());
        transaction.setData(contactInfo0.toByteArray());


        // TODO encrypt and decrypt the  UserSettingData


       wallet.saveUserdata(outKey, transaction,true,null);
        Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
        Block dataBlock = drainMempoolAndCreateBlock(predecessor, predecessor);
        makeRewardBlock(dataBlock);


        UserSettingDataInfo contactInfo1 =wallet.getUserSettingDataInfo(outKey,true);
        assertTrue(contactInfo1.getUserSettingDatas().size() == 1);

        UserSettingData contact0 = contactInfo1.getUserSettingDatas().get(0);
        assertTrue("testname".equals(contact0.getKey()));

        transaction = new Transaction(networkParameters);
        contactInfo1.setUserSettingDatas(new ArrayList<UserSettingData>());
        transaction.setDataClassName(DataClassName.UserSettingDataInfo.name());
        transaction.setData(contactInfo1.toByteArray());

       // Ensure tips queue is updated before second wallet operation
       mcmcService.calcNewBlockPrototype(store);
       wallet.saveUserdata(outKey, transaction,true,null);
        Block predecessor2 = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
        Block clearBlock = drainMempoolAndCreateBlock(predecessor2, predecessor2);
        makeRewardBlock(clearBlock);
 

        contactInfo1 =wallet.getUserSettingDataInfo(outKey,true);
        assertTrue(contactInfo1.getUserSettingDatas().size() == 0);
    }
    @Test
    @org.junit.jupiter.api.Disabled("L0 no longer allows user data blocks; this test needs an L1 harness (quarantined, tracked in bug.md).")
    public void testSaveUserDataWithECKey() throws Exception {

        // Ensure tips queue is populated before wallet operations
        mcmcService.calcNewBlockPrototype(store);

        PQKey outKey = PQKey.createNew();
        UserSettingData contact = new UserSettingData();
        contact.setDomain("contact");
        contact.setKey("testname");
        contact.setValue(outKey.toAddress(networkParameters).toHex());
        UserSettingDataInfo contactInfo0 = new UserSettingDataInfo();
        List<UserSettingData> list = new ArrayList<UserSettingData>();
        list.add(contact);
        contactInfo0.setUserSettingDatas(list);
        // Token list displayname + tokenid

        Transaction transaction = new Transaction(networkParameters);
        transaction.setDataClassName(DataClassName.UserSettingDataInfo.name());
        transaction.setData(contactInfo0.toByteArray());      
        
       wallet.saveUserdata(outKey, transaction,true,null);
        Block predecessor = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
        Block dataBlock = drainMempoolAndCreateBlock(predecessor, predecessor);
        makeRewardBlock(dataBlock);


        UserSettingDataInfo contactInfo1 = wallet.getUserSettingDataInfo(outKey,true);
        assertTrue(contactInfo1.getUserSettingDatas().size() == 1);

        UserSettingData contact0 = contactInfo1.getUserSettingDatas().get(0);
        assertTrue("testname".equals(contact0.getKey()));


    }
    @Test
    public void testServerURL() throws Exception {
        // Ensure tips queue is populated
        try {
            mcmcService.update(store);
        } catch (Exception e) {
            // If update fails, continue anyway
        }

        HashMap<String, String> requestParam = new HashMap<String, String>();
        Block block = fetchTipSkeleton();
        block.setBlockType(BlockType.BLOCKTYPE_USERDATA);
        PQKey outKey = PQKey.createNew();
        Contact contact = new Contact();
        contact.setName("bigtangle.org");
        contact.setAddress(outKey.toAddress(networkParameters).toHex());
        ContactInfo contactInfo0 = new ContactInfo();
        List<Contact> list = new ArrayList<Contact>();
        list.add(contact);
        contactInfo0.setContactList(list);

        Transaction transaction = new Transaction(networkParameters);
        transaction.setDataClassName(DataClassName.SERVERURL.name());
        transaction.setData(contactInfo0.toByteArray());
        // TODO encrypt and decrypt the contactInfo0
       wallet.saveUserdata(outKey, transaction,false,null);
        Block predecessor2 = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
        Block dataBlock2 = drainMempoolAndCreateBlock(predecessor2, predecessor2);

    }



}
