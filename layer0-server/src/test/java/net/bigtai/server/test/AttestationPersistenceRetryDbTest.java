package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtai.core.AttestationData;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.BlockStoreInterface;

/**
 * PostgreSQL regression: a transient store write failure in {@code processVote}
 * must not advance the in-memory latest-slot dedupe. Otherwise Kafka/gossip
 * re-delivery hits the duplicate early-return and the vote is never persisted.
 */
public class AttestationPersistenceRetryDbTest extends AbstractIntegrationTest {

    @Autowired
    private CasperService casperService;

    @Autowired
    private StakeService stakeService;

    @Autowired
    private SlotService slotService;

    private PQKey validatorKey;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        mcmcService.update(store);
        mcmcService.calcNewBlockPrototype(store);
        validatorKey = PQKey.createNew();
    }

    private void signAttestation(PQKey key, AttestationData att) {
        long spe = networkParameters.getSlotsPerEpoch();
        att.setSlot(AttestationData.assignedSlot(key.getPubKey(), att.getSlot() / spe, spe));
        AttestationSigner.sign(att, key, networkParameters);
    }

    @Test
    public void failedVoteWriteDoesNotDropTheRedeliveredVote() throws Exception {
        long slot = slotService.getCurrentSlot();
        AttestationData att = new AttestationData();
        att.setSlot(slot);
        att.setEpoch(slot / networkParameters.getSlotsPerEpoch());
        att.setSourceEpoch(0);
        att.setTargetEpoch(SlotService.currentChainEpoch(store, networkParameters.getSlotsPerEpoch()));
        att.setBeaconBlockHash(Sha256Hash.of("beacon-retry".getBytes()));
        att.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att);

        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE, validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        String voteKey = "vote_" + net.bigtai.core.Utils.HEX.encode(validatorKey.getPubKey());
        AtomicBoolean failOnce = new AtomicBoolean(true);
        BlockStoreInterface failing = (BlockStoreInterface) Proxy.newProxyInstance(
                BlockStoreInterface.class.getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if ("savePosState".equals(method.getName()) && args != null && args.length == 3
                            && "casper".equals(args[0]) && voteKey.equals(args[1])
                            && failOnce.compareAndSet(true, false)) {
                        throw new BlockStoreException("transient vote write failure");
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });

        assertThrows(Exception.class, () -> casperService.processVote(att, failing),
                "the first attempt must surface the transient write failure");
        assertTrue(casperService.processVote(att, failing),
                "re-delivery must be processed rather than dropped as a duplicate");
        assertNotNull(store.getPosState("casper", voteKey),
                "the retried vote must reach durable pos state");
    }
}
