package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.base.Stopwatch;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.ImportedFloorValidatorGate;
import net.bigtai.server.service.ValidatorDutyService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.VerifiedFloorFixture;
import net.bigtai.utils.Json;

/**
 * CR-8 (plan §16.31, §16.32): the L0 {@code getValidatorKey} imported-floor
 * diagnostic must be a pure read: it must not increment the gate counters,
 * replace {@code lastDecision()} or change the logged gate state; it must
 * report {@code not-applicable} without a validator key and tolerate missing
 * network parameters. The three response field names are unchanged.
 */
class ValidatorKeyDiagnosticTest {

    private static final long SLOTS = 8L;
    private static final long CL = 10_000L;

    private static TestParams params() {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        return params;
    }

    private static Sha256Hash hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 31 + i + 1);
        }
        return Sha256Hash.wrap(out);
    }

    private static VerifiedFloorFixture youngSnapshotFloor(int seed) throws Exception {
        TestParams params = params();
        return VerifiedFloorFixture.snapshot(params, hash(seed), CL, CL / SLOTS, CL * SLOTS)
                .seed();
    }

    private static HttpServletResponse responseCapturingBody(StringBuilder out) throws Exception {
        HttpServletResponse response = mock(HttpServletResponse.class);
        ServletOutputStream stream = new ServletOutputStream() {
            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setWriteListener(WriteListener writeListener) {
            }

            @Override
            public void write(int b) {
                out.append((char) (b & 0xff));
            }
        };
        when(response.getOutputStream()).thenReturn(stream);
        return response;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException missing) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static DispatcherController controller(ValidatorDutyService dutyService,
            TestParams networkParameters) throws Exception {
        DispatcherController controller = new DispatcherController();
        setField(controller, "validatorDutyService", dutyService);
        setField(controller, "networkParameters", networkParameters);
        return controller;
    }

    private static JsonNode callGetValidatorKey(DispatcherController controller,
            BlockStoreInterface store, StringBuilder body) throws Exception {
        boolean handled = controller.handleLayerSpecific(ReqCmd.getValidatorKey, new byte[0],
                responseCapturingBody(body), Stopwatch.createStarted(), store,
                ReqCmd.getValidatorKey.name());
        assertTrue(handled, "getValidatorKey must be handled");
        JsonNode envelope = Json.jsonmapper().readTree(body.toString());
        String inner = envelope.get("text").asText();
        return Json.jsonmapper().readTree(inner);
    }

    @Test
    void diagnosticReportsNotEvaluatedAndNeverStartsAProbe() throws Exception {
        // V-7: an HTTP poll must never start a probe; before the gate has
        // evaluated, the diagnostic reports not-evaluated.
        VerifiedFloorFixture f = youngSnapshotFloor(70);
        ValidatorDutyService duty = new ValidatorDutyService();
        duty.setValidatorKey(PQKey.createNew());
        DispatcherController controller = controller(duty, params());
        ImportedFloorValidatorGate gate = duty.validatorGate();
        int[] probes = new int[1];
        gate.setReadProbe((st, sl, spe, era, role) -> {
            probes[0]++;
            return null;
        });
        long refusalsBefore = gate.refusalCount();
        long allowancesBefore = gate.allowanceCount();
        ImportedFloorValidatorGate.Decision lastBefore = gate.lastDecision();
        StringBuilder body = new StringBuilder();

        JsonNode result = callGetValidatorKey(controller, f.store(), body);

        assertEquals(false, result.get("validatorDutyAllowed").asBoolean());
        assertEquals("not-evaluated", result.get("validatorDutyGateRole").asText());
        assertTrue(result.get("validatorDutyGateReason").asText().contains("not-evaluated"),
                result.toString());
        assertEquals(-1L, result.get("validatorDutyGateSlot").asLong());
        assertEquals(0, probes[0], "an HTTP diagnostic must never start a probe");
        assertEquals(refusalsBefore, result.get("validatorDutyGateRefusalCount").asLong());
        assertEquals(refusalsBefore, gate.refusalCount(),
                "the diagnostic must not count a gate evaluation");
        assertEquals(allowancesBefore, gate.allowanceCount());
        assertSame(lastBefore, gate.lastDecision(),
                "the diagnostic must not publish a new lastDecision");
        assertEquals(0, f.writes, "the diagnostic must not write the store");
    }

    @Test
    void diagnosticReportsLastEnforcedDecisionWithItsSlot() throws Exception {
        // V-7: with a last enforced decision, the diagnostic reports that
        // decision and its slot without mutating counters or probing again.
        VerifiedFloorFixture f = youngSnapshotFloor(73);
        ValidatorDutyService duty = new ValidatorDutyService();
        duty.setValidatorKey(PQKey.createNew());
        ImportedFloorValidatorGate gate = duty.validatorGate();
        long slot = 77L;
        ImportedFloorValidatorGate.Decision evaluated = gate.evaluate(f.store(), SLOTS, null,
                slot);
        assertTrue(evaluated.refused(), evaluated.reason());
        long refusalsBefore = gate.refusalCount();
        long allowancesBefore = gate.allowanceCount();
        DispatcherController controller = controller(duty, params());
        StringBuilder body = new StringBuilder();

        JsonNode result = callGetValidatorKey(controller, f.store(), body);

        assertEquals(false, result.get("validatorDutyAllowed").asBoolean());
        assertEquals("ATTEST", result.get("validatorDutyGateRole").asText());
        assertEquals(evaluated.reason(), result.get("validatorDutyGateReason").asText());
        assertEquals(evaluated.slot(), result.get("validatorDutyGateSlot").asLong());
        assertEquals(refusalsBefore, result.get("validatorDutyGateRefusalCount").asLong());
        assertEquals(refusalsBefore, gate.refusalCount(),
                "the diagnostic must not count a gate evaluation");
        assertEquals(allowancesBefore, gate.allowanceCount());
        assertSame(evaluated, gate.lastDecision(),
                "the diagnostic must not publish a new lastDecision");
        assertEquals(0, f.writes, "the diagnostic must not write the store");
    }

    @Test
    void diagnosticToleratesNullNetworkParameters() throws Exception {
        VerifiedFloorFixture f = youngSnapshotFloor(71);
        ValidatorDutyService duty = new ValidatorDutyService();
        duty.setValidatorKey(PQKey.createNew());
        DispatcherController controller = controller(duty, null);
        ImportedFloorValidatorGate gate = duty.validatorGate();
        long refusalsBefore = gate.refusalCount();
        StringBuilder body = new StringBuilder();

        JsonNode result = callGetValidatorKey(controller, f.store(), body);

        assertEquals(false, result.get("validatorDutyAllowed").asBoolean());
        assertTrue(result.get("validatorDutyGateReason").asText()
                .contains("network parameters are unavailable"), result.toString());
        assertEquals(refusalsBefore, result.get("validatorDutyGateRefusalCount").asLong());
        assertEquals(refusalsBefore, gate.refusalCount());
        assertEquals(0, f.writes, "the diagnostic must not write the store");
    }

    @Test
    void diagnosticReportsNotApplicableWithoutAValidatorKey() throws Exception {
        VerifiedFloorFixture f = youngSnapshotFloor(72);
        ValidatorDutyService duty = new ValidatorDutyService();
        DispatcherController controller = controller(duty, params());
        ImportedFloorValidatorGate gate = duty.validatorGate();
        long refusalsBefore = gate.refusalCount();
        long allowancesBefore = gate.allowanceCount();
        StringBuilder body = new StringBuilder();

        JsonNode result = callGetValidatorKey(controller, f.store(), body);

        assertEquals(false, result.get("configured").asBoolean());
        assertEquals(false, result.get("validatorDutyAllowed").asBoolean());
        assertTrue(result.get("validatorDutyGateReason").asText().contains("not-applicable"),
                result.toString());
        assertEquals(refusalsBefore, result.get("validatorDutyGateRefusalCount").asLong());
        assertEquals(refusalsBefore, gate.refusalCount());
        assertEquals(allowancesBefore, gate.allowanceCount());
        assertEquals(0, f.writes, "the diagnostic must not write the store");
    }
}
