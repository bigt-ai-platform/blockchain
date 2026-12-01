package net.bigtai.server.service;

/**
 * H9 (2026-12-01 review): one monitor for chain-state mutation.
 *
 * <p>Finality writes and reorg/unwind both move the confirmed/finalized view of
 * the chain. They used independent monitors (Casper's checkpoint lock vs.
 * nothing around the unwind), so a reorg could unconfirm a block while finality
 * was being written for it: the finalized anchor then named history the node
 * was actively reverting.
 *
 * <p>The monitor is process-wide and chain-agnostic: servercore constructs
 * {@code CasperService} and {@code ServiceVerifyReward} manually in several
 * tests/tools, so the serialization must not depend on a Spring bean identity.
 */
public final class ChainStateLock {

    private static final Object LOCK = new Object();

    private ChainStateLock() {
    }

    /** The shared monitor; callers synchronized on it for every chain-state write. */
    public static Object get() {
        return LOCK;
    }
}
