package net.bigtangle.layer1.handler;

import java.util.Set;

import net.bigtangle.bridge.BridgeConfiguration;
import net.bigtangle.bridge.L1CrosstangleHandler;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.server.service.base.handler.BlockTypeHandler;
import net.bigtangle.server.service.base.handler.SolidityContext;

/**
 * SOCIAL ran without a CROSSTANGLE handler, so issuances were neither
 * authenticated nor replay-guarded: one L0 lock was minted twice (socialeu1 and
 * socialeu2 each issued it, 2026-10-22). Validation is enforced from
 * {@link #ACTIVATION_HEIGHT} so already-confirmed history replays unchanged;
 * locks issued before activation are pre-recorded so they can never be minted
 * again.
 */
public class SocialCrosstangleHandler implements BlockTypeHandler {

    /** DAG height from which SOCIAL CROSSTANGLE validation is enforced. */
    public static final long ACTIVATION_HEIGHT = 175_000L;

    /** Locks issued on SOCIAL before activation ({@code chainId:lockBlockHash:lockIndex}). */
    static final Set<String> PRE_ACTIVATION_LOCKS = Set.of(
            "SOCIAL:a5ffaddb483fb85ca71e3496b4b0a8836b5ee742f746d391024b6f3eeff62aa6:0",
            "SOCIAL:613a09e5438d1dd21a0180e7524742cd416ce823d5a05421142cc0ec9e76f0d1:0");

    private final L1CrosstangleHandler delegate;

    public SocialCrosstangleHandler(String issuancePubKeyHex, NetworkParameters networkParameters) {
        // Validation uses the chain's issuance key, never a node-local setting, so every node agrees.
        BridgeConfiguration chainRules = new BridgeConfiguration();
        chainRules.setIssuancePubKeyHex(issuancePubKeyHex);
        this.delegate = new L1CrosstangleHandler(chainRules, networkParameters);
    }

    static boolean enforced(SolidityContext ctx) {
        return ctx.block() != null && ctx.block().getHeight() >= ACTIVATION_HEIGHT;
    }

    @Override
    public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
        return enforced(ctx) ? delegate.checkFull(ctx) : SolidityState.getSuccessState();
    }

    @Override
    public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
        return enforced(ctx) ? delegate.checkFormal(ctx) : SolidityState.getSuccessState();
    }

    @Override
    public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
        if (!enforced(ctx)) {
            return true;
        }
        if (ctx.confirmation()) {
            for (net.bigtangle.core.Transaction tx : ctx.block().getTransactions()) {
                String lock = L1CrosstangleHandler.issuanceLock(tx);
                if (lock != null && PRE_ACTIVATION_LOCKS.contains(lock)) {
                    return false;
                }
            }
        }
        return delegate.checkPreConfirm(ctx);
    }

    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        delegate.confirm(ctx);
    }
}
