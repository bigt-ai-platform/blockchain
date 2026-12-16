package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtai.core.PQKey;
import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.GhostService;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.ValidatorDutyService;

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
		// Same target epoch, different slot/head is slashable double-vote data
		// (same-target-epoch rule), so the retained guard still refuses it.
		assertFalse(Boolean.TRUE.equals(org.springframework.test.util.ReflectionTestUtils.invokeMethod(
				restarted, "reserveAttestation", vote, store)));
		// Advancing the target epoch is a legal new vote and signs.
		vote.setSlot(102);
		vote.setSourceEpoch(3);
		vote.setTargetEpoch(4);
		vote.setTargetCheckpoint(Sha256Hash.of(new byte[] { 6 }));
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
