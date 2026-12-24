import net.bigtai.layer0.params.Layer0TestParams;
import net.bigtai.layer1.params.OrderMatchL1TestParams;
import net.bigtai.server.service.BridgeBootstrapSupport;

/**
 * Prints the genesis-fixed bridge bootstrap specs for the local L0 + L1
 * (ordermatch) drill harness:
 *
 * <pre>
 *   L0_SPEC=0:&lt;L0 genesis hash&gt;:&lt;genesis validator set hex&gt;
 *   L1_SPEC=0:&lt;L1 genesis hash&gt;:&lt;genesis validator set hex&gt;
 * </pre>
 *
 * <p>Run with the server jar's BOOT-INF/classes and BOOT-INF/lib on the
 * classpath (helper/fulltest/remote.sh does this).</p>
 */
public final class BridgeBootstrapTool {

    private BridgeBootstrapTool() {
    }

    public static void main(String[] args) {
        if (args.length < 3) {
            throw new IllegalArgumentException(
                    "usage: BridgeBootstrapTool <l0GenesisCsv> <l0ValidatorPubkey> <l1ValidatorPubkey> [stakeAmount]");
        }
        String l0Csv = args[0];
        String l0Pub = args[1];
        String l1Pub = args[2];
        String stake = args.length > 3 ? args[3] : "32000000000";

        System.setProperty(Layer0TestParams.BRIDGE_LIGHT_CLIENT_PROPERTY, "true");
        System.setProperty("bigtangle.genesis.csv", l0Csv);
        System.setProperty("genesis.validators", l0Pub + ":" + stake);
        String l0Spec = BridgeBootstrapSupport.currentChainSpec(new Layer0TestParams());

        System.clearProperty("bigtangle.genesis.csv");
        System.setProperty("genesis.validators", l1Pub + ":" + stake);
        String l1Spec = BridgeBootstrapSupport.currentChainSpec(new OrderMatchL1TestParams());

        System.out.println("L0_SPEC=" + l0Spec);
        System.out.println("L1_SPEC=" + l1Spec);
    }
}
