package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.evm.EVMTxReceipt;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.layer1.service.EVMQueryService;
import net.bigtai.response.ErrorResponse;
import net.bigtai.server.data.TransientCheckException;

/**
 * R10/Phase 3a: the EVM JSON-RPC endpoint returns the same deterministic
 * pruned-history / defer error codes instead of a null receipt or string-only
 * ambiguity.
 */
class EVMControllerPrunedHistoryTest {

    private static EVMController controller(EVMQueryService query) throws Exception {
        EVMController controller = new EVMController();
        Field field = EVMController.class.getDeclaredField("evmQueryService");
        field.setAccessible(true);
        field.set(controller, query);
        return controller;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> errorMap(Map<String, Object> result) {
        Object error = result.get("error");
        assertTrue(error instanceof Map, "error must be a structured {code,message}");
        return (Map<String, Object>) error;
    }

    @Test
    void prunedReceiptReturnsDeterministicErrorCode() throws Exception {
        EVMQueryService query = new EVMQueryService() {
            @Override
            public EVMTxReceipt getReceipt(String contractTokenid, String evmBlockHashHex)
                    throws BlockStoreException, PrunedHistoryException {
                throw new PrunedHistoryException("receipt", evmBlockHashHex, 100L);
            }
        };
        EVMController controller = controller(query);
        Map<String, Object> response = controller.rpc(Map.of(
                "method", "getReceipt", "params", List.of("token", "abc"), "id", 1));
        Map<String, Object> error = errorMap(response);
        assertEquals(ErrorResponse.PRUNED_HISTORY, error.get("code"));
        assertEquals("pruned history: receipt abc is below retained floor 100",
                error.get("message"));
    }

    @Test
    void deferredReceiptUsesDistinctDeferCode() throws Exception {
        EVMQueryService query = new EVMQueryService() {
            @Override
            public EVMTxReceipt getReceipt(String contractTokenid, String evmBlockHashHex)
                    throws BlockStoreException, PrunedHistoryException {
                throw new TransientCheckException("state unavailable");
            }
        };
        EVMController controller = controller(query);
        Map<String, Object> response = controller.rpc(Map.of(
                "method", "getReceipt", "params", List.of("token", "abc"), "id", 2));
        Map<String, Object> error = errorMap(response);
        assertEquals(ErrorResponse.HISTORY_DEFERRED, error.get("code"));
        assertEquals("history deferred: state unavailable", error.get("message"));
    }

    @Test
    void ordinaryRpcErrorRemainsDistinct() throws Exception {
        EVMController controller = controller(new EVMQueryService());
        Map<String, Object> response = controller.rpc(Map.of(
                "method", "noSuchMethod", "params", List.of(), "id", 3));
        Map<String, Object> error = errorMap(response);
        assertEquals(100, error.get("code"));
        assertTrue(String.valueOf(error.get("message")).contains("unknown EVM RPC method"));
    }
}
