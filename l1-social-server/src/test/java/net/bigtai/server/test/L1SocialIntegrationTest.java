package net.bigtai.server.test;

import java.util.Arrays;

import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockitoTestExecutionListener;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;

import net.bigtai.core.PQKey;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.l1.social.SocialL1ServerStart;

/**
 * In-process L1-SOCIAL integration harness for the user-data round trip.
 *
 * <p>SOCIAL is fee-free; the bootstrap output still gives the test wallet a
 * spendable UTXO for the block builder. The fee property is set both here and
 * in the surefire configuration because {@code Coin.FEE_DEFAULT} is a static
 * final snapshot taken at class load.</p>
 */
@ExtendWith(SpringExtension.class)
@SpringBootTest(classes = SocialL1ServerStart.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = { "server.net=Test", "service.schedule.initsync=false", "server.runKafkaStream=false",
                "spring.main.allow-circular-references=true" })
@TestExecutionListeners(value = { DependencyInjectionTestExecutionListener.class, MockitoTestExecutionListener.class })
public abstract class L1SocialIntegrationTest extends AbstractServerIntegrationTest {

    static {
        System.setProperty("bigtangle.fee.default", "0");
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 0x01);
        PQKey genesisKey = PQKey.fromMLDSA(seed);
        System.setProperty(UtilGeneseBlock.L1_BOOTSTRAP_PUB_PROPERTY, Utils.HEX.encode(genesisKey.getPubKey()));
        System.setProperty(UtilGeneseBlock.L1_BOOTSTRAP_SAT_PROPERTY, "33000000000");
        System.clearProperty(UtilGeneseBlock.L1_CARRYOVER_CSV_PROPERTY);
    }
}
