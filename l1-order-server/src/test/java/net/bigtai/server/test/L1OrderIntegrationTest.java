package net.bigtai.server.test;

import java.util.Arrays;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockitoTestExecutionListener;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;

import net.bigtai.core.PQKey;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.l1.ordermatch.OrderMatchL1ServerStart;
import net.bigtai.server.service.ConsensusHistoryPreflight;

/**
 * In-process L1-ORDER integration harness.
 *
 * <p>The L1 genesis mints no BIG, so this harness enables the deterministic
 * bootstrap distribution for the test genesis key (seed 0x01, the same key the
 * shared harness uses for its wallet). That funds token-creation fees without
 * changing production parameters. {@code OrderMatchL1TestParams} still allows
 * {@code TOKEN_CREATION} while rejecting L0-only block types.</p>
 */
@ExtendWith(SpringExtension.class)
@SpringBootTest(classes = OrderMatchL1ServerStart.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "server.net=Test", "service.schedule.initsync=false", "server.runKafkaStream=false",
                "spring.main.allow-circular-references=true" })
@TestExecutionListeners(value = { DependencyInjectionTestExecutionListener.class, MockitoTestExecutionListener.class })
public abstract class L1OrderIntegrationTest extends AbstractServerIntegrationTest {

    static {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 0x01);
        PQKey genesisKey = PQKey.fromMLDSA(seed);
        System.setProperty(UtilGeneseBlock.L1_BOOTSTRAP_PUB_PROPERTY, Utils.HEX.encode(genesisKey.getPubKey()));
        System.setProperty(UtilGeneseBlock.L1_BOOTSTRAP_SAT_PROPERTY, "33000000000");
        System.clearProperty(UtilGeneseBlock.L1_CARRYOVER_CSV_PROPERTY);
        // The shared test database is reused across test classes; a pruning
        // test can leave a blanked block body that the next Spring context's
        // replay preflight would reject. The harness explicitly accepts the
        // reduced audit (R10); production keeps the fail-closed default.
        System.setProperty(ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY, "true");
    }

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        // The output view derives `confirmed` from blocks.confirmed (see
        // OUTPUTS_CONFIRMED), not from the seeded UTXO row. L1 genesis is not
        // confirmed by any beacon, so without this the wallet can never see the
        // bootstrap BIG and every fee payment fails with "outputs size= 0".
        store.updateBlockEvaluationConfirmed(
                UtilGeneseBlock.createGenesis(networkParameters).getHash(), true);
    }
}
