package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * Deterministic two-node bridge light-client drill on real PostgreSQL stores
 * (one schema per L1 node plus a separate source-chain proof store).
 *
 * <p>It walks the full cross-chain state machine that the review's drill asks
 * for, without a deployed mesh:</p>
 * <ul>
 * <li>a long idle gap where the furthest-fitting chain advances the trusted
 *     state in budget-sized steps instead of stalling (C2);</li>
 * <li>a validator outage: the consecutive links 9-&gt;10 and 10-&gt;11 are
 *     missing, so no anchor can advance the state (C1/C2);</li>
 * <li>outage recovery when the missing links return;</li>
 * <li>a reorg that unconfirms anchors out of order on the lagging node and
 *     in reverse order on the advancing node, restoring the exact previous
 *     state each time (M1);</li>
 * <li>two nodes that applied the same anchors in different orders converge to
 *     the same trusted state.</li>
 * </ul>
 *
 * <p>Lock/mint/burn/release are covered by the bridge unit suites
 * ({@code VaultReorgRollbackTest}, {@code VaultReorgReconfirmTest},
 * {@code L1CrosstangleLightClientProofTest}, {@code L1BridgeBurnValidationTest},
 * {@code BridgeServiceTest}); this drill covers the light-client half that
 * spans a validator outage, an idle gap and a reorg on two independent
 * stores.</p>
 *
 * <p>Skipped when no PostgreSQL is reachable (same convention as
 * {@code TwoNodeConvergenceDbTest}).</p>
 */
public class BridgeLightClientDrillDbTest {

    private static final String DB_PROOF = "bigtangle_bridge_drill_proof";
    private static final String DB_A = "bigtangle_bridge_drill_node_a";
    private static final String DB_B = "bigtangle_bridge_drill_node_b";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final String SOURCE_CHAIN = "L0";

    /** Final checkpoint epoch produced by the fixture (links 0..13 -> 14). */
    private static final int LAST_EPOCH = 14;
    /** The validator outage removes the links 9->10 and 10->11. */
    private static final int OUTAGE_FIRST_LINK = 9;
    private static final int OUTAGE_LAST_LINK = 10;

