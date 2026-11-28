package net.bigtai.l1.prediction.contract;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.core.KeyValue;
import net.bigtai.core.Token;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.Utils;

/**
 * Market configuration for a prediction contract, read from the contract
 * token's key-values at execution time. Every field is required except
 * {@code question} and {@code disputeBond} (defaults to zero).
 *
 * <p>Outcomes: the market has {@code N >= 2} winner-take-all outcome tokens.
 * The legacy binary keys {@code yesTokenid}/{@code noTokenid} define the two
 * outcomes; the multi-outcome key {@code outcomeTokenids} (comma-separated)
 * supersedes them with an arbitrary N.
 *
 * <p>Oracle mode ({@code oracle} key):
 * <ul>
 *   <li>{@code committee} (default, v1): an M-of-N committee resolves; a
 *       bonded dispute slashes the bond to the committee and re-opens the
 *       resolution.</li>
 *   <li>{@code staked} (v2, phase 4): permissionless optimistic resolution —
 *       anyone proposes with a bond, a bonded challenge freezes the outcome,
 *       a stake-weighted token-holder vote decides, and the liar is slashed.
 *       Replaces the trusted committee (§3.3 ladder).</li>
 * </ul>
 */
public class PredictionConfig {

    public final String contractid;
    public final BigInteger supply;
    public final String collateralTokenid;
    /** ordered winner-take-all outcome token ids (>= 2). */
    public final List<String> outcomeTokenids;
    public final String question;
    public final long resolutionTimeSec;
    public final long disputeWindowSec;
    public final long autoInvalidSec;
    public final BigInteger disputeBond;
    public final List<String> committee;
    /**
     * Resolver identity (the authenticating PQ address in {@link #committee})
     * to the address that receives its slash share. Empty means identity ->
     * identity (legacy markets).
     */
    public final java.util.Map<String, String> committeePayouts;
    public final int quorum;
    /** v2 oracle mode: true when {@code oracle=staked}. */
    public final boolean staked;
    /** staked mode: minimum collateral bond to propose/ challenge an outcome. */
    public final BigInteger proposalBond;
    /** staked mode: length of the token-holder vote after a challenge. */
    public final long voteWindowSec;

    public PredictionConfig(String contractid, BigInteger supply, String collateralTokenid, String yesTokenid,
            String noTokenid, String question, long resolutionTimeSec, long disputeWindowSec, long autoInvalidSec,
            BigInteger disputeBond, List<String> committee, int quorum) {
        this(contractid, supply, collateralTokenid, List.of(yesTokenid, noTokenid), question, resolutionTimeSec,
                disputeWindowSec, autoInvalidSec, disputeBond, committee, quorum, false, disputeBond,
                disputeWindowSec);
    }

    public PredictionConfig(String contractid, BigInteger supply, String collateralTokenid, String yesTokenid,
            String noTokenid, String question, long resolutionTimeSec, long disputeWindowSec, long autoInvalidSec,
            BigInteger disputeBond, List<String> committee, int quorum, boolean staked, BigInteger proposalBond,
            long voteWindowSec) {
        this(contractid, supply, collateralTokenid, List.of(yesTokenid, noTokenid), question, resolutionTimeSec,
                disputeWindowSec, autoInvalidSec, disputeBond, committee, quorum, staked, proposalBond,
                voteWindowSec);
    }

    public PredictionConfig(String contractid, BigInteger supply, String collateralTokenid,
            List<String> outcomeTokenids, String question, long resolutionTimeSec, long disputeWindowSec,
            long autoInvalidSec, BigInteger disputeBond, List<String> committee, int quorum, boolean staked,
            BigInteger proposalBond, long voteWindowSec) {
        this(contractid, supply, collateralTokenid, outcomeTokenids, question, resolutionTimeSec, disputeWindowSec,
                autoInvalidSec, disputeBond, committee, quorum, staked, proposalBond, voteWindowSec,
                java.util.Map.of());
    }

    public PredictionConfig(String contractid, BigInteger supply, String collateralTokenid, String yesTokenid,
            String noTokenid, String question, long resolutionTimeSec, long disputeWindowSec, long autoInvalidSec,
            BigInteger disputeBond, List<String> committee, int quorum, boolean staked, BigInteger proposalBond,
            long voteWindowSec, java.util.Map<String, String> committeePayouts) {
        this(contractid, supply, collateralTokenid, List.of(yesTokenid, noTokenid), question, resolutionTimeSec,
                disputeWindowSec, autoInvalidSec, disputeBond, committee, quorum, staked, proposalBond,
                voteWindowSec, committeePayouts);
    }

