package net.bigtangle.l1.ordermatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import com.google.common.base.Stopwatch;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;

import net.bigtangle.core.ContractExecutionResult;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.l1.prediction.contract.PredictionState;
import net.bigtangle.l1.contract.data.Contractresult;
import net.bigtangle.l1.contract.store.ContractBlockStore;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.params.ReqCmd;
import net.bigtangle.utils.Json;

class OrderMatchDispatcherPredictionTest {
    @Test
    void serializesStateThroughDispatcher() throws Exception {
        Map<?, ?> body = dispatch(checkpoint("market", true, PredictionState.FINAL, "yes-token"));
        assertEquals(true, body.get("confirmed"));
        assertEquals("yes-token", ((Map<?, ?>) body.get("state")).get("outcome"));
    }

    @Test
    void preservesNullStateAndUnresolvedOutcomeInJson() throws Exception {
        Map<?, ?> missing = dispatch(null);
        assertEquals(true, missing.containsKey("state"));
        assertNull(missing.get("state"));
        Map<?, ?> open = (Map<?, ?>) dispatch(checkpoint("market", true, PredictionState.OPEN, null)).get("state");
        assertEquals(true, open.containsKey("outcome"));
        assertNull(open.get("outcome"));
    }

    private Map<?, ?> dispatch(Contractresult checkpoint) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ServletOutputStream output = new ServletOutputStream() {
            @Override public boolean isReady() { return true; }
            @Override public void setWriteListener(WriteListener listener) { }
            @Override public void write(int value) { bytes.write(value); }
        };
        HttpServletResponse response = (HttpServletResponse) Proxy.newProxyInstance(
                HttpServletResponse.class.getClassLoader(), new Class<?>[] { HttpServletResponse.class },
                (proxy, method, args) -> method.getName().equals("getOutputStream") ? output : null);
        assertEquals(true, new OrderMatchDispatcherController().handleLayerSpecific(ReqCmd.getPredictionState,
                "{\"contractTokenid\":\"market\"}".getBytes(StandardCharsets.UTF_8), response,
                Stopwatch.createStarted(), store(checkpoint),
                "getPredictionState"));
            return Json.jsonmapper().readValue(bytes.toByteArray(), Map.class);
    }

    private BlockStoreInterface store(Contractresult result) {
        return (BlockStoreInterface) Proxy.newProxyInstance(ContractBlockStore.class.getClassLoader(),
                new Class<?>[] { ContractBlockStore.class }, (proxy, method, args) -> {
                    assertEquals("getMaxConfirmedContractresult", method.getName());
                    assertEquals("market", args[0]);
                    return result;
                });
    }

    private Contractresult checkpoint(String contractid, boolean confirmed, String status, String outcome) {
        PredictionState state = PredictionState.fresh();
        state.initialized = true;
        state.status = status;
        state.outcome = outcome;
        ContractExecutionResult execution = new ContractExecutionResult(contractid, Sha256Hash.ZERO_HASH, null,
                Sha256Hash.ZERO_HASH, Set.of(), Set.of(), 1, null, Set.of(), 3);
        execution.setExtraData(state.toBytes());
        return new Contractresult(Sha256Hash.ZERO_HASH, confirmed, false, Sha256Hash.ZERO_HASH, null,
                execution.toByteArray(), contractid, 3, 3, 1);
    }

    @Test
    void exposesConfirmedOutcomeAndCheckpoint() throws Exception {
        Map<String, Object> response = OrderMatchDispatcherController.predictionState("market",
                store(checkpoint("market", true, PredictionState.FINAL, "yes-token")));
        assertEquals(true, response.get("confirmed"));
        assertEquals("market", response.get("contractTokenid"));
        assertEquals(3L, response.get("chainlength"));
        Map<?, ?> state = (Map<?, ?>) response.get("state");
        assertEquals("FINAL", state.get("status"));
        assertEquals("yes-token", state.get("outcome"));
    }

    @Test
    void doesNotAdvancePendingState() throws Exception {
        Map<?, ?> response = OrderMatchDispatcherController.predictionState("market",
                store(checkpoint("market", true, PredictionState.PENDING, null)));
        assertEquals("PENDING", ((Map<?, ?>) response.get("state")).get("status"));
    }

    @Test
    void doesNotExposeMissingOrUnconfirmedState() throws Exception {
        for (Contractresult result : new Contractresult[] { Contractresult.firstContractresult(),
                checkpoint("market", false, PredictionState.FINAL, "yes-token") }) {
            Map<?, ?> response = OrderMatchDispatcherController.predictionState("market", store(result));
            assertEquals(false, response.get("confirmed"));
            assertNull(response.get("state"));
        }
    }

    @Test
    void rejectsMismatchedAndCorruptCheckpoints() {
        assertThrows(IllegalStateException.class, () -> OrderMatchDispatcherController.predictionState("market",
                store(checkpoint("other", true, PredictionState.FINAL, "yes-token"))));
        Contractresult corrupt = checkpoint("market", true, PredictionState.FINAL, "yes-token");
        corrupt.setContractExecutionResult(new byte[] { 0 });
        assertThrows(Exception.class, () -> OrderMatchDispatcherController.predictionState("market", store(corrupt)));
    }

    @Test
    void requiresContractId() {
        assertThrows(IllegalArgumentException.class,
                () -> OrderMatchDispatcherController.predictionState("", store(null)));
    }
}