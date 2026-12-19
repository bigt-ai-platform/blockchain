package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.OkResponse;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.SlashingService;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * 2026-12-22 review item: the unauthenticated {@code submitSlashingProof}
 * endpoint verified both PQ signatures before checking whether the same proof
 * had already been submitted. A duplicate must be rejected before any
 * verification call, and a failed submission must release its claim so a
 * genuine retry still works.
 */
class SlashingProofDedupTest {

    private static void inject(Object target, String name, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field f = type.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException missing) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static AttestationData attestation(byte[] pubkey) {
        AttestationData att = new AttestationData();
        att.setValidatorPubkey(pubkey);
        att.setBeaconBlockHash(Sha256Hash.of("slashing-proof-dedup-head".getBytes(StandardCharsets.UTF_8)));
        return att;
    }

    private static final class Harness {
        final AtomicReference<AbstractResponse> response = new AtomicReference<>();
        final DispatcherController controller = new DispatcherController() {
            @Override
            public void outPrintJSONString(HttpServletResponse httpResponse, AbstractResponse body,
                    Stopwatch watch, String reqCmd) {
                response.set(body);
            }
        };
        final CasperService casper = mock(CasperService.class);
        final SlashingService slashing = mock(SlashingService.class);
        final StakeService stake = mock(StakeService.class);
        final BlockStoreInterface store = mock(BlockStoreInterface.class);

        Harness() throws Exception {
            inject(controller, "casperService", casper);
            inject(controller, "slashingService", slashing);
            inject(controller, "stakeService", stake);
            when(casper.verifyAttestation(any())).thenReturn(true);
        }

        void dispatch(AttestationData a, AttestationData b) throws Exception {
            java.util.Map<String, Object> request = new java.util.HashMap<>();
            request.put("attestation1", a);
            request.put("attestation2", b);
            byte[] body = Json.jsonmapper().writeValueAsString(request).getBytes(StandardCharsets.UTF_8);
            controller.handleLayerSpecific(ReqCmd.submitSlashingProof, body,
                    mock(HttpServletResponse.class), Stopwatch.createStarted(), store,
                    ReqCmd.submitSlashingProof.name());
        }
    }

    @Test
    void aDuplicateProofIsRejectedBeforeSignatureVerification() throws Exception {
        Harness harness = new Harness();
        when(harness.slashing.claimProof(any(), any())).thenReturn(false);
        byte[] pubkey = new byte[] { 1, 2, 3 };

        harness.dispatch(attestation(pubkey), attestation(pubkey));

        verify(harness.casper, never()).verifyAttestation(any());
        verify(harness.stake, never()).submitSlashing(any(), any(), any());
        assertNotNull(harness.response.get());
        assertTrue(harness.response.get() instanceof OkResponse,
                "a duplicate already-handled proof returns the idempotent ok response");
    }

    @Test
    void aFailedSubmissionReleasesTheProofClaim() throws Exception {
        Harness harness = new Harness();
        when(harness.slashing.claimProof(any(), any())).thenReturn(true);
        byte[] pubkey = new byte[] { 4, 5, 6 };

        harness.dispatch(attestation(pubkey), attestation(pubkey));

        // The dummy pair is not slashable, so the handler returns 400 and must
        // release the claim so a genuine retry is not blocked.
        verify(harness.slashing).releaseProof(any(), any());
        verify(harness.stake, never()).submitSlashing(any(), any(), any());
    }

    @Test
    void mismatchedValidatorKeysAreRejectedBeforeClaiming() throws Exception {
        Harness harness = new Harness();

        harness.dispatch(attestation(new byte[] { 1 }), attestation(new byte[] { 2 }));

        verify(harness.slashing, never()).claimProof(any(), any());
        verify(harness.casper, never()).verifyAttestation(any());
    }

    @Test
    void malformedEvidenceWithMissingHeadIsRejectedBeforeClaimingWithRealSlashingService() throws Exception {
        Harness harness = new Harness();
        // Real SlashingService: proving the dedup key serialization cannot
        // throw on a structurally incomplete attestation.
        inject(harness.controller, "slashingService", new SlashingService());
        byte[] pubkey = new byte[] { 7, 8, 9 };
        // beaconBlockHash is omitted from the request (null after conversion).
        AttestationData att1 = attestation(pubkey);
        AttestationData att2 = attestation(pubkey);
        att1.setBeaconBlockHash(null);
        att2.setBeaconBlockHash(null);

        harness.dispatch(att1, att2);

        assertNotNull(harness.response.get());
        assertEquals(403, harness.response.get().getErrorcode(),
                "malformed evidence must be rejected with the signature-failure status");
        verify(harness.casper, never()).verifyAttestation(any());
        verify(harness.stake, never()).submitSlashing(any(), any(), any());
    }
}
