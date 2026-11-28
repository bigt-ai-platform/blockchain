package net.bigtai.l1.prediction.contract;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Prediction-market checkpoint: the engine's full consensus state for one
 * contract, serialized into {@code ContractExecutionResult.extraData} after
 * every beacon execution (the EVM state-root analogue). Recomputation is
 * prev-checkpoint + ordered events, never token metadata.
 *
 * <p>The vault holds per-outcome stock and a single collateral balance. For
 * {@code N} winner-take-all outcomes a {@code split} of C collateral escrows C
 * collateral and moves C of <em>every</em> outcome out of the vault (a complete
 * set); {@code merge}/{@code invalid} redemption burn one of every outcome back
 * to one collateral. Both oracle modes (committee, staked) share these fields;
 * the staked mode (phase 4) adds the proposal/challenge/vote fields.
 */
public class PredictionState {

    public static final String OPEN = "OPEN";
    public static final String PENDING = "PENDING";
    /** staked mode: a challenge triggered a token-holder vote. */
    public static final String VOTING = "VOTING";
    public static final String FINAL = "FINAL";
    /** terminal outcome token for a void market. */
    public static final String OUTCOME_INVALID = "invalid";

    public boolean initialized;
    public String status = OPEN;
    /** winning outcome tokenid, or {@code "invalid"}. */
    public String outcome;
    /** outcome tokenid -> stock still held by the vault. */
    public Map<String, BigInteger> vaultStock = new TreeMap<>();
    /** outcome tokenid -> shares burned by redeem/reject. */
    public Map<String, BigInteger> redeemed = new TreeMap<>();
    public BigInteger vaultCollateral = BigInteger.ZERO;

    /** committee mode: resolver address -> posted outcome; only while PENDING. */
    public Map<String, String> votes = new TreeMap<>();
    /** beacon-time seconds at which the PENDING outcome finalizes (dispute window end). */
    public long disputeDeadlineSec;
    public int disputes;

    // --- staked optimistic oracle (phase 4) ---
    public String proposer;
    public String proposalOutcome;
    public BigInteger proposerBond = BigInteger.ZERO;
    public String challenger;
    public String challengeOutcome;
    public BigInteger challengerBond = BigInteger.ZERO;
    /** vote outcome -> total bonded stake (collateral) for that outcome. */
    public Map<String, BigInteger> voteWeights = new TreeMap<>();
    /** voter address -> the outcome they backed. */
    public Map<String, String> voteOutcomeByVoter = new TreeMap<>();
    /** voter address -> the collateral they bonded. */
    public Map<String, BigInteger> voteAmountByVoter = new TreeMap<>();
    public long voteDeadlineSec;

    /**
     * Authenticated beneficiary -> payout output script (hex). Persisted so an
     * obligation created in an earlier beacon (a staked proposer's bond refund)
     * can still be paid after that beneficiary's event block is no longer
     * referenced: a PQ identity alone cannot be turned into a script.
     */
    public Map<String, String> payoutScripts = new TreeMap<>();

    public static PredictionState fresh() {
        return new PredictionState();
    }

    public BigInteger vault(String tokenid) {
        return vaultStock.getOrDefault(tokenid, BigInteger.ZERO);
    }

    public BigInteger redeemed(String tokenid) {
        return redeemed.getOrDefault(tokenid, BigInteger.ZERO);
    }

    private void addTo(Map<String, BigInteger> map, String key, BigInteger delta) {
        map.merge(key, delta, BigInteger::add);
    }

    public void stockUp(String tokenid, BigInteger amount) {
        addTo(vaultStock, tokenid, amount);
    }

    public void stockDown(String tokenid, BigInteger amount) {
        addTo(vaultStock, tokenid, amount.negate());
    }

    public void redeemUp(String tokenid, BigInteger amount) {
        addTo(redeemed, tokenid, amount);
    }

