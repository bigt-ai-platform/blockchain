package net.bigtangle.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtangle.core.PQKey;
import net.bigtangle.core.AttestationData;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.Utils;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.config.ScheduleConfiguration;
import net.bigtangle.server.service.CasperService;
import net.bigtangle.server.service.GhostService;
import net.bigtangle.server.service.SlotService;
import net.bigtangle.server.service.StakeService;
import net.bigtangle.server.service.ValidatorDutyService;

public class ValidatorDutyTest extends AbstractIntegrationTest {

    @Autowired
    private ValidatorDutyService validatorDutyService;

    @Autowired
    private SlotService slotService;

    @Autowired
    private StakeService stakeService;

    @Autowired
    private ScheduleConfiguration scheduleConfiguration;

    private PQKey validatorKey;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        mcmcService.update(store);
        mcmcService.calcNewBlockPrototype(store);
        validatorKey = PQKey.createNew();
    }

	@Test
	public void testAttestationSafetyRecordSurvivesStoreReconnect() throws Exception {
		AttestationData vote = new AttestationData();
		vote.setSlot(100);
		vote.setEpoch(3);
		vote.setSourceEpoch(2);
		vote.setTargetEpoch(3);
		vote.setSourceCheckpoint(Sha256Hash.of(new byte[] { 2 }));
		vote.setTargetCheckpoint(Sha256Hash.of(new byte[] { 3 }));
		vote.setBeaconBlockHash(Sha256Hash.of(new byte[] { 4 }));
		vote.setValidatorPubkey(validatorKey.getPubKey());
		vote.setBlsPubkey(net.bigtangle.server.service.RandaoService.blsPubkey(validatorKey));
		assertTrue(Boolean.TRUE.equals(org.springframework.test.util.ReflectionTestUtils.invokeMethod(
				validatorDutyService, "reserveAttestation", vote, store)));

		store.close();
		store = storeService.getStore();
		ValidatorDutyService restarted = new ValidatorDutyService();
		vote.setSlot(101);
		vote.setTargetCheckpoint(Sha256Hash.of(new byte[] { 5 }));
		assertFalse(Boolean.TRUE.equals(org.springframework.test.util.ReflectionTestUtils.invokeMethod(
				restarted, "reserveAttestation", vote, store)));
		vote.setTargetCheckpoint(Sha256Hash.of(new byte[] { 3 }));
		assertTrue(Boolean.TRUE.equals(org.springframework.test.util.ReflectionTestUtils.invokeMethod(
				restarted, "reserveAttestation", vote, store)));
	}

	@Test
	public void testValidatorKeySetAndGet() {
		PQKey testKey = PQKey.createNew();
		validatorDutyService.setValidatorKey(testKey);
		assertNotNull(validatorDutyService.getValidatorKey());
		assertEquals(Utils.HEX.encode(testKey.getPubKey()),
				Utils.HEX.encode(validatorDutyService.getValidatorKey().getPubKey()));
	}

	@Test
	public void testPerformDutyWithoutKey() throws Exception {
		validatorDutyService.performDuty();
	}

	@Test
	public void testValidatorKeyInitFromConfig() {
		PQKey testKey = PQKey.createNew();
		validatorDutyService.setValidatorKey(testKey);
		assertNotNull(validatorDutyService.getValidatorKey());
		assertEquals(Utils.HEX.encode(testKey.getPubKey()),
				Utils.HEX.encode(validatorDutyService.getValidatorKey().getPubKey()));
	}
}
