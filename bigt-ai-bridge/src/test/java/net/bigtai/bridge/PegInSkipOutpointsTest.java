package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;

/**
 * The genesis carry-over already contains the BIG minted from the pre-reset L0
 * locks, so the peg-in watcher must skip those exact outpoints. A configured
 * but unreadable skip list fails closed (skip everything) rather than minting
 * duplicate collateral.
 */
public class PegInSkipOutpointsTest {

    private static final String LOCK_A =
            "1111111111111111111111111111111111111111111111111111111111111111";
    private static final String LOCK_B =
            "2222222222222222222222222222222222222222222222222222222222222222";

    @Test
    public void unsetFileSkipsNothing() throws Exception {
        BridgeService svc = service(null);
        assertFalse(svc.pegInOutpointSkipped(Sha256Hash.wrap(LOCK_A), 0));
    }

    @Test
    public void skipsOnlyListedOutpoints() throws Exception {
        Path file = Files.createTempFile("peg-in-skip", ".txt");
        Files.write(file, List.of(
                "# carried over by genesis",
                LOCK_A + ":0",
                "",
                "  " + LOCK_B + ":3  "));

        BridgeService svc = service(file.toString());
        assertTrue(svc.pegInOutpointSkipped(Sha256Hash.wrap(LOCK_A), 0));
        assertTrue(svc.pegInOutpointSkipped(Sha256Hash.wrap(LOCK_B), 3));
        assertFalse(svc.pegInOutpointSkipped(Sha256Hash.wrap(LOCK_B), 4));
        assertFalse(svc.pegInOutpointSkipped(Sha256Hash.wrap(LOCK_A), 1));
    }

    @Test
    public void missingConfiguredFileFailsClosed() throws Exception {
        BridgeService svc = service("/nonexistent/peg-in-skip.txt");
        assertTrue(svc.pegInOutpointSkipped(Sha256Hash.wrap(LOCK_A), 0));
    }

    @Test
    public void malformedLineFailsClosed() throws Exception {
        Path file = Files.createTempFile("peg-in-skip", ".txt");
        Files.write(file, List.of(LOCK_A + ":0", "not-an-outpoint"));

        BridgeService svc = service(file.toString());
        assertTrue(svc.pegInOutpointSkipped(Sha256Hash.wrap(LOCK_A), 0),
                "a malformed file must not silently mint everything");
    }

    private static BridgeService service(String skipFile) throws Exception {
        BridgeConfiguration cfg = new BridgeConfiguration();
        cfg.setPegInSkipOutpointsFile(skipFile);

        BridgeService svc = new BridgeService();
        Field f = BridgeService.class.getDeclaredField("bridgeConfiguration");
        f.setAccessible(true);
        f.set(svc, cfg);
        return svc;
    }
}