    public byte[] toBytes() {
        JSONObject o = new JSONObject();
        o.put("v", 3);
        o.put("initialized", initialized);
        o.put("status", status);
        o.put("outcome", outcome == null ? JSONObject.NULL : outcome);
        o.put("vaultStock", bigIntMap(vaultStock));
        o.put("redeemed", bigIntMap(redeemed));
        o.put("vaultCollateral", vaultCollateral.toString());
        JSONObject v = new JSONObject();
        for (Map.Entry<String, String> e : votes.entrySet()) {
            v.put(e.getKey(), e.getValue());
        }
        o.put("votes", v);
        o.put("disputeDeadlineSec", disputeDeadlineSec);
        o.put("disputes", disputes);
        o.put("proposer", proposer == null ? JSONObject.NULL : proposer);
        o.put("proposalOutcome", proposalOutcome == null ? JSONObject.NULL : proposalOutcome);
        o.put("proposerBond", proposerBond.toString());
        o.put("challenger", challenger == null ? JSONObject.NULL : challenger);
        o.put("challengeOutcome", challengeOutcome == null ? JSONObject.NULL : challengeOutcome);
        o.put("challengerBond", challengerBond.toString());
        JSONObject vw = new JSONObject();
        for (Map.Entry<String, BigInteger> e : voteWeights.entrySet()) {
            vw.put(e.getKey(), e.getValue().toString());
        }
        o.put("voteWeights", vw);
        JSONObject vo = new JSONObject();
        for (Map.Entry<String, String> e : voteOutcomeByVoter.entrySet()) {
            vo.put(e.getKey(), e.getValue());
        }
        o.put("voteOutcomeByVoter", vo);
        JSONObject va = new JSONObject();
        for (Map.Entry<String, BigInteger> e : voteAmountByVoter.entrySet()) {
            va.put(e.getKey(), e.getValue().toString());
        }
        o.put("voteAmountByVoter", va);
        o.put("voteDeadlineSec", voteDeadlineSec);
        JSONObject ps = new JSONObject();
        for (Map.Entry<String, String> e : payoutScripts.entrySet()) {
            ps.put(e.getKey(), e.getValue());
        }
        o.put("payoutScripts", ps);
        return o.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static JSONObject bigIntMap(Map<String, BigInteger> map) {
        JSONObject j = new JSONObject();
        for (Map.Entry<String, BigInteger> e : map.entrySet()) {
            j.put(e.getKey(), e.getValue().toString());
        }
        return j;
    }

    private static Map<String, BigInteger> readBigIntMap(JSONObject o, String key) {
        Map<String, BigInteger> m = new TreeMap<>();
        if (o.has(key)) {
            JSONObject j = o.getJSONObject(key);
            for (String k : j.keySet()) m.put(k, new BigInteger(j.getString(k)));
        }
        return m;
    }

    public static PredictionState fromBytes(byte[] buf) {
        if (buf == null || buf.length == 0) return fresh();
        JSONObject o = new JSONObject(new String(buf, StandardCharsets.UTF_8));
        PredictionState s = new PredictionState();
        s.initialized = o.getBoolean("initialized");
        s.status = o.getString("status");
        s.outcome = o.isNull("outcome") ? null : o.getString("outcome");
        s.vaultStock = readBigIntMap(o, "vaultStock");
        s.redeemed = readBigIntMap(o, "redeemed");
        s.vaultCollateral = new BigInteger(o.getString("vaultCollateral"));
        JSONObject v = o.getJSONObject("votes");
        for (String key : v.keySet()) {
            s.votes.put(key, v.getString(key));
        }
        s.disputeDeadlineSec = o.getLong("disputeDeadlineSec");
        s.disputes = o.getInt("disputes");
        s.proposer = o.has("proposer") && o.isNull("proposer") ? null : o.optString("proposer", null);
        s.proposalOutcome = o.has("proposalOutcome") && o.isNull("proposalOutcome") ? null
                : o.optString("proposalOutcome", null);
        s.proposerBond = new BigInteger(o.optString("proposerBond", "0"));
        s.challenger = o.has("challenger") && o.isNull("challenger") ? null : o.optString("challenger", null);
        s.challengeOutcome = o.has("challengeOutcome") && o.isNull("challengeOutcome") ? null
                : o.optString("challengeOutcome", null);
        s.challengerBond = new BigInteger(o.optString("challengerBond", "0"));
        s.voteWeights = readBigIntMap(o, "voteWeights");
        if (o.has("voteOutcomeByVoter")) {
            JSONObject vo = o.getJSONObject("voteOutcomeByVoter");
            for (String key : vo.keySet()) s.voteOutcomeByVoter.put(key, vo.getString(key));
        }
        s.voteAmountByVoter = readBigIntMap(o, "voteAmountByVoter");
        s.voteDeadlineSec = o.optLong("voteDeadlineSec", 0);
        if (o.has("payoutScripts") && !o.isNull("payoutScripts")) {
            JSONObject ps = o.getJSONObject("payoutScripts");
            for (String key : ps.keySet()) {
                s.payoutScripts.put(key, ps.getString(key));
            }
        }
        return s;
    }

    /**
     * Conservation invariant of §3.4 generalized to N outcomes: vault
     * collateral equals every outcome's circulating supply while the market is
     * open; at a directional resolution only the winning side stays
     * collateralized; at {@code invalid} every side stays matched against the
     * vault (complete-set redemption). Oracle bonds live outside the vault and
     * do not enter these balances.
     */
    public void checkConservation(PredictionConfig cfg) {
        if (!initialized) return;
        if (vaultCollateral.signum() < 0) {
            throw new IllegalStateException("prediction vault collateral negative");
        }
        for (String o : cfg.outcomeTokenids) {
            BigInteger vy = vault(o);
            BigInteger ry = redeemed(o);
            if (vy.signum() < 0 || ry.signum() < 0) {
                throw new IllegalStateException("prediction vault stock negative for " + o);
            }
            BigInteger circ = cfg.supply.subtract(vy).subtract(ry);
            if (FINAL.equals(status)) {
                if (OUTCOME_INVALID.equals(outcome)) {
                    if (!vaultCollateral.equals(circ)) {
                        throw new IllegalStateException("invalid-resolution collateral != matched shares for " + o);
                    }
                } else if (o.equals(outcome) && !vaultCollateral.equals(circ)) {
                    throw new IllegalStateException("winning-resolution collateral != outstanding shares for " + o);
                }
            } else if (!vaultCollateral.equals(circ)) {
                throw new IllegalStateException("prediction collateral != circulating shares: collateral="
                        + vaultCollateral + " outcome=" + o + " circ=" + circ);
            }
        }
    }

    /**
     * Collapse identity aliases created before identity hardening. A PQ
     * address is case-insensitive, but a pre-activation checkpoint stores the
     * original spelling, so the same resolver can appear twice and count for
     * two committee seats. At the activation boundary the checkpoint is
     * canonicalised deterministically:
     * <ul>
     * <li>votes: the lexicographically smallest spelling wins; duplicate
     * aliases are dropped (never counted twice);</li>
     * <li>staked voter maps: one canonical key per identity; the canonical
     * vote wins and the bonded amounts are summed (all of it was really
     * escrowed, so refund/slash accounting keeps every unit).</li>
     * </ul>
     * A PENDING quorum that only existed because one identity was counted
     * twice is reopened; otherwise an old checkpoint could finalize on a
     * quorum the hardened rules never granted. Replay below activation never
     * calls this, so historical results are unchanged.
     */
    public void reconcileIdentityAliases(PredictionConfig cfg) {
        votes = canonicalVotes(votes);
        voteOutcomeByVoter = canonicalOutcomes(voteOutcomeByVoter);
        voteAmountByVoter = canonicalAmounts(voteAmountByVoter);
        // The aggregate outcome weights must be derived from the SAME
        // canonical voter map that pays out. Reusing the pre-hardening weights
        // let one identity's stake count for one outcome at resolution and for
        // the opposite outcome at payout when its aliases backed both sides.
        voteWeights = canonicalWeights(voteOutcomeByVoter, voteAmountByVoter);
        if (PredictionState.PENDING.equals(status) && cfg != null && !cfg.staked && !quorumReached(cfg)) {
            status = PredictionState.OPEN;
            disputeDeadlineSec = 0;
        }
    }

    private static Map<String, String> canonicalVotes(Map<String, String> source) {
        Map<String, String> out = new TreeMap<>();
        Map<String, String> identity = new java.util.HashMap<>();
        for (Map.Entry<String, String> e : new TreeMap<>(source).entrySet()) {
            String key = e.getKey().toLowerCase(java.util.Locale.ROOT);
            if (identity.putIfAbsent(key, e.getKey()) == null) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    private static Map<String, String> canonicalOutcomes(Map<String, String> source) {
        Map<String, String> out = new TreeMap<>();
        Map<String, String> canonicalKey = new java.util.HashMap<>();
        for (Map.Entry<String, String> e : new TreeMap<>(source).entrySet()) {
            String key = e.getKey().toLowerCase(java.util.Locale.ROOT);
            String existing = canonicalKey.putIfAbsent(key, e.getKey());
            if (existing == null) {
                out.put(e.getKey(), e.getValue());
            }
            // A later alias keeps the canonical entry's outcome: one identity
            // has one stance, and the canonical spelling is deterministic.
        }
        return out;
    }

    private static Map<String, BigInteger> canonicalAmounts(Map<String, BigInteger> source) {
        Map<String, BigInteger> out = new TreeMap<>();
        Map<String, String> canonicalKey = new java.util.HashMap<>();
        for (Map.Entry<String, BigInteger> e : new TreeMap<>(source).entrySet()) {
            String key = e.getKey().toLowerCase(java.util.Locale.ROOT);
            String canonical = canonicalKey.putIfAbsent(key, e.getKey());
            String target = canonical == null ? e.getKey() : canonical;
            out.merge(target, e.getValue(), BigInteger::add);
        }
        return out;
    }

    /** Recompute outcome totals from the canonical voter -> stake map. */
    private static Map<String, BigInteger> canonicalWeights(Map<String, String> outcomes,
            Map<String, BigInteger> amounts) {
        Map<String, BigInteger> out = new TreeMap<>();
        for (Map.Entry<String, String> e : outcomes.entrySet()) {
            BigInteger amount = amounts.getOrDefault(e.getKey(), BigInteger.ZERO);
            if (amount.signum() > 0) {
                out.merge(e.getValue(), amount, BigInteger::add);
            }
        }
        return out;
    }

    /** Votes agreeing with the leading outcome; used for M-of-N quorum. */
    public Map<String, Integer> voteTally() {
        Map<String, Integer> tally = new TreeMap<>();
        for (String o : votes.values()) {
            tally.merge(o, 1, Integer::sum);
        }
        return tally;
    }

    public String leadingOutcome() {
        String best = null;
        int bestN = 0;
        for (Map.Entry<String, Integer> e : voteTally().entrySet()) {
            if (e.getValue() > bestN) {
                bestN = e.getValue();
                best = e.getKey();
            }
        }
        return bestN >= 1 ? best : null;
    }

    public boolean quorumReached(PredictionConfig cfg) {
        String leading = leadingOutcome();
        if (leading == null) return false;
        int n = 0;
        for (String o : votes.values()) {
            if (o.equals(leading)) n++;
        }
        return n >= cfg.quorum;
    }

    public JSONArray votesJson() {
        JSONArray a = new JSONArray();
        for (Map.Entry<String, String> e : votes.entrySet()) {
            a.put(new JSONObject().put("address", e.getKey()).put("outcome", e.getValue()));
        }
        return a;
    }
}