    public PredictionConfig(String contractid, BigInteger supply, String collateralTokenid,
            List<String> outcomeTokenids, String question, long resolutionTimeSec, long disputeWindowSec,
            long autoInvalidSec, BigInteger disputeBond, List<String> committee, int quorum, boolean staked,
            BigInteger proposalBond, long voteWindowSec, java.util.Map<String, String> committeePayouts) {
        if (outcomeTokenids == null || outcomeTokenids.size() < 2) {
            throw new IllegalArgumentException("prediction contract " + contractid + ": need >= 2 outcome tokens");
        }
        this.contractid = contractid;
        this.supply = supply;
        this.collateralTokenid = collateralTokenid;
        this.outcomeTokenids = List.copyOf(outcomeTokenids);
        this.question = question;
        this.resolutionTimeSec = resolutionTimeSec;
        this.disputeWindowSec = disputeWindowSec;
        this.autoInvalidSec = autoInvalidSec;
        this.disputeBond = disputeBond;
        this.committee = committee;
        this.committeePayouts = committeePayouts == null ? java.util.Map.of()
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(committeePayouts));
        this.quorum = quorum;
        this.staked = staked;
        this.proposalBond = proposalBond;
        this.voteWindowSec = voteWindowSec;
    }

    public static PredictionConfig fromToken(String contractid, Token contract) {
        TokenKeyValues kvs = contract.getTokenKeyValues();
        BigInteger supply = new BigInteger(req(contractid, kvs, "S"));
        String collateral = req(contractid, kvs, "collateralTokenid");
        List<String> outcomes = parseOutcomes(contractid, kvs);
        String question = value(kvs, "question");
        long resolutionTime = Long.parseLong(req(contractid, kvs, "resolutionTimeSec"));
        long disputeWindow = Long.parseLong(req(contractid, kvs, "disputeWindowSec"));
        long autoInvalid = Long.parseLong(req(contractid, kvs, "autoInvalidSec"));
        String bond = value(kvs, "disputeBond");
        BigInteger disputeBond = bond == null ? BigInteger.ZERO : new BigInteger(bond);
        String committeeSpec = value(kvs, "committee");
        List<String> committee = new ArrayList<>();
        if (committeeSpec != null) {
            for (String a : committeeSpec.split(",")) {
                String trimmed = a.trim();
                if (!trimmed.isEmpty()) committee.add(trimmed);
            }
        }
        boolean staked = "staked".equalsIgnoreCase(value(kvs, "oracle"));
        if (!staked && committee.size() < 2) {
            throw new IllegalStateException("prediction contract " + contractid + ": committee needs >= 2 members");
        }
        int quorum = committee.size() / 2 + 1;
        String committeePayoutSpec = value(kvs, "committeePayout");
        java.util.Map<String, String> committeePayouts = new LinkedHashMap<>();
        if (committeePayoutSpec != null && !committeePayoutSpec.trim().isEmpty()) {
            String[] parts = committeePayoutSpec.split(",", -1);
            // Lenient below activation: a malformed mapping must not change
            // historical acceptance. The hardened create check rejects an
            // identity that consequently has no usable destination.
            if (parts.length == committee.size()) {
                for (int i = 0; i < parts.length; i++) {
                    String payout = parts[i].trim();
                    if (!payout.isEmpty()) {
                        committeePayouts.put(committee.get(i), payout);
                    }
                }
            }
        }
        String pb = value(kvs, "proposalBond");
        BigInteger proposalBond = pb == null ? disputeBond : new BigInteger(pb);
        String vw = value(kvs, "voteWindowSec");
        long voteWindow = vw == null ? disputeWindow : Long.parseLong(vw);
        return new PredictionConfig(contractid, supply, collateral, outcomes, question, resolutionTime, disputeWindow,
                autoInvalid, disputeBond, committee, quorum, staked, proposalBond, voteWindow, committeePayouts);
    }

    private static List<String> parseOutcomes(String contractid, TokenKeyValues kvs) {
        String multi = value(kvs, "outcomeTokenids");
        List<String> outcomes = new ArrayList<>();
        if (multi != null && !multi.trim().isEmpty()) {
            for (String t : multi.split(",")) {
                String trimmed = t.trim();
                if (!trimmed.isEmpty()) outcomes.add(trimmed);
            }
            if (outcomes.size() < 2) {
                throw new IllegalStateException(
                        "prediction contract " + contractid + ": outcomeTokenids needs >= 2 entries");
            }
            return outcomes;
        }
        // legacy binary keys
        outcomes.add(req(contractid, kvs, "yesTokenid"));
        outcomes.add(req(contractid, kvs, "noTokenid"));
        return outcomes;
    }

    public int outcomeCount() {
        return outcomeTokenids.size();
    }

    public boolean isBinary() {
        return outcomeTokenids.size() == 2;
    }

    public boolean isOutcome(String tokenid) {
        return outcomeTokenids.contains(tokenid);
    }

    /** Binary convenience: the YES side is outcome index 0. */
    public String yesTokenid() {
        return outcomeTokenids.get(0);
    }

    /** Binary convenience: the NO side is outcome index 1. */
    public String noTokenid() {
        return outcomeTokenids.get(1);
    }

    public boolean isCommittee(String address) {
        if (address == null) {
            return false;
        }
        for (String member : committee) {
            if (member.equalsIgnoreCase(address)) {
                return true;
            }
        }
        return false;
    }

    /** Historical exact-match membership used below activation. */
    public boolean isCommitteeExact(String address) {
        return committee.contains(address);
    }

    /** The address that receives a committee member's slash share. */
    public String payoutDestination(String resolver) {
        String mapped = committeePayouts.get(resolver);
        if (mapped != null) {
            return mapped;
        }
        for (Map.Entry<String, String> entry : committeePayouts.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(resolver)) {
                return entry.getValue();
            }
        }
        return resolver;
    }

    private static String req(String contractid, TokenKeyValues kvs, String key) {
        String v = new Utils().findContractValue(kvs, key);
        if (v == null || v.isEmpty()) {
            throw new IllegalStateException("prediction contract " + contractid + ": missing keyvalue " + key);
        }
        return v;
    }

    private static String value(TokenKeyValues kvs, String key) {
        for (KeyValue kv : kvs.getKeyvalues()) {
            if (key.equals(kv.getKey())) return kv.getValue();
        }
        return null;
    }
}
