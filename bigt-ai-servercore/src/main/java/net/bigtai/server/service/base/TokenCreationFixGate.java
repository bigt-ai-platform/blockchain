package net.bigtai.server.service.base;

import net.bigtai.core.Block;

/**
 * Activation gate for P7: a TOKEN_CREATION block may mint BIG only in its
 * coinbase transaction (tx 0), and only tx 0 may be a coinbase.
 *
 * <p>
 * This is an L1 rule in effect (L0 never allows TOKEN_CREATION), so it is NOT
 * behind {@link L0ConsensusFixGate} — an L0 activation must not change an L1
 * chain's block acceptance. Height semantics match the PQ suite precedent: the
 * rule applies to blocks at or above the configured height, and {@code -1}
 * (unset / unparseable) means never, so an L1 chain that does not opt in keeps
 * its current rules exactly.
 *
 * <p>
 * The shared core applies the check because it owns
 * {@code checkFullTokenSolidity}/{@code checkFormalTokenSolidity}; each L1 chain
 * decides its own activation height and must set the same value on every node.
 */
public final class TokenCreationFixGate {

    public static final String PROPERTY = "l1.tokenCreation.fixActivationHeight";
    public static final String ENV = "L1_TOKEN_CREATION_FIX_ACTIVATION_HEIGHT";
    public static final long NEVER_ACTIVATE = -1L;

    private TokenCreationFixGate() {
    }

    /** The configured activation height, or {@link #NEVER_ACTIVATE}. */
    public static long activationHeight() {
        String raw = System.getProperty(PROPERTY);
        if (raw == null || raw.trim().isEmpty()) {
            raw = System.getenv(ENV);
        }
        if (raw == null || raw.trim().isEmpty()) {
            return NEVER_ACTIVATE;
        }
        try {
            long height = Long.parseLong(raw.trim());
            return height < 0 ? NEVER_ACTIVATE : height;
        } catch (NumberFormatException e) {
            return NEVER_ACTIVATE;
        }
    }

    /** True when P7 applies to {@code block}. */
    public static boolean active(Block block) {
        if (block == null) {
            return false;
        }
        long activation = activationHeight();
        return activation != NEVER_ACTIVATE && block.getHeight() >= activation;
    }
}
