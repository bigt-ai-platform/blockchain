/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.layer1.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.LockObject;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * <p>
 * A RewardService provides service for create and validate the reward chain.
 * </p>
 */
@Service
public class AVGPriceService {

    @Autowired
    protected BlockStoreService blockGraph;
    @Autowired
    protected ServerConfiguration serverConfiguration;

    @Autowired
    protected NetworkParameters networkParameters;
    @Autowired
    private StoreService storeService;
    @Autowired
    private ScheduleConfiguration scheduleConfiguration;

    private final Logger log = LoggerFactory.getLogger(this.getClass());

    private  final   String  LOCKID = this.getClass().getName();

    /**
     * Scheduled update function that updates the Tangle
     *
     */

    // createReward is time boxed and can run parallel.
    public void startSingleProcessCalAdd() throws BlockStoreException {

        BlockStoreInterface store = storeService.getStore();

        try {
            // log.info("create Reward started");
            LockObject lock = store.selectLockobject(LOCKID);
            boolean canrun = false;
            if (lock == null) {
                store.insertLockobject(new LockObject(LOCKID, System.currentTimeMillis()));
                canrun = true;
            } else if (lock.getLocktime() < System.currentTimeMillis() - 50000L) {
                store.deleteLockobject(LOCKID);
                store.insertLockobject(new LockObject(LOCKID, System.currentTimeMillis()));
                canrun = true;
            } else {
                log.info("AVGPriceService running return:  {}", Utils.dateTimeFormat(lock.getLocktime()));
            }
            if (canrun) {
                store.batchAddAvgPrice();
                store.deleteLockobject(LOCKID);
            }

        } catch (Exception e) {
            log.error("create Reward end  ", e);
            store.deleteLockobject(LOCKID);
        } finally {
            store.close();
        }

    }

}
