package net.bigtangle.core;

/**
 * Address eligibility mode for a {@link StablecoinPolicy}.
 */
public enum StablecoinPolicyMode {
    /** Only hashed addresses in the policy list may send or receive the asset. */
    ALLOWLIST,
    /** All addresses except those in the policy list may send or receive the asset. */
    DENYLIST
}
