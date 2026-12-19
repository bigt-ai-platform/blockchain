package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.response.AbstractResponse;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * M4 of {@code plan/l0-consensus-review-2026-12-01.md}.
 *
 * <p>The Layer-0 admin stake mutations ({@code stakeDeposit},
 * {@code activateValidator}, {@code processWithdrawal}, {@code setValidatorKey})
 * were guarded by the {@code X-Api-Key} header only when
 * {@code server.apiKey} happened to be configured. On a node without that key
 * — the default — any client could stake, activate or withdraw. The guard is now
 * fail-closed: a sensitive command is refused unless the admin credential is
 * presented (or, in a permissioned deployment, the configured admin identity
 * already authenticated by the session check).
 */
public class AdminStakeAuthTest {

    @Test
    public void anUnauthenticatedStakeMutationIsRejectedWhenNoApiKeyIsConfigured() throws Exception {
        Harness harness = new Harness(null, false);

        harness.dispatch(ReqCmd.activateValidator);

        assertEquals(403, harness.errorCode().intValue(),
                "M4: without a configured admin credential the endpoint must refuse the call");
        assertFalse(harness.handlerInvoked,
                "M4: a rejected call must never reach the stake mutation");
    }

    @Test
    public void aStakeMutationRequiresTheConfiguredAdminCredential() throws Exception {
        Harness harness = new Harness("admin-secret", false);

        harness.dispatch(ReqCmd.stakeDeposit);
        assertEquals(403, harness.errorCode().intValue(), "M4: a missing API key is rejected");
        assertFalse(harness.handlerInvoked, "M4: no mutation without the credential");

        harness.reset();
        harness.header = "wrong-key";
        harness.dispatch(ReqCmd.processWithdrawal);
        assertEquals(403, harness.errorCode().intValue(), "M4: a wrong API key is rejected");
        assertFalse(harness.handlerInvoked, "M4: no mutation without the credential");

        harness.reset();
        harness.header = "admin-secret";
        harness.dispatch(ReqCmd.stakeDeposit);
        assertNull(harness.response, "M4: the authorized call is accepted");
        assertTrue(harness.handlerInvoked, "M4: the authorized call reaches the mutation");
    }

    @Test
    public void aNonSensitiveReadStillWorksWithoutTheAdminCredential() throws Exception {
        Harness harness = new Harness(null, false);

        harness.dispatch(ReqCmd.getValidators);

        assertNull(harness.response, "M4: a read-only command is not gated by the admin credential");
        assertTrue(harness.handlerInvoked);
    }

    @Test
    public void aDirectLocalOperatorCallIsAllowedWithoutAKey() throws Exception {
        Harness harness = new Harness(null, false);
        harness.remoteAddr = "127.0.0.1";

        harness.dispatch(ReqCmd.activateValidator);

        assertNull(harness.response, "M4: the local operator keeps the un-keyed local surface");
        assertTrue(harness.handlerInvoked);
    }

    @Test
    public void mutatingAdminCommandsRequireTheAdminCredentialToo() throws Exception {
        for (ReqCmd command : new ReqCmd[] { ReqCmd.regSubtangle, ReqCmd.updateSubtangle,
                ReqCmd.adjustHeight, ReqCmd.addAccessGrant, ReqCmd.deleteAccessGrant }) {
            Harness harness = new Harness(null, false);
            harness.dispatch(command);
            assertEquals(403, harness.errorCode().intValue(),
                    "2026-12-22 item 29: " + command + " must require the admin credential");
            assertFalse(harness.handlerInvoked,
                    "rejected " + command + " must never reach the mutation");
        }
    }

    /** Minimal controller: records whether the layer-specific mutation ran. */
    private static final class Harness {
        final ServerConfiguration configuration = new ServerConfiguration();
        final StoreService storeService = mock(StoreService.class);
        final BlockStoreInterface store = mock(BlockStoreInterface.class);
        String header;
        String remoteAddr = "203.0.113.9";
        AbstractResponse response;
        boolean handlerInvoked;

        Harness(String apiKey, boolean permissioned) throws Exception {
            configuration.setApiKey(apiKey);
            configuration.setPermissioned(permissioned);
            configuration.setServiceReady(true);
            when(storeService.getStore()).thenReturn(store);
        }

        void reset() {
            response = null;
            handlerInvoked = false;
        }

        Integer errorCode() {
            assertNotNull(response, "expected a response for the refused command");
            return response.getErrorcode();
        }

        void dispatch(ReqCmd command) throws Exception {
            HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getHeader("X-Api-Key")).thenReturn(header);
            when(request.getHeader("X-FORWARDED-FOR")).thenReturn(null);
            when(request.getRemoteAddr()).thenReturn(remoteAddr);
            HttpServletResponse servletResponse = mock(HttpServletResponse.class);

            BaseDispatcherController controller = new BaseDispatcherController() {
                @Override
                protected String getChainName() {
                    return "test";
                }

                @Override
                protected boolean handleLayerSpecific(ReqCmd reqCmd, byte[] bodyByte, HttpServletResponse response,
                        Stopwatch watch, BlockStoreInterface blockStore, String reqCmdName) {
                    handlerInvoked = true;
                    return true;
                }

                @Override
                public void outPrintJSONString(HttpServletResponse response, AbstractResponse body, Stopwatch watch,
                        String reqCmd) {
                    Harness.this.response = body;
                }
            };
            controller.networkParameters = TestParams.get();
            controller.serverConfiguration = configuration;
            controller.storeService = storeService;
            controller.processDo(command.name(), new byte[0], servletResponse, request);
        }
    }
}