    private NetworkParameters params;
    private PostgreSQLFullBlockStore proofStore;
    private PostgreSQLFullBlockStore nodeA;
    private PostgreSQLFullBlockStore nodeB;
    private ValidatorSetSnapshot validatorSet;
    private final Sha256Hash[] checkpoints = new Sha256Hash[LAST_EPOCH + 1];
    private final Sha256Hash[] roots = new Sha256Hash[LAST_EPOCH + 1];
    private final Map<Integer, BridgeCheckpointCertificate> certificates = new LinkedHashMap<>();
    private int certificateBytes;
    private int budget;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_PROOF, DB_A, DB_B }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        params = new TestParams();
        PQKey signer = PQKey.createNew();
        validatorSet = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(signer.getPubKey(), BigInteger.TEN)));
        for (int i = 0; i <= LAST_EPOCH; i++) {
            checkpoints[i] = Sha256Hash.of(("bridge-drill-cp-" + i).getBytes());
            roots[i] = Sha256Hash.of(("bridge-drill-root-" + i).getBytes());
        }
        // The bootstrap state's confirmed-block root is the zero hash
        // placeholder, which is never a valid finalization root; every proof
        // below finalizes a later checkpoint with a real root.
        roots[0] = Sha256Hash.ZERO_HASH;
        String bootstrap = "0:" + checkpoints[0] + ":" + Utils.HEX.encode(validatorSet.toByteArray());
        params.setBridgeBootstrapStates(Map.of(SOURCE_CHAIN, bootstrap));

        proofStore = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_PROOF, USER, PASSWORD));
        nodeA = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_A, USER, PASSWORD));
        nodeB = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB_B, USER, PASSWORD));
        proofStore.create();
        nodeA.create();
        nodeB.create();

        for (int epoch = 0; epoch < LAST_EPOCH; epoch++) {
            BridgeCheckpointCertificate cert = certificate(epoch, signer);
            certificates.put(epoch, cert);
            // The outage removes the links 9->10 and 10->11.
            if (epoch < OUTAGE_FIRST_LINK || epoch > OUTAGE_LAST_LINK) {
                saveCertificate(cert);
            }
        }
        certificateBytes = certificates.get(0).toByteArray().length + 4;
        // Room for exactly three certificates: two hops plus one finality link.
        budget = certificateBytes * 3;
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : new PostgreSQLFullBlockStore[] {
                proofStore, nodeA, nodeB }) {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignored) {
                    // best effort
                }
            }
        }
    }

    private static Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (Exception e) {
            Assumptions.assumeTrue(false,
                    "PostgreSQL is required for the bridge drill (" + e.getMessage() + ")");
            throw new IllegalStateException(e);
        }
    }

    private BridgeCheckpointCertificate certificate(int sourceEpoch, PQKey signer) {
        int targetEpoch = sourceEpoch + 1;
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(SOURCE_CHAIN, sourceEpoch,
                checkpoints[sourceEpoch], targetEpoch, checkpoints[targetEpoch],
                validatorSet.getHash(), roots[targetEpoch]);
        return new BridgeCheckpointCertificate(SOURCE_CHAIN, sourceEpoch,
                checkpoints[sourceEpoch], targetEpoch, checkpoints[targetEpoch],
                validatorSet.getHash(), roots[targetEpoch], null,
                List.of(new BridgeCheckpointCertificate.Signature(signer.getPubKey(),
                        signer.sign(digest).serialize())));
    }

    private void saveCertificate(BridgeCheckpointCertificate cert) throws Exception {
        String key = "link_" + SOURCE_CHAIN + ":" + cert.getPreviousEpoch() + ":"
                + cert.getPreviousCheckpointHash() + ":" + cert.getEpoch() + ":"
                + cert.getBlockHash();
        proofStore.savePosState(BridgeProofService.CERTIFICATE_SERVICE, key,
                cert.toByteArray());
    }

    /**
     * Builds the furthest-fitting chain from {@code node}'s trusted state,
     * verifies it and applies it under {@code anchorHash}. Returns the
     * finalized checkpoint epoch.
     */
    private long advance(PostgreSQLFullBlockStore node, String anchorHash) throws Exception {
        BridgeLightClientState current = BridgeLightClientStore.current(SOURCE_CHAIN, params, node);
        BridgeProofService.FurthestChain chain = BridgeProofService.buildFurthestCertificateChain(
                SOURCE_CHAIN, current.getEpoch(), current.getCheckpointHash(), LAST_EPOCH,
                params, proofStore, budget);
        long finalizedEpoch = chain.getFinalizedEpoch();
        BridgeLightClientState target = BridgeLightClientStore.verifyFinalizedChain(
                SOURCE_CHAIN, chain.getCertificates(), finalizedEpoch,
                checkpoints[(int) finalizedEpoch], roots[(int) finalizedEpoch], params, node);
        BridgeLightClientStore.apply(SOURCE_CHAIN, target,
                Sha256Hash.of(anchorHash.getBytes()), node);
        return finalizedEpoch;
    }

    private BridgeLightClientState state(PostgreSQLFullBlockStore node) throws Exception {
        return BridgeLightClientStore.current(SOURCE_CHAIN, params, node);
    }

    @Test
    public void twoNodesAdvanceAcrossIdleGapOutageAndReorg() throws Exception {
        // 1. Idle gap: the chain advances in budget-sized steps instead of
        //    stalling on the whole gap.
        assertEquals(2, advance(nodeA, "A-anchor-1"),
                "a 3-certificate budget finalizes epoch 2 from the bootstrap state");
        assertEquals(3, state(nodeA).getEpoch(),
                "the applied state is the target of the finality link (epoch 2 + 1)");

        // 2. Lagging node B applies the same history in a different order.
        BridgeLightClientState bFirst = BridgeLightClientStore.verifyFinalizedChain(
                SOURCE_CHAIN, chain(0, 1), 1, checkpoints[1], roots[1],
                params, nodeB);
        BridgeLightClientStore.apply(SOURCE_CHAIN, bFirst,
                Sha256Hash.of("B-anchor-1".getBytes()), nodeB);
        assertEquals(2, state(nodeB).getEpoch());
        BridgeLightClientState bSecond = BridgeLightClientStore.verifyFinalizedChain(
                SOURCE_CHAIN, chain(0, 1, 2), 2, checkpoints[2], roots[2], params, nodeB);
        BridgeLightClientStore.apply(SOURCE_CHAIN, bSecond,
                Sha256Hash.of("B-anchor-2".getBytes()), nodeB);
        assertEquals(3, state(nodeB).getEpoch(),
                "node B must converge to node A after the same anchors");

        // 3. Reorg on node B: unconfirming the OLDER anchor while the newer one
        //    stays confirmed must keep the newer state (M1).
        BridgeLightClientStore.rollback(SOURCE_CHAIN,
                Sha256Hash.of("B-anchor-1".getBytes()), nodeB);
        assertEquals(3, state(nodeB).getEpoch(),
                "rolling back an older anchor must not undo the newer confirmed anchor");
        BridgeLightClientStore.rollback(SOURCE_CHAIN,
                Sha256Hash.of("B-anchor-2".getBytes()), nodeB);
        assertNull(BridgeLightClientStore.storedOrNull(SOURCE_CHAIN, nodeB),
                "unconfirming every anchor must restore the bootstrap state");
        assertEquals(0, state(nodeB).getEpoch());
        // Re-confirmation after the reorg reactivates the same journals.
        BridgeLightClientStore.apply(SOURCE_CHAIN, bFirst,
                Sha256Hash.of("B-anchor-1".getBytes()), nodeB);
        BridgeLightClientStore.apply(SOURCE_CHAIN, bSecond,
                Sha256Hash.of("B-anchor-2".getBytes()), nodeB);
        assertEquals(3, state(nodeB).getEpoch());

        // 4. Keep advancing node A through the long idle gap.
        assertEquals(5, advance(nodeA, "A-anchor-2"));
        assertEquals(6, state(nodeA).getEpoch());
        assertEquals(8, advance(nodeA, "A-anchor-3"));
        assertEquals(9, state(nodeA).getEpoch());

        // 5. Validator outage: links 9->10 and 10->11 are missing, so no anchor
        //    can be produced and the trusted state stalls at epoch 9.
        BridgeLightClientException stalled = assertThrows(BridgeLightClientException.class,
                () -> advance(nodeA, "A-anchor-outage"));
        assertTrue(stalled.getMessage().contains("no verifiable bridge link chain"),
                "expected a stall, got: " + stalled.getMessage());
        assertEquals(9, state(nodeA).getEpoch(),
                "an outage must not move the trusted state");

        // 6. Recovery: the missing links return and the chain advances again.
        saveCertificate(certificates.get(OUTAGE_FIRST_LINK));
        saveCertificate(certificates.get(OUTAGE_LAST_LINK));
        assertEquals(11, advance(nodeA, "A-anchor-4"));
        assertEquals(12, state(nodeA).getEpoch());
        assertEquals(13, advance(nodeA, "A-anchor-5"));
        assertEquals(14, state(nodeA).getEpoch());

        // 7. Reorg the last two anchors on node A in reverse order: each
        //    rollback restores exactly the previous trusted state.
        BridgeLightClientStore.rollback(SOURCE_CHAIN,
                Sha256Hash.of("A-anchor-5".getBytes()), nodeA);
        assertEquals(12, state(nodeA).getEpoch());
        BridgeLightClientStore.rollback(SOURCE_CHAIN,
                Sha256Hash.of("A-anchor-4".getBytes()), nodeA);
        assertEquals(9, state(nodeA).getEpoch());
        // Out-of-order rollback of an older anchor while newer ones remain.
        BridgeLightClientStore.rollback(SOURCE_CHAIN,
                Sha256Hash.of("A-anchor-1".getBytes()), nodeA);
        assertEquals(9, state(nodeA).getEpoch(),
                "an out-of-order rollback of the oldest anchor must keep the newer state");
        // Re-advance to the tip in two budget-sized steps.
        assertEquals(11, advance(nodeA, "A-anchor-6"));
        assertEquals(12, state(nodeA).getEpoch());
        assertEquals(13, advance(nodeA, "A-anchor-7"));
        assertEquals(14, state(nodeA).getEpoch());

        // 8. Node B catches up to the same final state.
        advance(nodeB, "B-anchor-3");
        advance(nodeB, "B-anchor-4");
        advance(nodeB, "B-anchor-5");
        advance(nodeB, "B-anchor-6");
        assertEquals(14, state(nodeB).getEpoch());
        assertEquals(state(nodeA).getCheckpointHash(), state(nodeB).getCheckpointHash(),
                "both nodes must converge to the same trusted checkpoint");
        assertEquals(state(nodeA).getConfirmedBlocksRoot(), state(nodeB).getConfirmedBlocksRoot());
        assertNotNull(BridgeLightClientStore.history(SOURCE_CHAIN, 14,
                checkpoints[14], nodeA));
    }

    private List<BridgeCheckpointCertificate> chain(int... epochs) {
        List<BridgeCheckpointCertificate> out = new ArrayList<>();
        for (int epoch : epochs) {
            out.add(certificates.get(epoch));
        }
        return out;
    }
}
