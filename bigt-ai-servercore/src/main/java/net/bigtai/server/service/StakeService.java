package net.bigtai.server.service;

import net.bigtai.core.Address;
import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class StakeService {

    private static final Logger log = LoggerFactory.getLogger(StakeService.class);

    public static final BigInteger MIN_STAKE = net.bigtai.core.StakeWeights.MIN_STAKE;
    /**
     * Cap on the EFFECTIVE balance used for proposer selection, attestation
     * weight, rewards and the justification denominator. Bonds the influence of
     * any single validator (Ethereum's MAX_EFFECTIVE_BALANCE = 32 ETH analog;
     * here 32_000 BIG for a 100 B BIG supply, the same share of supply as
     * 32 ETH / ~120 M ETH). The full bonded amount stays on-chain; only its
     * effective weight is capped.
     */
    public static final BigInteger MAX_EFFECTIVE_BALANCE =
			net.bigtai.core.StakeWeights.MAX_EFFECTIVE_BALANCE;
    /**
     * Withdrawal delay: canonical value 256 epochs × 32 slots = 8192 slots
     * (≈ 7.6 h at 12 s). DERIVED per network via
     * {@link #withdrawalDelayEpochs(long)} so shorter epochs keep the same
     * wall-time bond lock — a hardcoded 256 epochs at 4-slot epochs would let
     * a slashed/exiting validator unbond in ~1.7 h instead of ~7.6 h.
     */
    public static final long WITHDRAWAL_DELAY_EPOCHS = 256;
    /** Canonical slot count the withdrawal delay was defined against (256 × 32). */
    public static final long WITHDRAWAL_DELAY_SLOTS = 8192L;

    /**
     * Per-network withdrawal delay in epochs, preserving the 8192-slot bond lock.
     */
    public static long withdrawalDelayEpochs(long slotsPerEpoch) {
        return Math.ceilDiv(WITHDRAWAL_DELAY_SLOTS, slotsPerEpoch);
    }

    /**
     * Activation delay (Ethereum MAX_SEED_LOOKAHEAD): a deposit becomes active
     * this many epochs + 1 after it is registered.
     */
    public static final long MAX_SEED_LOOKAHEAD = 4;
    /** Minimum validators entering/exiting per epoch (Ethereum churn floor). */
    public static final int MIN_PER_EPOCH_CHURN_LIMIT = 4;
    /** Ethereum CHURN_LIMIT_QUOTIENT. */
    public static final int CHURN_LIMIT_QUOTIENT = 65536;

    /** Validators that may enter/exit per epoch (bounds validator-set churn). */
    public static long churnLimit(long activeCount) {
        return Math.max(MIN_PER_EPOCH_CHURN_LIMIT, activeCount / CHURN_LIMIT_QUOTIENT);
    }

    /**
     * pos_state service holding the recorded per-epoch withdrawal release set
     * (review F-02). Keys are {@code rel_<chainEpoch>}; values are
     * {@code pubkey:amount;...} in release order.
     */
    public static final String WITHDRAW_SERVICE = "withdraw";

    /**
     * Cursor of the last chain epoch whose release tranche was processed. The
     * confirm path advances it one epoch at a time, so a node whose local
     * finality jumps from {@code L} to {@code L+2} still processes {@code L+1}
     * before {@code L+2} (second-review K2 residual).
     */
    static final String WITHDRAW_CURSOR_KEY = "cursor";

    /**
     * The deterministic release set for one chain epoch: withdrawable records
     * ordered by {@code (withdrawableEpoch, pubkey)}, capped at
     * {@code churnLimit}. A pure function of the stake table and the epoch, so
     * every node derives the same set regardless of how confirmations were
     * batched.
     */
    public static List<StakeRecord> deterministicWithdrawalSet(List<StakeRecord> allDeposits, long epoch, long churn) {
        if (allDeposits == null || churn <= 0) {
            return java.util.Collections.emptyList();
        }
        return allDeposits.stream()
                .filter(s -> s != null && s.getPubkey() != null)
                .filter(s -> s.getWithdrawableEpoch() >= 0 && s.getWithdrawableEpoch() <= epoch)
                .sorted(java.util.Comparator
                        .comparingLong((StakeRecord s) -> s.getWithdrawableEpoch())
                        .thenComparing(s -> Utils.HEX.encode(s.getPubkey())))
                .limit(churn)
                .collect(java.util.stream.Collectors.toList());
    }

    /**
     * Graded slash: the bond penalty is {@link #slashingPenalty} (1/16 floor,
     * correlation-scaled up to the whole bond); 1/32 of the PENALTY goes to the
     * whistleblower who proposed the proof, the rest is burned and the
     * remainder of the bond is minted back to the slashed validator as a
     * reorg-aware, withdrawal-delayed refund UTXO (see
     * {@link #mintSlashingRefund}). Enabled by the refund-mint lifecycle wired
     * in alongside {@link #applySlashingBlock} /
     * {@link #applySlashingConfirmed} / {@link #revertSlashingBlock}.
     *
     * <p>
     * Raised from 1/32 to 1/16 (divisor 32 -> 16): a 1/32 bond hit is a
     * rounding error for a coordinated validator that can attempt a mass
     * double-spend, so the equivocation penalty must be economically fatal
     * rather than cosmetic. Consensus constant — every node must run the same
     * value.
     */
    public static final int SLASH_PENALTY_DIVISOR = 16;
    /**
     * Correlation-penalty multiplier: the bond actually burned is at least
     * {@code CORRELATION_PENALTY_MULTIPLIER × (stake slashed in the window /
     * total effective stake)}, capped at the whole bond.
     *
     * <p>
     * A fixed 1/16 hit is not a deterrent for a COORDINATED equivocation: the
     * attacker keeps 15/16 of the bond while gaining the double-spend. Scaling
     * the penalty by how much stake was slashed at the same time makes the cost
     * rise with the size of the attack, so the threshold where an attack becomes
     * possible (1/3 of stake) is exactly the point where the whole bond is at
     * risk: 3 × 1/3 = 1. A lone misbehaving validator in a large set still pays
     * only the {@link #SLASH_PENALTY_DIVISOR} floor.
     */
    public static final int CORRELATION_PENALTY_MULTIPLIER = 3;
    /**
     * Rolling window (in epochs) over which concurrently-slashed stake is
     * summed for the correlation penalty. It equals the network's withdrawal
     * delay (1,024 epochs on 8-slot mainnet, 8,192 slots), so an attacker
     * cannot space equivocations beyond a short window and still withdraw.
     * Derived from chain parameters, never wall-clock time.
     */
    public static long correlationPenaltyWindowEpochs(long slotsPerEpoch) {
        return withdrawalDelayEpochs(slotsPerEpoch);
    }
    /**
     * Whistleblower share of the slashed penalty. Raised from 1/512 to 1/32:
     * with the correlation schedule a coordinated slash burns up to the whole
     * bond, and a 1/512 cut (0.012% of the bond) is too small to pay for the
     * monitoring and proof-submission work that detection requires.
     */
    public static final int WHISTLEBLOWER_REWARD_DIVISOR = 32;
    /** Synthetic output index for the store-level slashing refund UTXO mint. */
    public static final long SLASHING_REFUND_OUTPUT_INDEX = 1L;
    /**
     * Synthetic output index for the store-level whistleblower reward UTXO mint.
     */
    private static final long SLASHING_REPORTER_OUTPUT_INDEX = 2L;
    /**
     * Synthetic output index for the protocol reserve transfer of the penalty
     * remainder (penalty minus whistleblower share). Keeping it unspent
     * preserves total supply: the confiscated bond value is moved, not burned.
     */
    public static final long SLASHING_SINK_OUTPUT_INDEX = 3L;
    public static final String STAKE_DATA_CLASS = "StakeDeposit";
    public static final String SLASHING_DATA_CLASS = "SlashingProof";
    public static final String EXIT_DATA_CLASS = "ExitRequest";

    /**
     * M1 (consensus review 2026-12-23): the per-validator lifecycle conflict
     * key for a STAKE/EXIT/SLASHING block, independent of the wrapper's own
     * position and signature. One beacon cannot accept two different lifecycle
     * transitions for the same validator: without this, both are applied in
     * sequence and per-validator generation/ledger state diverges from the
     * single-transition outcome (a beacon can exit+stake or stake+slash the
     * same key). Returns null for non-lifecycle or unparseable blocks so the
     * ordinary reference conflict path decides them.
     */
    public static String lifecycleConflictKey(Block block, BlockStoreInterface store) {
        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return null;
        }
        Transaction tx = block.getTransactions().get(0);
        if (tx == null || tx.getData() == null) {
            return null;
        }
        try {
            BlockType type = block.getBlockType();
            if (type == BlockType.BLOCKTYPE_STAKE) {
                if (!STAKE_DATA_CLASS.equals(tx.getDataClassName())) {
                    return null;
                }
                byte[][] parts = parseStakeDepositData(tx.getData());
                if (parts == null || parts.length == 0 || parts[0] == null
                        || parts[0].length == 0) {
                    return null;
                }
                return "lifecycle:" + Utils.HEX.encode(parts[0]);
            }
            if (type == BlockType.BLOCKTYPE_EXIT) {
                if (!EXIT_DATA_CLASS.equals(tx.getDataClassName())) {
                    return null;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
                Object pk = data.get("pubkey");
                if (!(pk instanceof String) || ((String) pk).isEmpty()) {
                    return null;
                }
                return "lifecycle:" + Utils.HEX.encode(Utils.HEX.decode((String) pk));
            }
            if (type == BlockType.BLOCKTYPE_SLASHING) {
                if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName())) {
                    return null;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
                if (Boolean.TRUE.equals(data.get("proposal"))) {
                    NetworkParameters params = block.getParams();
                    if (params == null && store != null) {
                        try {
                            params = store.getParams();
                        } catch (Exception ignore) {
                            params = null;
                        }
                    }
                    Block b1 = parseEvidenceBeacon(data.get("beacon1"), params);
                    net.bigtai.core.SlotData sd = slotDataOfBeacon(b1);
                    if (sd == null) {
                        return null;
                    }
                    byte[] proposer = null;
                    if (store != null && params != null) {
                        proposer = expectedProposerPubkey(sd.getSlot(), store,
                                Math.max(1L, params.getSlotsPerEpoch()));
                    }
                    if (proposer != null && proposer.length > 0) {
                        return "lifecycle:" + Utils.HEX.encode(proposer);
                    }
                    return "lifecycle:proposal-slot:" + sd.getSlot();
                }
                Object att1 = data.get("attestation1");
                if (data.get("bridgeSigning1") != null) {
                    net.bigtai.core.BridgeSigningRecord record =
                            SlashingService.parseBridgeSigningRecord(data.get("bridgeSigning1"));
                    byte[] pk = record == null ? null : record.signerPubkeyBytes();
                    if (pk == null || pk.length == 0) {
                        return null;
                    }
                    return "lifecycle:" + Utils.HEX.encode(pk);
                }
                if (att1 == null) {
                    return null;
                }
                AttestationData attestation = att1 instanceof AttestationData existing
                        ? existing : Json.jsonmapper().convertValue(att1, AttestationData.class);
                byte[] pk = attestation == null ? null : attestation.getValidatorPubkey();
                if (pk == null || pk.length == 0) {
                    return null;
                }
                return "lifecycle:" + Utils.HEX.encode(pk);
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }
    /** 2026-12-21 review item 33: replay protection for a signed exit nonce. */
    public static final String EXIT_NONCE_SERVICE = "exitnonce";

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired(required = false)
    private net.bigtai.server.config.ServerConfiguration serverConfiguration;

    @Autowired
    @Lazy
    private CacheBlockPrototypeService cacheBlockPrototypeService;

    @Autowired
    private CacheBlockService cacheBlockService;

    @Autowired
    private BlockSaveService blockSaveService;

    /**
     * Slot-tick interval (pos.slotIntervalMs); must match SlotService's epoch base.
     */
    @org.springframework.beans.factory.annotation.Value("${pos.slotIntervalMs:12000}")
    private long slotIntervalMs = SlotService.SLOT_DURATION_MS;

    /**
     * This node's configured validator key (pos.validatorKey), hex. When set,
     * SLASHING blocks proposed by this node carry it as the whistleblower
     * identity and receive the 1/32-of-penalty reporter reward.
     */
    @org.springframework.beans.factory.annotation.Value("${pos.validatorKey:}")
    private String configuredValidatorKeyHex = "";

    /**
     * Password-protected keystore alternative (see pass.md). Only the
     * plaintext pubkey identity is read from it here — no password needed.
     * Wins over the hex property when set.
     */
    @org.springframework.beans.factory.annotation.Value("${pos.validatorKeyFile:}")
    private String validatorKeyFile = "";

    public long getEffectiveStake(byte[] pubkey, BlockStoreInterface store) throws Exception {
        StakeRecord stake = store.getStakeDeposit(pubkey);
        // The activation delay is enforced here too: a deposit is not yet active
        // (cannot attest) until the CURRENT CHAIN epoch reaches its activation
        // epoch. Same chain-derived domain on every node.
        if (stake == null || stake.isSlashed() || stake.getActivatedEpoch() < 0)
            return 0L;
        if (stake.getActivatedEpoch() > SlotService.currentChainEpoch(store, networkParameters.getSlotsPerEpoch()))
            return 0L;
        return effectiveBalance(stake.getAmount()).longValue();
    }

    /**
     * Chain-derived activation epoch for a STAKE deposit block: the deposit's
     * chain epoch (parent beacon chainlength / SLOTS_PER_EPOCH) plus
     * {@link #MAX_SEED_LOOKAHEAD} + 1. The FIRST epoch (chain epoch 0) is the
     * genesis bootstrap window — those deposits activate immediately so the
     * initial validator set can start producing beacons (no validators yet
     * means no beacons, so no chain position to delay against). Fully
     * deterministic: derived from the block's parent chain, never from wall
     * clock or gossip save order.
     */
    /**
     * F9 (2026-12-04 review): the activation delay applied to a deposit, in
     * epochs. A churn-deferred deposit starts its delay from the LATER apply
     * epoch, never from its original position.
     */
    public static long activationDelayEpochs() {
        return MAX_SEED_LOOKAHEAD + 1L;
    }

    private long depositActivationEpoch(Block block, BlockStoreInterface store) {
        long depositEpoch;
        try {
            depositEpoch = chainEpochOf(block, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // STK-N18 (2026-12-13 review): falling back to the local confirmed
            // tip made two nodes derive different activation epochs for the same
            // deposit. A missing/unreadable parent defers the confirmation.
            throw new net.bigtai.server.data.TransientCheckException(
                    "deposit activation position is not derivable for "
                            + block.getHashAsString(), e);
        }
        if (depositEpoch <= 0) {
            return 0L; // genesis bootstrap window — activate immediately
        }
        return depositEpoch + MAX_SEED_LOOKAHEAD + 1;
    }

    /**
     * True when {@code record} is a configured genesis bootstrap identity: it
     * has no STAKE block to confirm but carries the synthetic marker transaction
     * hash written by {@link net.bigtai.store.GenesisValidatorSeeds}. A legacy
     * off-chain base deposit has neither.
     */
    public static boolean isGenesisSeed(StakeRecord record) {
        return record != null && record.getBlockHash() == null && record.getTxHash() != null;
    }

    /**
     * True when {@code pubkey} is a genesis/bootstrap validator identity: either
     * configured as a genesis validator or still carrying the seeded (block-less)
     * deposit row. This is a genesis fact, not local mutable stake state, and is
     * used to keep a seed's first re-stake activation at epoch 0 on every node.
     */
    public static boolean isGenesisSeedIdentity(byte[] pubkey, BlockStoreInterface store) {
        if (pubkey == null) {
            return false;
        }
        if (net.bigtai.store.GenesisValidatorSeeds.configuredSeed(pubkey) != null) {
            return true;
        }
        if (store == null) {
            return false;
        }
        try {
            return isGenesisSeed(store.getStakeDeposit(pubkey));
        } catch (UnsupportedOperationException unsupported) {
            return false;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "genesis seed identity is not readable for " + Utils.HEX.encode(pubkey), e);
        }
    }

    /** True when {@code stakeBlock} submits a STAKE for a genesis seed identity. */
    public static boolean isGenesisSeedStake(Block stakeBlock, BlockStoreInterface store) {
        if (stakeBlock == null || stakeBlock.getTransactions() == null
                || stakeBlock.getTransactions().isEmpty()) {
            return false;
        }
        try {
            Transaction tx = stakeBlock.getTransactions().get(0);
            if (!STAKE_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
                return false;
            }
            if (isSeedReplacement(stakeBlock.getHash(), store)) {
                return true;
            }
            byte[][] parts = parseStakeDepositData(tx.getData());
            return parts.length > 0 && isGenesisSeedIdentity(parts[0], store);
        } catch (UnsupportedOperationException unsupported) {
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * pos_state service recording that a genesis seed was replaced by its first
     * real STAKE block. The marker is keyed by that STAKE block hash and holds
     * the seed amount. It keeps the bootstrap identity's activation at epoch 0
     * (review finding 1) and lets an unwind restore the seed row exactly.
     */
    public static final String SEED_REPLACEMENT_SERVICE = "genseed";
    private static final String SEED_REPLACEMENT_PUBKEY_PREFIX = "p_";

    /** Remember that {@code stakeBlock} replaced the seed for {@code pubkey}. */
    public static void recordSeedReplacement(Block stakeBlock, byte[] pubkey, BigInteger seedAmount,
            BlockStoreInterface store) {
        if (stakeBlock == null || pubkey == null || seedAmount == null || store == null) {
            return;
        }
        try {
            byte[] blockValue = seedAmount.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            store.savePosState(SEED_REPLACEMENT_SERVICE, stakeBlock.getHash().toString(), blockValue);
            // Also key by validator so a top-up that is reverted after the
            // replacing block is already gone can still restore the seed.
            store.savePosState(SEED_REPLACEMENT_SERVICE,
                    SEED_REPLACEMENT_PUBKEY_PREFIX + Utils.HEX.encode(pubkey),
                    (seedAmount + "|" + stakeBlock.getHash()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // F2: the marker is transition state. Swallowing the write let a
            // confirmation commit the replacement without the identity fact
            // every node derives from it; abort the batch instead.
            throw new net.bigtai.server.data.TransientCheckException(
                    "Could not record genesis-seed replacement for " + stakeBlock.getHashAsString(), e);
        }
    }

    /** True when this STAKE block replaced a genesis seed. */
    public static boolean isSeedReplacement(Sha256Hash stakeBlockHash, BlockStoreInterface store) {
        if (stakeBlockHash == null || store == null) {
            return false;
        }
        try {
            return store.getPosState(SEED_REPLACEMENT_SERVICE, stakeBlockHash.toString()) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** The seed amount recorded for a replacing STAKE block, or {@code null}. */
    public static BigInteger seedReplacementAmount(Sha256Hash stakeBlockHash, BlockStoreInterface store) {
        if (stakeBlockHash == null || store == null) {
            return null;
        }
        try {
            byte[] value = store.getPosState(SEED_REPLACEMENT_SERVICE, stakeBlockHash.toString());
            return value == null ? null : parseSeedReplacementAmount(value);
        } catch (Exception e) {
            return null;
        }
    }

    /** The seed amount recorded for a validator whose seed was replaced, or {@code null}. */
    public static BigInteger seedReplacementAmountForPubkey(byte[] pubkey, BlockStoreInterface store) {
        if (pubkey == null || store == null) {
            return null;
        }
        try {
            byte[] value = store.getPosState(SEED_REPLACEMENT_SERVICE,
                    SEED_REPLACEMENT_PUBKEY_PREFIX + Utils.HEX.encode(pubkey));
            return value == null ? null : parseSeedReplacementAmount(value);
        } catch (Exception e) {
            return null;
        }
    }

    private static BigInteger parseSeedReplacementAmount(byte[] value) {
        String text = new String(value, java.nio.charset.StandardCharsets.UTF_8).trim();
        int sep = text.indexOf('|');
        if (sep >= 0) {
            text = text.substring(0, sep);
        }
        return new BigInteger(text);
    }

    private static Sha256Hash seedReplacementBlockForPubkey(byte[] pubkey, BlockStoreInterface store) {
        if (pubkey == null || store == null) {
            return null;
        }
        try {
            byte[] value = store.getPosState(SEED_REPLACEMENT_SERVICE,
                    SEED_REPLACEMENT_PUBKEY_PREFIX + Utils.HEX.encode(pubkey));
            if (value == null) {
                return null;
            }
            String text = new String(value, java.nio.charset.StandardCharsets.UTF_8).trim();
            int sep = text.indexOf('|');
            return sep < 0 ? null : Sha256Hash.wrap(text.substring(sep + 1));
        } catch (Exception e) {
            return null;
        }
    }

    /** Drop the marker once the replacing STAKE block (or its seed) is gone. */
    public static void clearSeedReplacement(Sha256Hash stakeBlockHash, BlockStoreInterface store) {
        clearSeedReplacement(stakeBlockHash, null, store);
    }

    private static void clearSeedReplacement(Sha256Hash stakeBlockHash, byte[] pubkey,
            BlockStoreInterface store) {
        if (store == null) {
            return;
        }
        try {
            if (stakeBlockHash != null) {
                store.deletePosState(SEED_REPLACEMENT_SERVICE, stakeBlockHash.toString());
            }
            if (pubkey != null) {
                store.deletePosState(SEED_REPLACEMENT_SERVICE,
                        SEED_REPLACEMENT_PUBKEY_PREFIX + Utils.HEX.encode(pubkey));
            }
        } catch (Exception e) {
            log.debug("Could not clear genesis-seed replacement {}: {}", stakeBlockHash, e.getMessage());
        }
    }

    /**
     * Restore the configured genesis seed row after its first STAKE block was
     * reorged away. Returns false when the block was not a seed replacement.
     */
    private static boolean restoreSeedReplacement(Block stakeBlock, StakeRecord replaced,
            BlockStoreInterface store) throws Exception {
        if (stakeBlock == null || replaced == null) {
            return false;
        }
        byte[] pubkey = replaced.getPubkey();
        BigInteger seedAmount = seedReplacementAmount(stakeBlock.getHash(), store);
        Sha256Hash replacingBlock = stakeBlock.getHash();
        if (seedAmount == null) {
            seedAmount = seedReplacementAmountForPubkey(pubkey, store);
            replacingBlock = seedReplacementBlockForPubkey(pubkey, store);
        }
        if (seedAmount == null) {
            return false;
        }
        store.updateStakeDepositAmount(pubkey, seedAmount.longValue(), null,
                net.bigtai.store.GenesisValidatorSeeds.seedMarker(pubkey), 0L);
        // The restored genesis seed is uncommitted again; a commitment added by
        // the reverted STAKE must not survive as a branch-local divergence.
        store.updateStakeDepositRandaoCommitment(pubkey, null);
        store.clearStakeSlashing(pubkey);
        store.clearStakeExit(pubkey);
        clearSeedReplacement(stakeBlock.getHash(), pubkey, store);
        if (replacingBlock != null) {
            clearSeedReplacement(replacingBlock, pubkey, store);
        }
        log.info("Reorg: restored genesis validator seed for pubkey={} (block {})",
                Utils.HEX.encode(pubkey), stakeBlock.getHashAsString());
        return true;
    }

    /** Capped effective balance for a stake amount (bounded influence). */
    public static BigInteger effectiveBalance(BigInteger amount) {
        return net.bigtai.core.StakeWeights.effectiveBalance(amount);
    }

    /** Capped effective balance of a validator record. */
    public static BigInteger effectiveBalance(StakeRecord stake) {
        return net.bigtai.core.StakeWeights.effectiveBalance(stake);
    }

    /**
     * Serializes {@code pubkey} + {@code withdrawalCredentials} + optional
     * proof-of-possession into the STAKE tx payload.
     */
    public static byte[] buildStakeDepositData(byte[] pubkey, byte[] withdrawalCredentials) {
        return buildStakeDepositData(pubkey, withdrawalCredentials, null, null);
    }

    public static byte[] buildStakeDepositData(byte[] pubkey, byte[] withdrawalCredentials, byte[] proofOfPossession) {
        return buildStakeDepositData(pubkey, withdrawalCredentials, proofOfPossession, null);
    }

    /**
     * Serializes a STAKE deposit including the validator's per-block RANDAO
     * proposer commitment (2026-12-23 decision 3 / H2). Every accepted STAKE
     * must carry the 32-byte commitment; the builder still accepts null so
     * tests can construct malformed payloads for validation rejection.
     */
    public static byte[] buildStakeDepositData(byte[] pubkey, byte[] withdrawalCredentials,
            byte[] proofOfPossession, byte[] randaoCommitment) {
        if (randaoCommitment != null
                && randaoCommitment.length != AttestationData.MAX_RANDAO_FIELD_BYTES) {
            throw new IllegalArgumentException("RANDAO proposer commitment must be 32 bytes");
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeInt(pubkey.length);
            dos.write(pubkey);
            if (withdrawalCredentials != null) {
                dos.writeInt(withdrawalCredentials.length);
                dos.write(withdrawalCredentials);
            } else {
                dos.writeInt(0);
            }
            // H6: P signs (creds ‖ funding outpoint). Without it, anyone could
            // bind a victim's validator pubkey to attacker-controlled creds and
            // receive that validator's leak mints and slash refunds.
            if (proofOfPossession != null) {
                dos.writeInt(proofOfPossession.length);
                dos.write(proofOfPossession);
            } else {
                dos.writeInt(0);
            }
            if (randaoCommitment != null) {
                dos.writeInt(randaoCommitment.length);
                dos.write(randaoCommitment);
            }
            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** Domain separator for the STAKE proof of possession. */
    public static final String STAKE_POP_DOMAIN = "bigtai/stake/pop/v1";

    /**
     * H6: the message a STAKE's validator key signs to prove it controls the
     * withdrawal credentials and the funding outpoint:
     * {@code H(domain ‖ creds.len ‖ creds ‖ fundingBlock ‖ fundingTx ‖ index)}.
     */
    public static Sha256Hash stakeProofHash(byte[] creds, Sha256Hash fundingBlockHash,
            Sha256Hash fundingTxHash, long fundingIndex) {
        byte[] domain = STAKE_POP_DOMAIN.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int credsLen = creds == null ? 0 : creds.length;
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(domain.length + 4 + credsLen + 32 + 32 + 8);
        buf.put(domain);
        buf.putInt(credsLen);
        if (credsLen > 0) {
            buf.put(creds);
        }
        buf.put((fundingBlockHash == null ? Sha256Hash.ZERO_HASH : fundingBlockHash).getBytes());
        buf.put((fundingTxHash == null ? Sha256Hash.ZERO_HASH : fundingTxHash).getBytes());
        buf.putLong(fundingIndex);
        return Sha256Hash.of(buf.array());
    }

    /**
     * N19 (2026-12-14 review): index a valid STAKE block's key as soon as the
     * block is stored, not only when this node confirms/applies it. A node
     * validating a competing branch would otherwise be unable to decode that
     * branch's compact attestations and could never adopt it.
     */
    public static void rememberStakeKey(Block block, BlockStoreInterface store) {
        if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_STAKE
                || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!STAKE_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        try {
            byte[] pubkey = parseStakeDepositData(tx.getData())[0];
            ValidatorPubkeyStore.remember(pubkey, store);
        } catch (Exception e) {
            // Malformed deposit data is rejected by validation; nothing to index.
        }
    }

    /**
     * Parses {@link #buildStakeDepositData}; returns
     * {@code {pubkey, withdrawalCredentials, proofOfPossession, randaoCommitment}}.
     * The commitment entry is {@code null} for a legacy payload that ends before
     * the field.
     */
    public static byte[][] parseStakeDepositData(byte[] data) throws IOException {
        DataInputStream dis = new DataInputStream(new ByteArrayInputStream(data));
        int plen = dis.readInt();
        if (plen <= 0 || plen > 64 * 1024) {
            throw new IOException("invalid STAKE validator pubkey length: " + plen);
        }
        byte[] pubkey = new byte[plen];
        dis.readFully(pubkey);
        int clen = dis.readInt();
        if (clen < 0 || clen > 64 * 1024) {
            throw new IOException("invalid STAKE credentials length: " + clen);
        }
        byte[] creds = null;
        if (clen > 0) {
            creds = new byte[clen];
            dis.readFully(creds);
        }
        byte[] proof = null;
        int popLen = dis.available() >= 4 ? dis.readInt() : 0;
        if (popLen < 0 || popLen > 1024 * 1024) {
            throw new IOException("invalid STAKE proof length: " + popLen);
        }
        if (popLen > 0) {
            proof = new byte[popLen];
            dis.readFully(proof);
        }
        byte[] commitment = null;
        int commitLen = dis.available() >= 4 ? dis.readInt() : 0;
        if (commitLen != 0 && commitLen != AttestationData.MAX_RANDAO_FIELD_BYTES) {
            throw new IOException("invalid STAKE RANDAO commitment length: " + commitLen);
        }
        if (commitLen > 0) {
            commitment = new byte[commitLen];
            dis.readFully(commitment);
        }
        if (dis.available() != 0) {
            throw new IOException("trailing bytes in STAKE deposit payload");
        }
        return new byte[][] { pubkey, creds, proof, commitment };
    }

    /** The validator RANDAO commitment carried by a STAKE payload, or null. */
    public static byte[] randaoCommitmentFromStakeBlock(Block stakeBlock) {
        if (stakeBlock == null || stakeBlock.getBlockType() != BlockType.BLOCKTYPE_STAKE
                || stakeBlock.getTransactions() == null || stakeBlock.getTransactions().isEmpty()) {
            return null;
        }
        Transaction tx = stakeBlock.getTransactions().get(0);
        if (!STAKE_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return null;
        }
        try {
            byte[][] parts = parseStakeDepositData(tx.getData());
            return parts.length > 3 ? parts[3] : null;
        } catch (IOException e) {
            return null;
        }
    }

    public void processDeposit(UTXO utxo, byte[] withdrawalCredentials,
            PQKey depositKey, BlockStoreInterface store) throws Exception {
        if (utxo.getValue().getValue().compareTo(MIN_STAKE) < 0) {
            throw new IllegalArgumentException("Stake must be at least " + MIN_STAKE);
        }

        // Build the STAKE block on a known-valid block (the max confirmed
        // reward) rather than a prototype whose predecessor tips may
        // not be persisted yet (NoBlockException on saveBlock).
        TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
        Block head = store.get(maxConfirmedReward.getBlockHash());
        Block b = Block.createBlock(networkParameters, head, head);
        b.setBlockType(BlockType.BLOCKTYPE_STAKE);

        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(STAKE_DATA_CLASS);

        Script script = utxo.getScript();
        if (script == null) {
            script = new Script(new byte[0]);
        }
        TransactionInput input = tx.addInput(utxo.getBlockHash(), utxo.getTxHash(), utxo.getIndex(), script);
        // With the v1 fee schedule a STAKE protocol message is fee-exempt and
        // must not silently burn the legacy flat fee. Legacy chains keep the
        // historical stake-output amount.
        Coin stakeOutput = networkParameters != null && networkParameters.isFeeScheduleActive()
                ? utxo.getValue() : utxo.getValue().subtract(Coin.FEE_DEFAULT);
        tx.addOutput(stakeOutput, depositKey);

        // H6: prove possession of the validator key over the credentials AND
        // the funding outpoint before the deposit can bind them.
        byte[] proof = depositKey.sign(stakeProofHash(withdrawalCredentials, utxo.getBlockHash(),
                utxo.getTxHash(), utxo.getIndex())).serialize();
        byte[] randaoCommitment = RandaoService.proposerCommitment(depositKey);
        tx.setData(buildStakeDepositData(depositKey.getPubKey(), withdrawalCredentials, proof,
                randaoCommitment));

        // Sign the stake input with the depositor key (P2PKH: sig + pubkey).
        Sha256Hash sighash = tx.hashForSignature(0, script.getProgram(), Transaction.SigHash.ALL, false);
        SignatureBundle sig = depositKey.sign(sighash);
        input.setScriptSig(ScriptBuilder.createInputScriptForPQ(sig, depositKey));

        b.addTransaction(tx);

        // Saving the STAKE block triggers applyStakeBlock via BlockSaveService,
        // which derives the validator-set record from the block (chain-derived)
        // rather than this local HTTP call.
        blockSaveService.saveBlock(b, store);

        log.info("Stake deposit: {} BIG from pubkey={}", utxo.getValue(),
                Utils.HEX.encode(depositKey.getPubKey()));
    }

    /**
     * R1 (2026-12-04 review): decode a STAKE block into a read-only
     * {@link StakeRecord}. Used to enumerate deposits that exist on a branch
     * but were never applied to THIS node's stake table (a validator staked on
     * another branch was otherwise invisible to that branch's election set).
     *
     * <p>Pure: reads the block's transaction and output, computes the
     * chain-derived activation epoch, and never writes.
     */
    public static StakeRecord stakeRecordFromBlock(Block block, BlockStoreInterface store,
            net.bigtai.params.NetworkParameters params) {
        if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_STAKE
                || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return null;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!STAKE_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return null;
        }
        byte[][] parts;
        try {
            parts = parseStakeDepositData(tx.getData());
        } catch (java.io.IOException e) {
            return null;
        }
        Coin amount = null;
        for (int i = 0; i < tx.getOutputs().size(); i++) {
            TransactionOutput out = tx.getOutput(i);
            if (out.getValue().isBIG()) {
                amount = out.getValue();
                break;
            }
        }
        if (amount == null || amount.getValue().compareTo(MIN_STAKE) < 0) {
            return null;
        }
        StakeRecord record = new StakeRecord(parts[0], amount.getValue(), parts[1]);
        record.setBlockHash(block.getHash());
        record.setTxHash(tx.getHash());
        if (parts.length > 3 && parts[3] != null) {
            record.setRandaoCommitment(parts[3]);
        }
        long depositEpoch = 0L;
        Block parent;
        try {
            parent = store.get(block.getPrevBlockHash());
        } catch (Exception e) {
            // K6/H5: an unreadable parent is missing chain state, not "epoch 0".
            throw new net.bigtai.server.data.TransientCheckException(
                    "STAKE parent is not readable for activation", e);
        }
        if (parent == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "STAKE parent is not present for activation");
        }
        if (parent.getBlockType() == BlockType.BLOCKTYPE_BEACON
                && parent.getTransactions() != null && !parent.getTransactions().isEmpty()) {
            net.bigtai.core.RewardInfo ri;
            try {
                ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(parent.getTransactions().get(0).getData());
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "STAKE parent reward header is unreadable", e);
            }
            if (ri == null || ri.getChainlength() < 0 || params.getSlotsPerEpoch() <= 0) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "STAKE parent position is not derivable");
            }
            depositEpoch = ri.getChainlength() / params.getSlotsPerEpoch();
        } else if (parent.getBlockType() != BlockType.BLOCKTYPE_INITIAL) {
            // K4: only a beacon (or genesis) parent carries a position.
            return null;
        }
        long activation = depositEpoch <= 0 ? 0L : depositEpoch + MAX_SEED_LOOKAHEAD + 1;
        record.setActivatedEpoch(activation);
        return record;
    }

    /**
     * Chain-derived validator-set application: derives a deposit from a
     * (validated) STAKE block and records it in the stake table, then locks the
     * bonded output so the funds are not freely spendable. Supports top-ups:
     * a new STAKE block for an already-deposited pubkey ACCUMULATES its amount.
     * Idempotent (re-save of the same block is a no-op).
     */
    public void applyStakeBlock(Block block, BlockStoreInterface store) throws Exception {
        applyStakeBlockChanged(block, store, -1L, null);
    }

    /**
     * F9 (2026-12-04 review): applies a STAKE block at an explicit activation
     * epoch. A deposit held back by the per-epoch churn queue is applied in a
     * LATER epoch, and its activation delay must run from that apply epoch —
     * otherwise deferral would be cosmetic and the validator would activate
     * immediately.
     */
    /**
     * Branch-scoped STAKE application: the confirming beacon fixes the branch
     * position whose finalized-release predicate decides whether a re-stake is
     * accepted. The branch is an explicit parameter, never thread-local state.
     */
    public void applyStakeBlockOnBranch(Block block, BlockStoreInterface store, long activationEpochOverride,
            Block confirmingBeacon) throws Exception {
        applyStakeBlockChanged(block, store, activationEpochOverride, confirmingBeacon);
    }

    public void applyStakeBlock(Block block, BlockStoreInterface store, long activationEpochOverride)
            throws Exception {
        applyStakeBlockChanged(block, store, activationEpochOverride, null);
    }

    /**
     * Branch-scoped STAKE application that reports whether state changed.
     *
     * @return true when this call changed stake/bond state; false when the STAKE
     *         was rejected, inapplicable, or an idempotent replay. Callers use
     *         this to avoid consuming a churn join slot for a dropped STAKE.
     */
    public boolean applyStakeBlockChanged(Block block, BlockStoreInterface store, long activationEpochOverride,
            Block confirmingBeacon) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_STAKE || block.getTransactions().isEmpty()) {
            return false;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!STAKE_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return false;
        }
        byte[][] parts;
        try {
            parts = parseStakeDepositData(tx.getData());
        } catch (IOException e) {
            log.debug("STAKE block {} has malformed deposit data, skipping: {}",
                    block.getHashAsString(), e.getMessage());
            return false;
        }
        byte[] pubkey = parts[0];
        byte[] creds = parts[1];
        byte[] stakeCommitment = parts.length > 3 ? parts[3] : null;
        // H2: every post-cut STAKE (including a genesis seed's first STAKE)
        // must publish its 32-byte RANDAO proposer commitment. Only configured
        // genesis-seed rows with no STAKE block may remain uncommitted.
        if (stakeCommitment == null
                || stakeCommitment.length != net.bigtai.core.AttestationData.MAX_RANDAO_FIELD_BYTES) {
            log.warn("STAKE {} rejected: missing 32-byte RANDAO proposer commitment",
                    block.getHashAsString());
            return false;
        }

        ValidatorPubkeyStore.remember(pubkey, store);

        Coin amount = null;
        long outputIndex = -1;
        for (int i = 0; i < tx.getOutputs().size(); i++) {
            TransactionOutput out = tx.getOutput(i);
            if (out.getValue().isBIG()) {
                amount = out.getValue();
                outputIndex = i;
                break;
            }
        }
        if (amount == null || amount.getValue().compareTo(MIN_STAKE) < 0) {
            return false;
        }

        // H6: the FIRST deposit fixes the withdrawal credentials, and a top-up
        // may not silently re-point them. Without this, a deposit made under an
        // attacker-chosen creds could be followed by the victim's own top-up
        // while every leak mint and slash refund still paid the attacker.
        StakeRecord localExisting = store.getStakeDeposit(pubkey);
        StakeRecord existingForCreds;
        Block branchBeacon = confirmingBeacon;
        Boolean branchAccepted = null;
        if (branchBeacon != null) {
            Sha256Hash branchAnchor = branchAnchorBefore(branchBeacon.getHash(), store);
            existingForCreds = stakeGenerationOnBranch(pubkey, branchAnchor, store);
        } else {
            Sha256Hash branchAnchor = block.getPrevBlockHash();
            if (branchAnchor == null) {
                existingForCreds = localExisting;
            } else {
                existingForCreds = stakeGenerationOnBranch(pubkey, branchAnchor, store);
                if (existingForCreds == null
                        && !stakeBranchHasLifecycleEvidence(branchAnchor, store)) {
                    // Legacy direct-apply fixture with no branch lifecycle
                    // evidence at all: preserve the local-row H6/credential
                    // behavior. A branch with evidence always wins above.
                    existingForCreds = localExisting;
                }
            }
        }
        if (branchBeacon != null) {
            branchAccepted = stakeAcceptedOnBranch(block, branchBeacon, store);
            if (!branchAccepted) {
                log.info("STAKE {} rejected: not an accepted generation on branch {}",
                        block.getHashAsString(), branchBeacon.getHashAsString());
                return false;
            }
            // A branch-accepted re-stake replaces the previous (retired)
            // generation even when this node still holds its old local row.
            if (isRetiredGeneration(existingForCreds, block.getHash())) {
                retireOldGeneration(pubkey, existingForCreds, store);
                existingForCreds = null;
            }
        } else {
            // H6 (2026-12-09 review): a slashed or exited key is retired. Re-staking
            // it would add a bond that the existing slash/withdrawal state never
            // clears (the bond stays locked), and the old evidence could be replayed
            // against the new bond with a different reporter.
            // R-12 (2026-12-15 review): a slashed/exited seed is retired too. The
            // old seed exemption let it re-stake, activate at epoch 0 and escape the
            // slash state forever.
            // The one exception is the same finalized-release re-stake predicate
            // the verifier and fold use: a branch-accepted replacement generation.
            if (existingForCreds != null && (existingForCreds.isSlashed() || existingForCreds.isExiting())) {
                boolean acceptedReStake = !existingForCreds.isSlashed()
                        && isRetiredGeneration(existingForCreds, block.getHash())
                        && block.getPrevBlockHash() != null
                        && stakeResteakAcceptedOnBranch(pubkey, block.getPrevBlockHash(), store);
                if (!acceptedReStake) {
                    log.warn("STAKE for slashed/exited key {} rejected (H6)", Utils.HEX.encode(pubkey));
                    return false;
                }
                retireOldGeneration(pubkey, existingForCreds, store);
                existingForCreds = null;
            }
        }
        if (existingForCreds != null && !isGenesisSeed(existingForCreds)
                && !sameCredentials(existingForCreds.getWithdrawalCredentials(), creds)) {
            log.warn("STAKE top-up for pubkey={} changes withdrawal credentials; rejecting the top-up",
                    Utils.HEX.encode(pubkey));
            return false;
        }
        // 2026-12-23 decision 3: the RANDAO proposer commitment is fixed by the
        // validator's first on-chain registration. A later STAKE may repeat it
        // (or omit it in a legacy fixture) but must never replace it.
        if (stakeCommitment != null) {
            byte[] existingCommitment = existingForCreds == null ? null
                    : existingForCreds.getRandaoCommitment();
            if (existingCommitment == null && existingForCreds != null
                    && existingForCreds.getBlockHash() != null) {
                try {
                    existingCommitment = randaoCommitmentFromStakeBlock(
                            store.get(existingForCreds.getBlockHash()));
                } catch (Exception e) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "existing STAKE commitment is not readable for " + Utils.HEX.encode(pubkey), e);
                }
            }
            if (existingCommitment != null && !java.util.Arrays.equals(existingCommitment, stakeCommitment)) {
                log.warn("STAKE top-up for pubkey={} changes the RANDAO proposer commitment; rejecting",
                        Utils.HEX.encode(pubkey));
                return false;
            }
        }

        // C6: the bonded OUTPUT is the unit of bond identity, so it is recorded
        // before anything touches the aggregate. The insert is idempotent on
        // (blockhash, txhash, outputindex): a replay, a reorg re-apply and the
        // bond-set seeding all converge on one row.
        boolean bondModel = stateTransitionActive(block, store);
        // C-6: a bond output that is already spent by a real block (a replayed
        // withdrawal or a consumed output) must not be applied again.
        net.bigtai.core.UTXO bondedBefore = store.getTransactionOutput(block.getHash(), tx.getHash(),
                outputIndex);
        if (bondedBefore != null && bondedBefore.getSpenderBlockHash() != null
                && !net.bigtai.core.Sha256Hash.ZERO_HASH.equals(bondedBefore.getSpenderBlockHash())) {
            return false;
        }
        boolean newBond = store.getStakeBondByOutput(block.getHash(), tx.getHash(), outputIndex) == null;
        long activationEpoch = activationEpochOverride >= 0 ? activationEpochOverride
                : depositActivationEpoch(block, store);
        // 2026-12-20 review item 6: if the confirmation already recorded the
        // chain activation, a later local apply (replay/sync) must use it, not
        // re-derive from the STAKE parent.
        long confirmedActivation = stakeActivationOf(block.getHash(), store);
        if (confirmedActivation >= 0) {
            activationEpoch = confirmedActivation;
        }
        store.saveStakeBond(new net.bigtai.core.StakeBond(block.getHash(), tx.getHash(), outputIndex,
                pubkey, amount.getValue(), activationEpoch));

        // Activation delay: the deposit only becomes active (selectable/weighted)
        // MAX_SEED_LOOKAHEAD + 1 epochs after it is registered, so a new deposit
        // is visible to every node before it can influence consensus. The epoch is
        // CHAIN-derived from the deposit block's own position (the parent beacon's
        // reward chainlength / SLOTS_PER_EPOCH), identical on every node — NOT the
        // wall-clock slot epoch of the block timestamp. Mixing the two domains was
        // the root of the original activation bug: a wall-clock epoch
        // (thousands) compared against a chain epoch (chainlength/32, small)
        // meant a fresh deposit was never active. A hard per-epoch activation
        // churn cap needs a chain-ordered activation queue (tracked as a
        // follow-up); the delay itself bounds the rate a new deposit can join.
        long activatedEpoch = activationEpoch;
        // The aggregate must be updated against the branch-derived generation,
        // not a stale node-local row left by a different confirmed branch.
        // A configured/seeded genesis identity has no STAKE generation yet and
        // remains the one local row that is a chain fixture, not mutable state.
        StakeRecord existing;
        if (existingForCreds != null) {
            existing = existingForCreds;
        } else if (isGenesisSeed(localExisting)) {
            existing = localExisting;
        } else {
            existing = null;
        }
        boolean changed = false;
        if (bondModel) {
            // C6: the aggregate is derived from the bond SET. A top-up adds a
            // row and recomputes the sum; it never rewrites the identity of the
            // original deposit, so the original output stays guarded. Re-applying
            // this block is a no-op because the bond row already exists.
            if (newBond) {
                // Finding 1: a seed that re-stakes in epoch >= 1 keeps the
                // bootstrap activation epoch 0. Using the STAKE block's own
                // (later) position would remove the validator for
                // MAX_SEED_LOOKAHEAD+1 epochs and, if every seed did it, leave
                // the chain with no proposer at all.
                long seedActivation = isGenesisSeed(existing) ? 0L : activatedEpoch;
                if (isGenesisSeed(existing)) {
                    recordSeedReplacement(block, pubkey, existing.getAmount(), store);
                }
                applyBondToAggregate(pubkey, creds, amount.getValue(), block, tx, seedActivation, existing,
                        stakeCommitment, store);
                changed = true;
            }
        } else if (existing != null && existing.getBlockHash() != null
                && existing.getBlockHash().equals(block.getHash())) {
            if (existing.getActivatedEpoch() >= 0) {
                return false; // this exact block already applied
            }
            // Re-apply after a reorg reverted this block: restore its amount.
            store.updateStakeDepositAmount(pubkey, amount.getValue().longValue(),
                    block.getHash(), tx.getHash(), activatedEpoch);
            if (stakeCommitment != null) {
                store.updateStakeDepositRandaoCommitment(pubkey, stakeCommitment);
            }
            changed = true;
            log.info("Re-applied stake deposit for pubkey={} amount={} block={}",
                    Utils.HEX.encode(pubkey), amount, block.getHashAsString());
        } else if (existing != null) {
            if (isGenesisSeed(existing)) {
                // The seed's amount is configuration, not bonded value. The
                // first real STAKE replaces it (see applyBondToAggregate) and
                // KEEPS activation 0 (finding 1): a seed re-staking after epoch
                // 0 must remain a proposer, otherwise a mesh whose only
                // bootstrap validator re-stakes has no election set at all.
                recordSeedReplacement(block, pubkey, existing.getAmount(), store);
                store.updateStakeDepositAmount(pubkey, amount.getValue().longValue(),
                        block.getHash(), tx.getHash(), 0L);
                // R-13: the seed's placeholder credentials must give way to the
                // key that actually bonded; otherwise refunds and leak mints pay
                // an address nobody can spend.
                store.updateStakeDepositCredentials(pubkey, creds);
                if (stakeCommitment != null) {
                    store.updateStakeDepositRandaoCommitment(pubkey, stakeCommitment);
                }
                log.info("Genesis validator seed replaced by its first STAKE block: pubkey={} amount={}",
                        Utils.HEX.encode(pubkey), amount);
                lockBondedOutput(block, tx, outputIndex, store);
                recordStakeActivation(block, pubkey, store);
                return true;
            }
            // Top-up: accumulate onto the existing deposit. The activation epoch
            // is fixed by the FIRST deposit (validator joins then); recomputing
            // it from the top-up block's own chain position would push it into
            // the FUTURE (a late top-up sits at a high chainlength) and
            // deactivate an already-active validator, stalling beacon
            // production. Keep the existing activation.
            long keepActivation = existing.getActivatedEpoch();
            store.updateStakeDepositAmount(pubkey, existing.getAmount().add(amount.getValue()).longValue(),
                    block.getHash(), tx.getHash(), keepActivation);
            if (stakeCommitment != null) {
                store.updateStakeDepositRandaoCommitment(pubkey, stakeCommitment);
            }
            changed = true;
            log.info("Stake top-up for pubkey={}: now {} (block {})",
                    Utils.HEX.encode(pubkey), existing.getAmount().add(amount.getValue()), block.getHashAsString());
        } else {
            StakeRecord stake = new StakeRecord(pubkey, amount.getValue(), creds);
            stake.setBlockHash(block.getHash());
            stake.setTxHash(tx.getHash());
            stake.setActivatedEpoch(activatedEpoch);
            stake.setRandaoCommitment(stakeCommitment);
            store.saveStakeDeposit(stake);
            changed = true;
            log.info("Applied chain-derived stake deposit for pubkey={} amount={} block={}",
                    Utils.HEX.encode(pubkey), amount, block.getHashAsString());
        }

        if (!changed) {
            return false; // duplicate/replay: no state changed
        }
        lockBondedOutput(block, tx, outputIndex, store);
        recordStakeActivation(block, pubkey, store);
        return true;
    }

    /**
     * C6: apply one newly-recorded bond to the validator's aggregate row.
     *
     * <p>
     * The aggregate ({@link StakeRecord}) is what selection, weights and rewards
     * read, so it must equal the sum of the bond set. A top-up therefore
     * recomputes the sum and keeps the identity of the EARLIEST bond; it never
     * adopts the top-up block's hash. Rows with no block hash are the
     * genesis/bootstrap deposits created off-chain: they have no output to
     * guard, so their amount is kept as a base and the top-up is added to it once
     * (guarded by {@code newBond}).
     */
    /** H6: byte equality that treats two absent credential sets as equal. */
    public static boolean sameCredentials(byte[] a, byte[] b) {
        if (a == null || b == null) {
            return a == b;
        }
        return Arrays.equals(a, b);
    }

    private static boolean isRetiredGeneration(StakeRecord existing, Sha256Hash candidateHash) {
        return existing != null && !isGenesisSeed(existing)
                && existing.getBlockHash() != null
                && !existing.getBlockHash().equals(candidateHash)
                && (existing.isSlashed() || existing.isExiting());
    }

    private void retireOldGeneration(byte[] pubkey, StakeRecord old, BlockStoreInterface store)
            throws Exception {
        long releaseAt = old.getWithdrawableEpoch() >= 0 && networkParameters != null
                ? old.getWithdrawableEpoch() * networkParameters.getSlotsPerEpoch()
                : -1L;
        List<net.bigtai.core.StakeBond> oldBonds = store.getStakeBonds(pubkey);
        if (oldBonds != null) {
            for (net.bigtai.core.StakeBond oldBond : oldBonds) {
                if (oldBond != null && oldBond.getBlockHash() != null && oldBond.getTxHash() != null) {
                    store.markStakeBondBurned(oldBond.getBlockHash(), oldBond.getTxHash(),
                            oldBond.getOutputIndex(), releaseAt, Sha256Hash.ZERO_HASH);
                }
            }
        }
        store.deleteStakeDeposit(pubkey);
    }

    private void applyBondToAggregate(byte[] pubkey, byte[] creds, BigInteger bondAmount, Block block,
            Transaction tx, long activatedEpoch, StakeRecord existing, byte[] randaoCommitment,
            BlockStoreInterface store) throws Exception {
        // INCREMENTAL, not sum(bonds): a pre-activation aggregate may carry value
        // no bond row describes (a genesis base whose identity a legacy top-up
        // already overwrote). Recomputing from the set would silently drop it.
        // Idempotency comes from the caller's newBond guard, not from the sum.
        if (existing == null) {
            StakeRecord stake = new StakeRecord(pubkey, bondAmount, creds);
            stake.setBlockHash(block.getHash());
            stake.setTxHash(tx.getHash());
            stake.setActivatedEpoch(activatedEpoch);
            stake.setRandaoCommitment(randaoCommitment);
            store.saveStakeDeposit(stake);
            log.info("Applied chain-derived stake deposit (bond set) for pubkey={} amount={} block={}",
                    Utils.HEX.encode(pubkey), bondAmount, block.getHashAsString());
            return;
        }
        if (isGenesisSeed(existing)) {
            // A configured genesis bootstrap identity carries no bonded output.
            // The first real STAKE for that key REPLACES it: the seed is an
            // authentication identity, not phantom voting weight, so its amount
            // must not be added to the real bond.
            store.updateStakeDepositAmount(pubkey, bondAmount.longValue(), block.getHash(), tx.getHash(),
                    activatedEpoch);
            // R-13: install the real withdrawal credentials with the first bond.
            store.updateStakeDepositCredentials(pubkey, creds);
            if (randaoCommitment != null) {
                store.updateStakeDepositRandaoCommitment(pubkey, randaoCommitment);
            }
            log.info("Genesis validator seed replaced by its first STAKE block: pubkey={} amount={}",
                    Utils.HEX.encode(pubkey), bondAmount);
            return;
        }
        BigInteger amount = existing.getAmount().add(bondAmount);
        // A released row (activated < 0: its last bond was reverted) re-activates
        // from THIS deposit's position; an active one keeps its activation.
        long activation = existing.getActivatedEpoch() >= 0 ? existing.getActivatedEpoch() : activatedEpoch;
        Sha256Hash identityBlock = existing.getBlockHash();
        Sha256Hash identityTx = existing.getTxHash();
        if (identityBlock != null) {
            // Identity = earliest CONFIRMED bond, never the top-up block.
            List<net.bigtai.core.StakeBond> bonds = store.getStakeBonds(pubkey);
            if (!bonds.isEmpty()) {
                identityBlock = bonds.get(0).getBlockHash();
                identityTx = bonds.get(0).getTxHash();
            }
        }
        store.updateStakeDepositAmount(pubkey, amount.longValue(), identityBlock, identityTx, activation);
        if (randaoCommitment != null) {
            store.updateStakeDepositRandaoCommitment(pubkey, randaoCommitment);
        }
        log.info("Stake top-up (bond set) for pubkey={}: now {} (block {})",
                Utils.HEX.encode(pubkey), amount, block.getHashAsString());
    }

    /**
     * pos_state service recording the REWARD CHAINLENGTH at which each STAKE
     * block was confirmed (the chainlength of the beacon whose {@code
     * RewardInfo.blocks} first referenced it).
     *
     * <p>
     * 2026-11-30 review finding 3: the bounded ancestry walk used to guess
     * "settled" from a DAG {@code getHeight()} comparison. That counted a STAKE
     * block that was never confirmed on this branch (an orphan or a rejected
     * sibling) as an active validator. This ledger is a positive chain fact:
     * the block was confirmed at a reward position, so the ancestry reader can
     * include it when its anchor is at or beyond that position without walking
     * every old beacon.
     */
    public static final String STAKE_CONFIRMATION_SERVICE = "stakeconf";

    /**
     * Phase 6b confirmation fact: the CHURN-ADJUSTED activation epoch of a STAKE
     * block, recorded when the block's transition is applied (including a
     * churn-deferred apply at a later epoch). A pruned node that confirmed the
     * branch keeps this fact even after the beacon bodies are blanked, so the
     * fold can use the same activation instead of the base delay.
     */
    public static final String STAKE_ACTIVATION_SERVICE = "stakeact";

    /** Records the applied activation of {@code stakeBlock}; best-effort identity is the row. */
    private static void recordStakeActivation(Block stakeBlock, byte[] pubkey, BlockStoreInterface store) {
        if (stakeBlock == null || pubkey == null || store == null) {
            return;
        }
        try {
            // 2026-12-20 review item 6: a confirmation-derived fact (anchored at
            // the confirming beacon) must not be overwritten by a later local
            // apply of the base activation.
            if (store.getPosState(STAKE_ACTIVATION_SERVICE, stakeBlock.getHash().toString()) != null) {
                return;
            }
            StakeRecord row = store.getStakeDeposit(pubkey);
            if (row == null || row.getActivatedEpoch() < 0) {
                return;
            }
            store.savePosState(STAKE_ACTIVATION_SERVICE, stakeBlock.getHash().toString(),
                    Long.toString(row.getActivatedEpoch())
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake activation fact could not be recorded for " + stakeBlock.getHashAsString(), e);
        }
    }

    /** A nonce is only usable when the payload carries a number; legacy/fixture payloads may not. */
    private static Long parseExitNonce(Map<String, Object> data) {
        if (data == null || data.get("nonce") == null) {
            return null;
        }
        try {
            return Long.parseLong(data.get("nonce").toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 2026-12-21 item 33: this signed exit nonce is already applied by another block. */
    public static boolean exitNonceAlreadyUsed(BlockStoreInterface store, String pubkeyHex, long nonce,
            Sha256Hash candidateBlock) {
        if (store == null || pubkeyHex == null || candidateBlock == null) {
            return false;
        }
        try {
            byte[] row = store.getPosState(EXIT_NONCE_SERVICE, pubkeyHex + ":" + nonce);
            return row != null && !candidateBlock.equals(Sha256Hash.wrap(row));
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "exit nonce ledger is not readable for " + pubkeyHex, e);
        }
    }

    /**
     * Branch-derived EXIT nonce uniqueness. The used nonce is a property of
     * the confirming branch ancestry, never this node's global ledger: a node
     * that applied a sibling branch's exit must still accept the exit its own
     * branch confirmed, and vice versa. Standalone validation has no confirming
     * beacon and falls back to the candidate's own parent.
     */
    public static boolean exitNonceUsedOnBranch(Block candidate, String pubkeyHex, long nonce,
            BlockStoreInterface store) {
        return exitNonceUsedOnBranch(candidate, null, pubkeyHex, nonce, store);
    }

    /**
     * Branch-anchored variant. {@code branchAnchor} is the confirming beacon's
     * reward parent (the state the beacon settles against). Using the
     * candidate's own DAG parent let a replay pick an older parent that predates
     * the first confirmation and pass the nonce-uniqueness check.
     */
    public static boolean exitNonceUsedOnBranch(Block candidate, Sha256Hash branchAnchor,
            String pubkeyHex, long nonce, BlockStoreInterface store) {
        if (candidate == null || candidate.getHash() == null || pubkeyHex == null || store == null) {
            return false;
        }
        Sha256Hash candidateHash = candidate.getHash();
        Sha256Hash anchor = branchAnchor != null ? branchAnchor : candidate.getPrevBlockHash();
        if (anchor == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "EXIT nonce ancestry is unavailable for " + candidateHash);
        }
        AncestryFold fold;
        try {
            fold = branchFoldFor(anchor, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "EXIT nonce ancestry is not readable for " + candidateHash, e);
        }
        Map<Sha256Hash, Long> confirmed = fold.confirmedBlocks();
        java.util.List<Sha256Hash> indexed = BranchFacts.exitNonceCandidates(pubkeyHex, nonce, store);
        if (indexed != null) {
            for (Sha256Hash usedBy : indexed) {
                if (usedBy == null || usedBy.equals(candidateHash)) {
                    continue;
                }
                if (confirmed.containsKey(usedBy)) {
                    return true;
                }
            }
        }
        // The node-local ledger is only a CACHE HINT: a row can confirm a
        // conflict only when its block is actually confirmed on this ancestry.
        // A sibling branch's row never vetoes this branch, and the cache miss
        // path still relies on the branch fact index above.
        try {
            byte[] row = store.getPosState(EXIT_NONCE_SERVICE, pubkeyHex + ":" + nonce);
            if (row != null) {
                Sha256Hash usedBy = Sha256Hash.wrap(row);
                if (usedBy.equals(candidateHash)) {
                    return false;
                }
                return confirmed.containsKey(usedBy);
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "exit nonce ledger is not readable for " + pubkeyHex, e);
        }
        return false;
    }

    /**
     * True when the folded ancestry at {@code anchor} carries any lifecycle
     * evidence (a generation or a lifecycle event). Used only by the legacy
     * direct-apply path to decide whether a local stake row is a fixture row.
     */
    private static boolean stakeBranchHasLifecycleEvidence(Sha256Hash anchor, BlockStoreInterface store) {
        if (anchor == null || store == null) {
            return false;
        }
        try {
            AncestryFold fold = branchFoldFor(anchor, store);
            AncestryFold.Derived derived = fold.derive(store);
            return (derived.generations() != null && !derived.generations().isEmpty())
                    || (derived.lifecycleEvents() != null && !derived.lifecycleEvents().isEmpty());
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake branch lifecycle evidence is not readable at " + anchor, e);
        } catch (RuntimeException e) {
            throw e;
        }
    }

    /**
     * True only for the synthetic no-parent legacy fixture shape (a zero
     * anchor). A real {@code BLOCKTYPE_INITIAL} genesis is a chain block whose
     * ancestry has no lifecycle evidence yet, not a licence to read the node's
     * local stake table: a sibling genesis child's row is branch-local state.
     */
    static boolean isLegacyAncestryAnchor(Sha256Hash anchor, BlockStoreInterface store) {
        return anchor == null || Sha256Hash.ZERO_HASH.equals(anchor);
    }

    /** The recorded activation of a STAKE block, or {@code -1} when this node never applied it. */
    public static long stakeActivationOf(Sha256Hash stakeBlockHash, BlockStoreInterface store) {
        if (stakeBlockHash == null || store == null) {
            return -1L;
        }
        try {
            return parsePosition(store.getPosState(STAKE_ACTIVATION_SERVICE, stakeBlockHash.toString()));
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake activation fact is not readable for " + stakeBlockHash, e);
        }
    }

    /** Branch-indexed activation effect; falls back to the legacy row only when no branch facts exist. */
    public static long stakeActivationOf(Sha256Hash stakeBlockHash, Sha256Hash confirmingBeacon,
            BlockStoreInterface store) {
        if (stakeBlockHash == null || store == null) {
            return -1L;
        }
        try {
            if (confirmingBeacon != null) {
                byte[] branch = store.getPosState(STAKE_ACTIVATION_SERVICE,
                        stakeBlockHash + ":" + confirmingBeacon);
                if (branch != null) {
                    return parsePosition(branch);
                }
                // Branch-keyed facts exist for another confirming beacon: this
                // branch must not fall back to the sibling's legacy value.
                try {
                    java.util.Set<String> branchKeys = store.getPosStateKeysByServicePrefix(
                            STAKE_ACTIVATION_SERVICE, stakeBlockHash + ":");
                    if (branchKeys != null && !branchKeys.isEmpty()) {
                        return -1L;
                    }
                } catch (UnsupportedOperationException ignore) {
                    // fixture store: fall through to legacy
                }
            }
            return stakeActivationOf(stakeBlockHash, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake activation fact is not readable for " + stakeBlockHash, e);
        }
    }

    /**
     * Record the confirming reward chainlength of {@code stakeBlock} (earliest
     * wins) together with the beacon that confirmed it.
     *
     * <p>Finding 3 (2026-11-30 review): a single position per STAKE block is not
     * enough. The same block can be confirmed on one branch and not another, so
     * a reader judging a beacon on a competing fork must not count a
     * confirmation whose beacon is not an ancestor of that beacon. The key is
     * therefore {@code <stakeBlockHash>:<confirmingBeaconHash>}; a null
     * confirming beacon writes the legacy key for old callers.
     */
    public static void recordStakeConfirmation(Block stakeBlock, Block confirmingBeacon,
            long confirmingChainlength, BlockStoreInterface store) {
        if (stakeBlock == null || confirmingChainlength < 0 || store == null) {
            return;
        }
        try {
            String stakeHash = stakeBlock.getHash().toString();
            String key = confirmingBeacon == null
                    ? stakeHash
                    : stakeHash + ":" + confirmingBeacon.getHash().toString();
            String branchActivationKey = confirmingBeacon == null
                    ? null : stakeHash + ":" + confirmingBeacon.getHash().toString();
            byte[] existing = store.getPosState(STAKE_CONFIRMATION_SERVICE, key);
            Long existingPosition = null;
            if (existing != null) {
                existingPosition = Long.parseLong(
                        new String(existing, java.nio.charset.StandardCharsets.UTF_8).trim());
            }
            boolean existingCovers = existingPosition != null && existingPosition <= confirmingChainlength;
            boolean activationFactPresent = branchActivationKey != null
                    && store.getPosState(STAKE_ACTIVATION_SERVICE, branchActivationKey) != null;
            if (existingCovers && (branchActivationKey == null || activationFactPresent)) {
                return;
            }
            // Derive the activation BEFORE writing either consensus-visible
            // row. Missing/corrupt ancestry side state defers here, and no
            // partial confirmation/activation fact may survive the deferral.
            Long activation = null;
            if (confirmingBeacon != null) {
                try {
                    // Item 8 (2026-12-19 review): do NOT require a walk to
                    // genesis. Only transitions in this deposit's apply epoch
                    // consume its churn slot, and those are within a couple of
                    // epochs of the confirming beacon, so a bounded window
                    // reproduces apply on a chain of any age.
                    // 2026-12-20 review item 6: the window replay already
                    // applies the churn queue and is anchored at the CONFIRMING
                    // beacon, so its activation is the chain fact. Comparing it
                    // with the parent-derived base activation let a genesis
                    // parent win, exposing the stake for earlier epochs. Record
                    // the confirmation-derived value unconditionally.
                    long derived = AncestryFold.activationFromWindow(stakeBlock.getHash(),
                            confirmingBeacon, store, store.getParams());
                    if (derived >= 0) {
                        activation = isGenesisSeedStake(stakeBlock, store) ? 0L : derived;
                    }
                } catch (net.bigtai.server.data.TransientCheckException e) {
                    throw e;
                } catch (UnsupportedOperationException e) {
                    // A deliberately partial test/proxy store: no chain view, so
                    // there is nothing to derive. Production stores never throw
                    // this.
                    log.debug("stake activation window unsupported for {}: {}",
                            stakeBlock.getHashAsString(), e.getMessage());
                } catch (net.bigtai.exception.VerificationException e) {
                    throw e;
                } catch (Exception e) {
                    // 2026-12-21 review item 19: a failed chain read is missing
                    // state, not "no fact". A silent fallback made this node use
                    // apply's activation while peers used the confirmation fact.
                    throw new net.bigtai.server.data.TransientCheckException(
                            "stake activation window failed for " + stakeBlock.getHashAsString(), e);
                }
            }
            // Write activation facts BEFORE the confirmation row: a crash after
            // the confirmation row would otherwise leave a confirmed stake with
            // no activation fact, and a retry used to return early and keep the
            // partial state forever. A crash between these writes leaves only an
            // unreferenced activation fact that the retry rewrites identically.
            if (activation != null) {
                byte[] encoded = Long.toString(activation)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                store.savePosState(STAKE_ACTIVATION_SERVICE, stakeHash, encoded);
                if (branchActivationKey != null) {
                    store.savePosState(STAKE_ACTIVATION_SERVICE, branchActivationKey, encoded);
                }
            }
            if (!existingCovers) {
                store.savePosState(STAKE_CONFIRMATION_SERVICE, key,
                        Long.toString(confirmingChainlength).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // 2026-12-21 review item 19: the confirmation ledger/fact is
            // consensus state. A swallowed write failure made this node fall
            // back to a different activation than its peers.
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake confirmation ledger write failed for " + stakeBlock.getHashAsString(), e);
        }
    }

    /** Legacy single-key variant (used by tests and pre-branch callers). */
    public static void recordStakeConfirmation(Block stakeBlock, long confirmingChainlength,
            BlockStoreInterface store) {
        recordStakeConfirmation(stakeBlock, null, confirmingChainlength, store);
    }

    /**
     * Remove a confirmation position. A null beacon removes only the legacy
     * key; {@link #clearStakeConfirmationsForBeacon} removes the branch keys of
     * one unconfirmed beacon without touching another branch's confirmation.
     */
    public static void clearStakeConfirmation(Sha256Hash stakeBlockHash, BlockStoreInterface store) {
        if (stakeBlockHash == null || store == null) {
            return;
        }
        try {
            store.deletePosState(STAKE_CONFIRMATION_SERVICE, stakeBlockHash.toString());
        } catch (Exception e) {
            log.debug("stake confirmation ledger delete failed for {}: {}",
                    stakeBlockHash, e.getMessage());
        }
    }

    /**
     * B10/R7: the branch-rollback unwind deletes are the only non-time-based
     * exception on full-state Include rows and must refuse to unwind a beacon
     * at or below the finalized checkpoint C. The comparison uses the beacon's
     * reward-chain position against the canonical finalized checkpoint's
     * position; a missing/unreadable position is a defer (throw), never a
     * guessed unwind.
     */
    private static void refuseUnwindAtOrBelowFinalized(Sha256Hash beaconHash, BlockStoreInterface store) {
        if (beaconHash == null || store == null) {
            return;
        }
        long beaconChainlength;
        try {
            beaconChainlength = store.getRewardChainLength(beaconHash);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch beacon chainlength is unreadable for unwound beacon " + beaconHash, e);
        }
        if (beaconChainlength < 0) {
            // No reward-chain row: the beacon is not a canonical reward block
            // (or its row is already gone), so it cannot be the finalized anchor.
            return;
        }
        CasperService.Checkpoint finalized;
        try {
            finalized = new CasperService().getLastFinalizedCheckpoint(store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "finalized checkpoint is unreadable while unwinding beacon " + beaconHash, e);
        }
        if (finalized == null || finalized.getBlockHash() == null) {
            // No confirmed reward / finalized checkpoint exists yet: nothing is final.
            return;
        }
        long finalizedChainlength;
        try {
            finalizedChainlength = store.getRewardChainLength(finalized.getBlockHash());
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "finalized checkpoint chainlength is unreadable for unwound beacon "
                            + beaconHash, e);
        }
        if (finalizedChainlength < 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "finalized checkpoint chainlength is unavailable for unwound beacon "
                            + beaconHash);
        }
        if (beaconChainlength <= finalizedChainlength) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "refusing to unwind branch beacon " + beaconHash + " at chainlength "
                            + beaconChainlength + " at or below finalized checkpoint "
                            + finalized.getBlockHash() + " chainlength " + finalizedChainlength);
        }
    }

    /** Drop every STAKE-confirmation branch record written by {@code beaconHash}. */
    public static void clearStakeConfirmationsForBeacon(Sha256Hash beaconHash, BlockStoreInterface store) {
        if (beaconHash == null || store == null) {
            return;
        }
        refuseUnwindAtOrBelowFinalized(beaconHash, store);
        try {
            String suffix = ":" + beaconHash.toString();
            for (String key : store.getPosStateKeysByServicePrefix(STAKE_CONFIRMATION_SERVICE, "")) {
                if (key.endsWith(suffix)) {
                    int sep = key.indexOf(':');
                    String stakeHash = sep > 0 ? key.substring(0, sep) : null;
                    store.deletePosState(STAKE_CONFIRMATION_SERVICE, key);
                    // C6 (2026-12-15 review): the activation fact is shared by
                    // every confirming beacon of the same STAKE block. Drop it
                    // only when no other branch confirmation still applies it.
                    if (stakeHash != null && !stakeBlockStillConfirmed(stakeHash, store)) {
                        store.deletePosState(STAKE_ACTIVATION_SERVICE, stakeHash + ":" + beaconHash);
                        store.deletePosState(STAKE_ACTIVATION_SERVICE, stakeHash);
                    }
                }
            }
        } catch (UnsupportedOperationException notSupported) {
            log.debug("stake confirmation ledger enumeration unsupported for beacon {}", beaconHash);
        } catch (Exception e) {
            // N24: a half-deleted ledger leaves a stale branch fact. Defer.
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake confirmation ledger delete failed for beacon " + beaconHash, e);
        }
    }

    /** True when any confirmation row (branch or legacy) still names this STAKE block. */
    private static boolean stakeBlockStillConfirmed(String stakeHash, BlockStoreInterface store)
            throws Exception {
        if (store.getPosState(STAKE_CONFIRMATION_SERVICE, stakeHash) != null) {
            return true;
        }
        Map<String, byte[]> rows = store.getPosStateByServicePrefix(STAKE_CONFIRMATION_SERVICE,
                stakeHash + ":");
        return rows != null && !rows.isEmpty();
    }

    /**
     * True when the STAKE block was confirmed on the branch rooted at
     * {@code anchorHash}. A branch record is accepted only when its confirming
     * beacon is an ancestor of the anchor; the legacy single-key row is used
     * only when no branch record exists at all (an upgraded store).
     */
    public static boolean stakeConfirmedOnAncestry(Sha256Hash stakeBlockHash, Sha256Hash anchorHash,
            long anchorChainlength, BlockStoreInterface store) {
        if (stakeBlockHash == null || anchorHash == null || store == null) {
            return false;
        }
        try {
            String prefix = stakeBlockHash.toString() + ":";
            boolean sawBranchRecord = false;
            for (Map.Entry<String, byte[]> e : store
                    .getPosStateByServicePrefix(STAKE_CONFIRMATION_SERVICE, prefix).entrySet()) {
                sawBranchRecord = true;
                String beaconHex = e.getKey().substring(prefix.length());
                if (beaconHex.isEmpty()) {
                    continue;
                }
                long position = parsePosition(e.getValue());
                if (position < 0 || (anchorChainlength >= 0 && position > anchorChainlength)) {
                    continue;
                }
                Sha256Hash confirmingBeacon;
                try {
                    confirmingBeacon = Sha256Hash.wrap(beaconHex);
                } catch (Exception ignore) {
                    continue;
                }
                if (blockOnAncestry(confirmingBeacon, anchorHash, store)) {
                    return true;
                }
            }
            if (sawBranchRecord) {
                return false;
            }
            long legacy = stakeConfirmingChainlength(stakeBlockHash, store);
            return legacy >= 0 && (anchorChainlength < 0 || legacy <= anchorChainlength);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // H-c: an unreadable confirmation ledger is missing chain state, not
            // proof that the STAKE block was unconfirmed on this branch.
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake confirmation ancestry is not derivable", e);
        }
    }

    /** The earliest confirming reward chainlength of a STAKE block, or {@code -1}. */
    public static long stakeConfirmingChainlength(Sha256Hash stakeBlockHash, BlockStoreInterface store) {
        if (stakeBlockHash == null || store == null) {
            return -1L;
        }
        try {
            byte[] v = store.getPosState(STAKE_CONFIRMATION_SERVICE, stakeBlockHash.toString());
            if (v == null) {
                return -1L;
            }
            return parsePosition(v);
        } catch (Exception e) {
            return -1L;
        }
    }

    /**
     * True when the confirmation ledger has any row (legacy or branch-keyed)
     * for {@code stakeBlockHash}, including the self-confirmation row written
     * for a leak replacement bond minted by a beacon.
     */
    public static boolean hasStakeConfirmationRecord(Sha256Hash stakeBlockHash,
            BlockStoreInterface store) {
        if (stakeBlockHash == null || store == null) {
            return false;
        }
        try {
            if (store.getPosState(STAKE_CONFIRMATION_SERVICE, stakeBlockHash.toString()) != null) {
                return true;
            }
            Map<String, byte[]> rows = store.getPosStateByServicePrefix(
                    STAKE_CONFIRMATION_SERVICE, stakeBlockHash.toString() + ":");
            return rows != null && !rows.isEmpty();
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake confirmation ledger is not readable for " + stakeBlockHash, e);
        }
    }

    /**
     * The chainlength on the self-confirmation row {@code <hash>:<hash>} that
     * {@code applyLeakBondSwap} writes when a replacement bond is minted by a
     * beacon, or {@code -1} when absent. A STAKE block is never confirmed by
     * itself, so this row identifies a pruned replacement beacon.
     */
    public static long selfStakeConfirmationPosition(Sha256Hash beaconHash,
            BlockStoreInterface store) {
        if (beaconHash == null || store == null) {
            return -1L;
        }
        try {
            byte[] raw = store.getPosState(STAKE_CONFIRMATION_SERVICE,
                    beaconHash + ":" + beaconHash);
            return parsePosition(raw);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            return -1L;
        }
    }

    /**
     * B0/C-9 (2026-12-04 review): the EARLIEST chainlength at which a STAKE
     * block was confirmed on any branch, reading the branch-keyed ledger too.
     * {@link #stakeConfirmingChainlength} only sees the legacy single-key row,
     * which normal confirmation no longer writes.
     */
    public static long earliestStakeConfirmationPosition(Sha256Hash stakeBlockHash, BlockStoreInterface store) {
        if (stakeBlockHash == null || store == null) {
            return -1L;
        }
        long best = -1L;
        try {
            String prefix = stakeBlockHash.toString() + ":";
            for (Map.Entry<String, byte[]> e : store
                    .getPosStateByServicePrefix(STAKE_CONFIRMATION_SERVICE, prefix).entrySet()) {
                long position = parsePosition(e.getValue());
                if (position >= 0 && (best < 0 || position < best)) {
                    best = position;
                }
            }
            if (best < 0) {
                best = stakeConfirmingChainlength(stakeBlockHash, store);
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake confirmation position is not derivable", e);
        }
        return best;
    }

    /**
     * B0/C-9: weight of {@code pubkey}'s bonds as they stood at
     * {@code anchorChainlength}. Counts a live bond only once its STAKE block
     * was confirmed at/before the anchor, and adds back bonds an inactivity
     * leak burned AFTER the anchor (their rows are gone, the burn ledger is a
     * chain fact). Capped at {@link #MAX_EFFECTIVE_BALANCE}.
     */
    public static BigInteger historicalBondWeight(byte[] pubkey, long anchorChainlength,
            BlockStoreInterface store) {
        return historicalBondWeight(pubkey, null, anchorChainlength, store);
    }

    /**
     * C2 (2026-12-06 review): branch-aware historical weight. With an anchor
     * hash, a bond counts only when its STAKE block was confirmed on that
     * anchor's ancestry, and a burn counts only when its burning block is on
     * that ancestry. A burn on a competing branch must not remove weight here.
     */
    public static BigInteger historicalBondWeight(byte[] pubkey, Sha256Hash anchorHash, long anchorChainlength,
            BlockStoreInterface store) {
        if (pubkey == null || store == null) {
            return BigInteger.ZERO;
        }
        BigInteger sum = BigInteger.ZERO;
        try {
            List<net.bigtai.core.StakeBond> bonds = store.getStakeBondsIncludingBurned(pubkey);
            if (bonds != null) {
                for (net.bigtai.core.StakeBond bond : bonds) {
                    if (bond == null || bond.getBlockHash() == null) {
                        continue;
                    }
                    boolean confirmed = anchorHash != null
                            ? stakeConfirmedOnAncestry(bond.getBlockHash(), anchorHash, anchorChainlength, store)
                            : earliestStakeConfirmationPosition(bond.getBlockHash(), store) >= 0
                                    && (anchorChainlength < 0 || earliestStakeConfirmationPosition(
                                            bond.getBlockHash(), store) <= anchorChainlength);
                    if (!confirmed) {
                        continue;
                    }
                    if (burnVisibleOnAncestry(bond, anchorHash, anchorChainlength, store)) {
                        continue;
                    }
                    sum = sum.add(bond.getAmount() == null ? BigInteger.ZERO : bond.getAmount());
                }
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // H6 (2026-12-05 review): a penalty derived from an unreadable bond
            // set would differ from a peer's. Surface a retry instead of
            // silently returning zero.
            throw new net.bigtai.server.data.TransientCheckException(
                    "historical bond weight is not derivable", e);
        }
        return sum.min(MAX_EFFECTIVE_BALANCE);
    }

    /**
     * C2: a burn applies to an anchor only when the burning block is on that
     * anchor's ancestry. A null {@code burnedBy} (withdrawal / legacy row) uses
     * the chainlength fallback.
     */
    public static boolean burnVisibleOnAncestry(net.bigtai.core.StakeBond bond, Sha256Hash anchorHash,
            long anchorChainlength, BlockStoreInterface store) throws net.bigtai.exception.BlockStoreException {
        if (bond == null) {
            return false;
        }
        if (Sha256Hash.ZERO_HASH.equals(bond.getBurnedBy())) {
            // STK-N30: a withdrawal is a final, global burn. It is visible at or
            // after its release position on every branch; a slash never owns it.
            // H-8 (2026-12-17 review): an unknown position is missing chain
            // state, not "not burned". Treating it as invisible kept the
            // withdrawn bond's weight alive on this node only.
            if (bond.getBurnedAt() < 0) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "withdrawal burn position is not recorded for bond "
                                + bond.getBlockHash() + ":" + bond.getOutputIndex());
            }
            return anchorChainlength < 0 || bond.getBurnedAt() <= anchorChainlength;
        }
        if (anchorHash == null) {
            return bond.getBurnedAt() >= 0 && anchorChainlength >= 0
                    && bond.getBurnedAt() <= anchorChainlength;
        }
        // P2 (2026-12-08 review): do NOT trust the stored burn position. It is
        // written by whichever confirmation this node saw first, so two nodes
        // with the same branch could disagree after a re-reference or a second
        // confirmation. The position bound is a chain fact: take the beacon at
        // the requested position on THIS anchor's ancestry, then ask whether
        // the burning block is confirmed on that beacon's ancestry.
        Sha256Hash visibilityAnchor = anchorChainlength >= 0
                ? blockAtChainlengthOnAncestry(anchorHash, anchorChainlength, store)
                : anchorHash;
        if (visibilityAnchor == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "burn visibility anchor is not derivable at " + anchorChainlength);
        }
        for (Sha256Hash burnedBy : burnAncestry(bond, store)) {
            if (burnedBy == null) {
                continue;
            }
            // H4 (2026-12-09 review): bound the walk at the burning block's own
            // chain position. A lower beacon cannot confirm it, so the verdict is
            // identical and the per-bond walk no longer reaches genesis.
            long burnChainlength = chainlengthOfBlock(burnedBy, store);
            if (burnedBy.equals(visibilityAnchor)
                    || net.bigtai.server.service.base.SettlementReferences.confirmedOnAncestry(burnedBy,
                            visibilityAnchor, burnChainlength, store)) {
                return true;
            }
        }
        // A legacy/withdrawal burn has no beacon identity. Its position is the
        // only chain fact available, so keep the old fallback for that row only.
        return bond.getBurnedBy() == null && bond.getBurnedAt() >= 0
                && anchorChainlength >= 0 && bond.getBurnedAt() <= anchorChainlength;
    }

    /**
     * R5-REG (2026-12-16 review): true only when the bond's output was spent by
     * a REAL spender on {@code anchorHash}'s ancestry. A spend on a sibling
     * branch (or this node's local spent flag alone) must not remove weight
     * here.
     */
    public static boolean bondSpentOnAncestry(net.bigtai.core.StakeBond bond, Sha256Hash anchorHash,
            long anchorChainlength, BlockStoreInterface store) throws net.bigtai.exception.BlockStoreException {
        if (bond == null) {
            return false;
        }
        return bondSpentOnAncestry(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex(), anchorHash,
                anchorChainlength, store);
    }

    /**
     * H-3 (2026-12-17 review): a bond is spent at an epoch only when the
     * branch-scoped spend index names a spender confirmed ON this anchor's
     * ancestry at or below {@code anchorChainlength}. The node-local
     * {@code outputs.spent} flag and its single spender column are never
     * consulted, so two nodes with different local histories return the same
     * weight.
     */
    public static boolean bondSpentOnAncestry(Sha256Hash blockHash, Sha256Hash txHash, long index,
            Sha256Hash anchorHash, long anchorChainlength, BlockStoreInterface store)
            throws net.bigtai.exception.BlockStoreException {
        if (blockHash == null || txHash == null || anchorHash == null || store == null) {
            return false;
        }
        List<BlockStoreInterface.SpendIndexEntry> rows = store.getSpendIndexes(blockHash, txHash, index);
        if (rows == null || rows.isEmpty()) {
            // No confirmed spend of this outpoint on any branch => still bonded.
            return false;
        }
        for (BlockStoreInterface.SpendIndexEntry row : rows) {
            if (row == null || row.confirmingBeaconHash() == null) {
                continue;
            }
            long confirmedAt = row.confirmedChainlength();
            if (anchorChainlength >= 0 && confirmedAt >= 0 && confirmedAt > anchorChainlength) {
                continue; // the spend is later than the epoch being weighed
            }
            if (net.bigtai.server.service.base.SettlementReferences.confirmedOnAncestry(
                    row.confirmingBeaconHash(), anchorHash, store)) {
                return true;
            }
        }
        return false;
    }

    /** H4: the confirmed reward chainlength of a block, or -1 when unavailable. */
    private static long chainlengthOfBlock(Sha256Hash hash, BlockStoreInterface store) {
        if (hash == null || store == null) {
            return -1L;
        }
        try {
            net.bigtai.core.BlockEvaluation eval = store.getBlockEvaluationsByhashs(hash);
            return eval == null ? -1L : eval.getChainlength();
        } catch (Exception e) {
            return -1L;
        }
    }

    /**
     * The first reward-chain block at or below {@code chainlength} on
     * {@code anchorHash}'s ancestry. This is the chain position a historical
     * weight read is evaluated against; every node walking the same branch
     * derives the same block.
     */
    private static Sha256Hash blockAtChainlengthOnAncestry(Sha256Hash anchorHash, long chainlength,
            BlockStoreInterface store) throws net.bigtai.exception.BlockStoreException {
        if (anchorHash == null || store == null || chainlength < 0) {
            return anchorHash;
        }
        Sha256Hash cursor = anchorHash;
        java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
        while (cursor != null) {
            if (!visited.add(cursor)) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "burn visibility ancestry cycle at " + cursor);
            }
            Block block = store.get(cursor);
            if (block == null) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "burn visibility ancestry is missing " + cursor);
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return cursor;
            }
            net.bigtai.core.RewardInfo ri;
            try {
                ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(block.getTransactions().get(0).getData());
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "burn visibility reward header is unreadable at " + cursor, e);
            }
            if (ri == null) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "burn visibility reward header is missing at " + cursor);
            }
            if (ri.getChainlength() <= chainlength) {
                return cursor;
            }
            cursor = ri.getPrevRewardHash();
        }
        return null;
    }

    /**
     * C2 (latest review): every burning block recorded for this bond. A bond can
     * be burned on more than one branch; the newest {@code burned_by} column is
     * not the whole set.
     */
    public static List<Sha256Hash> burnAncestry(net.bigtai.core.StakeBond bond, BlockStoreInterface store)
            throws net.bigtai.exception.BlockStoreException {
        List<Sha256Hash> out = new ArrayList<>();
        if (bond == null) {
            return out;
        }
        if (bond.getBurnedBy() != null) {
            out.add(bond.getBurnedBy());
        }
        if (store != null) {
            List<Sha256Hash> recorded = store.getStakeBondBurns(bond.getBlockHash(), bond.getTxHash(),
                    bond.getOutputIndex());
            if (recorded != null) {
                for (Sha256Hash h : recorded) {
                    if (h != null && !out.contains(h)) {
                        out.add(h);
                    }
                }
            }
        }
        return out;
    }

    /**
     * P2 (2026-12-08 review): does {@code container} own this bond's burn? The
     * branch-keyed rows are authoritative. Only a bond with no row at all (a
     * legacy row written before the burn table existed) falls back to the
     * single {@code burned_by} column.
     */
    static boolean burnOwnedByContainer(net.bigtai.core.StakeBond bond, Sha256Hash container,
            BlockStoreInterface store) throws net.bigtai.exception.BlockStoreException {
        if (bond == null || container == null) {
            return false;
        }
        List<Sha256Hash> rows = store == null ? null
                : store.getStakeBondBurns(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex());
        if (rows != null && !rows.isEmpty()) {
            return rows.contains(container);
        }
        // STK-N30 (2026-12-16 review): a bond with NO recorded burner is never
        // owned by a slash. Withdrawals record ZERO_HASH as a global final burn;
        // a legacy null burner cannot be attributed to any container.
        return bond.getBurnedBy() != null && container.equals(bond.getBurnedBy());
    }

    /**
     * True when {@code candidate} is an ancestor of {@code anchor} on the
     * reward chain. A branch ledger entry is only a chain fact for the anchor
     * if the confirming beacon really is on that anchor's ancestry.
     */
    static boolean blockOnAncestry(Sha256Hash candidate, Sha256Hash anchor, BlockStoreInterface store)
            throws net.bigtai.exception.BlockStoreException {
        if (candidate == null || anchor == null || store == null) {
            return false;
        }
        // C2 (latest review): pure `RewardInfo` walk. The old `getRewardConfirmed`
        // + chainlength fast path read this node's own branch view, so a burn or
        // a stake confirmation could be visible on one node and not another.
        return net.bigtai.server.service.base.SettlementReferences.confirmedOnAncestry(candidate, anchor, store);
    }

    private static long parsePosition(byte[] value) {
        if (value == null || value.length == 0) {
            return -1L;
        }
        try {
            String text = new String(value, java.nio.charset.StandardCharsets.UTF_8).trim();
            // STK-N16: slash/exit ledger values are `position:generation`; the
            // STAKE confirmation ledger is still a bare position.
            int sep = text.indexOf(':');
            if (sep >= 0) {
                text = text.substring(0, sep);
            }
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /** pos_state marker: the bond set has been seeded for this activation epoch. */
    private static final String BOND_SET_SERVICE = "stake_bonds";
    private static final String BOND_SET_SEEDED_KEY = "seeded_at_epoch";
    private static final java.util.concurrent.atomic.AtomicBoolean BOND_SET_SEED_ATTEMPTED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * C6 seeding: a node that did not replay history has an empty bond set for
     * every deposit already in the table.
     *
     * <p>
     * The aggregate must equal {@code sum(bonds)}, so the history is re-derived
     * from the STAKE blocks themselves — not from {@code stake_deposits}, whose
     * identity a top-up may already have overwritten. Inserts are idempotent, so
     * a restart mid-scan simply redoes the page; the marker is written only
     * after a complete pass.
     */
    public void ensureBondSetSeeded(BlockStoreInterface store) throws Exception {
        byte[] done = store.getPosState(BOND_SET_SERVICE, BOND_SET_SEEDED_KEY);
        if (done != null) {
            return;
        }
        // A mutex, NOT a once-only latch: the marker above is the authority, and
        // it lives in the same transaction as the confirmation that triggered
        // the scan. If that batch rolls back the marker disappears with it, so
        // the flag is released in `finally` and the next confirm re-derives it
        // (the inserts are idempotent).
        if (!BOND_SET_SEED_ATTEMPTED.compareAndSet(false, true)) {
            return;
        }
        try {
            long afterHeight = -1L;
            long seeded = 0;
            int page = 500;
            while (true) {
                List<Block> blocks = store.getStakeBlocksAbove(afterHeight, page);
                if (blocks.isEmpty()) {
                    break;
                }
                for (Block block : blocks) {
                    seedStakeBondsFromBlock(block, store);
                    afterHeight = Math.max(afterHeight, block.getHeight());
                    seeded++;
                }
                if (blocks.size() < page) {
                    break;
                }
            }
            store.savePosState(BOND_SET_SERVICE, BOND_SET_SEEDED_KEY,
                    "1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            log.info("C6: seeded the bond set from {} STAKE block(s)", seeded);
        } finally {
            BOND_SET_SEED_ATTEMPTED.set(false);
        }
    }

    /**
     * Inserts the bond row of one historical STAKE block WITHOUT touching the
     * aggregate. A block confirmed by the live path already has its bond written
     * by its own apply, and pre-inserting it here would make that apply see
     * {@code newBond == false} and never add its amount.
     */
    private void seedStakeBondsFromBlock(Block block, BlockStoreInterface store) throws Exception {
        if (block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return;
        }
        if (stateTransitionActive(block, store)) {
            return;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!STAKE_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        byte[][] parts;
        try {
            parts = parseStakeDepositData(tx.getData());
        } catch (IOException e) {
            return;
        }
        Coin amount = null;
        long outputIndex = -1;
        for (int i = 0; i < tx.getOutputs().size(); i++) {
            TransactionOutput out = tx.getOutput(i);
            if (out.getValue().isBIG()) {
                amount = out.getValue();
                outputIndex = i;
                break;
            }
        }
        if (amount == null || amount.getValue().compareTo(MIN_STAKE) < 0) {
            return;
        }
        // Deterministic activation: the block's own chain position, with a
        // chainlength fallback — never the node's current epoch.
        long epoch = 0L;
        try {
            epoch = chainEpochOf(block, store);
        } catch (Exception e) {
            try {
                net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(block.getHash());
                if (evaluation != null && evaluation.getChainlength() >= 0) {
                    epoch = evaluation.getChainlength() / networkParameters.getSlotsPerEpoch();
                }
            } catch (Exception ignored) {
                epoch = 0L;
            }
        }
        long activatedEpoch = epoch <= 0 ? 0L : epoch + MAX_SEED_LOOKAHEAD + 1;
        store.saveStakeBond(new net.bigtai.core.StakeBond(block.getHash(), tx.getHash(), outputIndex,
                parts[0], amount.getValue(), activatedEpoch));
    }

    /**
     * C6: is the state-transition group (bond set / confirm-time application)
     * active for THIS block? Keyed on the block's own chain epoch, never the
     * node's tip, so the answer is identical on every node.
     */
    public boolean stateTransitionActive(Block block, BlockStoreInterface store) {
        // The bond-set/confirm-time model applies at every epoch (the 2026-11
        // gates were removed when L0/ORDER were re-cut from genesis). Evaluating
        // the epoch keeps the call chain honest for callers that log it.
        evaluationEpoch(block, store, networkParameters.getSlotsPerEpoch());
        return true;
    }

    /**
     * C-10 (2026-12-04 review): the chain epoch of a reward-chain position.
     * Checkpoints are keyed this way; a beacon's wall-clock slot divided by
     * slotsPerEpoch is a different, far larger axis and must never be used to
     * invalidate checkpoints.
     */
    public static long chainEpochOfChainlength(long chainlength, long slotsPerEpoch) {
        if (chainlength < 0 || slotsPerEpoch <= 0) {
            return 0L;
        }
        return chainlength / slotsPerEpoch;
    }

    /**
     * The chain epoch a block is evaluated at: {@link #chainPositionOf} divided
     * by the epoch length. A block with no determinable position is epoch
     * {@code 0} — deterministic, because the position is a function of the
     * block's own ancestry, never of the local tip.
     */
    public static long evaluationEpoch(Block block, BlockStoreInterface store, long slotsPerEpoch) {
        long chainlength = chainPositionOf(block, store);
        if (chainlength < 0) {
            return 0L;
        }
        return slotsPerEpoch > 0 ? chainlength / slotsPerEpoch : 0L;
    }

    /**
     * Gate-B chain position of ANY block: the reward chainlength of its parent.
     *
     * <p>
     * Unlike {@link #evaluationChainlength}, which parses {@code RewardInfo}
     * out of the block's OWN first transaction and is therefore only meaningful
     * for beacons (it returns {@code -1} for STAKE/SLASHING/EXIT, whose tx 0 is a
     * deposit/proof/exit payload), this reads the parent: a beacon parent gives
     * its reward chainlength, genesis gives {@code 0}. A non-beacon parent falls
     * back to the branch parent. {@code -1} only when neither parent is a beacon
     * or genesis.
     */
    public static long chainPositionOf(Block block, BlockStoreInterface store) {
        // Both cases are handled by evaluationChainlength: a beacon reads its
        // own reward parent, any other container reads its DAG parent.
        return evaluationChainlength(block, store);
    }

    private static long parentRewardChainlength(Sha256Hash parentHash, BlockStoreInterface store) {
        if (parentHash == null) {
            return -1L;
        }
        try {
            Block parent = store.get(parentHash);
            if (parent == null) {
                return -1L;
            }
            if (parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return 0L;
            }
            if (parent.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                return -1L;
            }
            net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                    .parseChecked(parent.getTransactions().get(0).getData());
            return ri == null ? -1L : ri.getChainlength();
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof net.bigtai.exception.BlockStoreException) {
                // VAL-8 (review 2026-12-05): a store failure is not "no
                // position". Returning -1 turned it into epoch 0 and then into
                // a guarded/invalid verdict on this node only.
                throw new net.bigtai.server.data.TransientCheckException(
                        "stake chain position parent is not readable", e);
            }
            return -1L;
        }
    }

    /**
     * C6 spend guard, shared by block validation and mempool admission.
     *
     * <p>
     * An outpoint is guarded by the bond rule when (a) a bond row names it and
     * (b) the validator still has a stake record (a processed withdrawal deletes
     * it, which is what frees the bond).
     */
    /**
     * H2 (2026-12-01 review): the per-outpoint release marker written when the
     * deterministic release tranche deletes the bond. Keyed by outpoint so the
     * guard can still answer "released? at which chain epoch?" after the stake
     * row and bond rows are gone.
     */
    private static final String BOND_RELEASE_PREFIX = "bondrel_";

    /** pos_state key naming one released bonded outpoint. */
    private static String bondReleaseKey(Sha256Hash blockHash, Sha256Hash txHash, long index) {
        return BOND_RELEASE_PREFIX + blockHash + "_" + txHash + "_" + index;
    }

    /**
     * The chain epoch of the RECORDED release tranche for
     * {@code (blockHash, txHash, index)}, or {@code -1} when the bond has not
     * been released yet.
     *
     * <p>STK-N20 (2026-12-13 review): the marker names the tranche in which
     * {@code processWithdrawals} actually freed the bond, which can be later
     * than the nominal {@code withdrawableEpoch} when the churn cap deferred it.
     * The nominal epoch is NOT a release: a spend must wait for the recorded
     * tranche. When the marker is absent the bond is still locked; the caller
     * falls back to {@link #isGuardedBondOutput} (the row/bond still exists), so
     * a lagging node and a node that has run the tranche agree.
     */
    public static long bondReleaseEpoch(Sha256Hash blockHash, Sha256Hash txHash, long index,
            BlockStoreInterface store) throws net.bigtai.exception.BlockStoreException {
        byte[] marker = store.getPosState(WITHDRAW_SERVICE, bondReleaseKey(blockHash, txHash, index));
        if (marker == null) {
            return -1L;
        }
        try {
            return Long.parseLong(new String(marker, java.nio.charset.StandardCharsets.UTF_8).trim());
        } catch (NumberFormatException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "bond release marker is malformed for " + blockHash + ":" + txHash + ":" + index);
        }
    }

    /** The stake row that owns a bonded output, or null when this node has none. */
    private static StakeRecord bondOwner(Sha256Hash blockHash, Sha256Hash txHash, long index,
            BlockStoreInterface store) throws net.bigtai.exception.BlockStoreException {
        net.bigtai.core.StakeBond bond = store.getStakeBondByOutput(blockHash, txHash, index);
        if (bond != null && bond.getPubkey() != null) {
            StakeRecord row = store.getStakeDeposit(bond.getPubkey());
            if (row != null) {
                return row;
            }
        }
        return store.getStakeDepositByOutput(blockHash, txHash);
    }

    /**
     * H2: bond guard evaluated at the SPENDING block's chain epoch.
     *
     * <p>A bond is releasable only at or after its chain-derived release epoch.
     * Evaluating against "is the row still in this node's table" lets the same
     * spend be valid on a node whose tip is behind the release and invalid on a
     * node whose tip is past it. The verdict here is a function of the spending
     * block's position and the chain facts, so both nodes agree.
     *
     * @param spendingChainEpoch the spending block's own chain epoch
     *                           ({@link #evaluationEpoch}); {@code < 0} means
     *                           unknown (mempool admission) and falls back to
     *                           the latest-tip guard.
     */
    /**
     * F2 (2026-12-04 review): the withdrawable epoch of a slashing refund, or
     * {@code -1} when this node cannot yet place the slashing container on the
     * reward chain. {@code -1} is a DEFER signal: the old caller turned an
     * unknown position into {@code Long.MAX_VALUE}, which permanently rejected
     * a spend that a node with the confirming beacon accepts.
     */
    public static long slashingRefundReleaseEpoch(long confirmedChainlength, long slotsPerEpoch) {
        if (confirmedChainlength < 0 || slotsPerEpoch <= 0) {
            return -1L;
        }
        // STK-N15/N17: the confirming beacon's PARENT position is the effective
        // one, matching the row/refund-lock withdrawable epoch. Using L here was
        // one epoch too late.
        long position = confirmedChainlength > 0 ? confirmedChainlength - 1 : 0;
        return position / slotsPerEpoch + withdrawalDelayEpochs(slotsPerEpoch);
    }

    public static boolean isGuardedBondOutputAtPosition(Sha256Hash blockHash, Sha256Hash txHash, long index,
            BlockStoreInterface store, long slotsPerEpoch, long spendingChainEpoch)
            throws net.bigtai.exception.BlockStoreException {
        return isGuardedBondOutputAtPosition(blockHash, txHash, index, store, slotsPerEpoch,
                spendingChainEpoch, null);
    }

    /**
     * Chain-derived bond release query shared by verification, confirmation and
     * state queries. Release is a fact of the spending block's reward branch:
     * the bond generation's deterministic release tranche reached finality on
     * that ancestry and the spending epoch is at/after the tranche. A local
     * release marker is only a legacy fallback for fixtures with no lifecycle
     * ancestry; it never overrides the chain fact and can never make two nodes
     * disagree after an orphaned releasing beacon is unwound.
     */
    public static boolean isGuardedBondOutputAtPosition(Sha256Hash blockHash, Sha256Hash txHash, long index,
            BlockStoreInterface store, long slotsPerEpoch, long spendingChainEpoch, Block spendingBlock)
            throws net.bigtai.exception.BlockStoreException {
        Boolean chainReleased = chainBondReleasedForSpend(blockHash, txHash, index, store, slotsPerEpoch,
                spendingChainEpoch, spendingBlock);
        if (chainReleased != null) {
            return !chainReleased;
        }
        long releaseEpoch = bondReleaseEpoch(blockHash, txHash, index, store);
        if (releaseEpoch >= 0 && spendingChainEpoch >= 0) {
            return spendingChainEpoch < releaseEpoch;
        }
        if (releaseEpoch < 0) {
            // N18 (2026-12-14 review): a scheduled release whose tranche this
            // node has not processed yet is missing state, not a permanent
            // refusal. Defer; the next pass sees the marker.
            StakeRecord owner = bondOwner(blockHash, txHash, index, store);
            if (owner != null && owner.getWithdrawableEpoch() >= 0) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "bond release tranche is not recorded yet for " + blockHash + ":" + txHash);
            }
        }
        return isGuardedBondOutput(blockHash, txHash, index, store, slotsPerEpoch);
    }

    /**
     * Returns TRUE/FALSE when the bond's generation and release/finality are
     * derivable from the spending branch's reward ancestry, or null when the
     * branch carries no lifecycle evidence for this bond (legacy fixture, then
     * the caller uses the old marker/row path). Missing ancestry is a transient
     * deferral, never "not released".
     */
    private static Boolean chainBondReleasedForSpend(Sha256Hash blockHash, Sha256Hash txHash, long index,
            BlockStoreInterface store, long slotsPerEpoch, long spendingChainEpoch, Block spendingBlock)
            throws net.bigtai.exception.BlockStoreException {
        if (store == null || slotsPerEpoch <= 0) {
            return null;
        }
        net.bigtai.core.StakeBond bond = store.getStakeBondByOutput(blockHash, txHash, index);
        byte[] bondPubkey = bond == null ? null : bond.getPubkey();
        Sha256Hash bondOrigin = bond == null ? null : bond.getBlockHash();
        if (bondPubkey == null) {
            // A node that never applied the STAKE has no local bond row; the
            // chain still names the generation. Derive it from the STAKE block
            // or the owner row so the verdict never depends on local state.
            StakeRecord owner = bondOwner(blockHash, txHash, index, store);
            if (owner != null && owner.getPubkey() != null) {
                bondPubkey = owner.getPubkey();
                bondOrigin = owner.getBlockHash() != null ? owner.getBlockHash() : blockHash;
            } else {
                Block stakeBlock = store.get(blockHash);
                if (stakeBlock == null || stakeBlock.getBlockType() != BlockType.BLOCKTYPE_STAKE
                        || stakeBlock.getTransactions() == null || stakeBlock.getTransactions().isEmpty()) {
                    return null;
                }
                Transaction stakeTx = stakeBlock.getTransactions().get(0);
                if (stakeTx == null || stakeTx.getData() == null) {
                    return null;
                }
                try {
                    byte[][] parts = parseStakeDepositData(stakeTx.getData());
                    bondPubkey = parts.length > 0 ? parts[0] : null;
                } catch (Exception e) {
                    return null;
                }
                bondOrigin = blockHash;
            }
        }
        if (bondPubkey == null) {
            return null;
        }
        Block anchor = null;
        try {
            if (spendingBlock != null) {
                anchor = spendRewardAnchor(spendingBlock, store);
                if (anchor == null) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "spending block reward anchor is not available for " + spendingBlock.getHash());
                }
            } else {
                net.bigtai.core.TXReward tip = store.getMaxConfirmedReward();
                if (tip != null && tip.getBlockHash() != null) {
                    anchor = store.get(tip.getBlockHash());
                }
            }
            if (anchor == null) {
                return null;
            }
            if (anchor.getBlockType() != BlockType.BLOCKTYPE_BEACON
                    && anchor.getBlockType() != BlockType.BLOCKTYPE_INITIAL) {
                // A reward branch whose parent is not a beacon/genesis is a
                // deterministic invalid branch, not a legacy fallback.
                throw new net.bigtai.server.data.TransientCheckException(
                        "spending reward anchor is a non-beacon block: " + anchor.getHash());
            }
            AncestryFold fold = branchFold(anchor, store);
            String pubHex = Utils.HEX.encode(bondPubkey);
            List<AncestryFold.BranchGeneration> generations = fold.generations(store);
            AncestryFold.BranchGeneration match = null;
            int matchesForPubkey = 0;
            for (AncestryFold.BranchGeneration g : generations) {
                if (!pubHex.equals(g.pubkeyHex())) {
                    continue;
                }
                matchesForPubkey++;
                if (bondOrigin != null && bondOrigin.equals(g.originStakeBlock())) {
                    match = g;
                }
            }
            if (match == null && matchesForPubkey == 1) {
                for (AncestryFold.BranchGeneration g : generations) {
                    if (pubHex.equals(g.pubkeyHex())) {
                        match = g;
                        break;
                    }
                }
            }
            if (match == null) {
                return null; // no lifecycle generation on this branch: legacy path
            }
            if (match.releaseEpoch() < 0) {
                return Boolean.FALSE;
            }
            long anchorChainlength;
            try {
                anchorChainlength = store.getRewardChainLength(anchor.getHash());
                if (anchorChainlength < 0 && anchor.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                    net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                            .parseChecked(anchor.getTransactions().get(0).getData());
                    anchorChainlength = ri == null ? -1L : ri.getChainlength();
                }
                if (anchorChainlength < 0 && anchor.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    anchorChainlength = 0L;
                }
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "bond release anchor position is not readable", e);
            }
            if (anchorChainlength < 0) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "bond release anchor position is not derivable for " + anchor.getHash());
            }
            long anchorEpoch = anchorChainlength / slotsPerEpoch;
            if (match.releaseEpoch() > anchorEpoch) {
                return Boolean.FALSE;
            }
            if (spendingChainEpoch >= 0 && spendingChainEpoch < match.releaseEpoch()) {
                return Boolean.FALSE;
            }
            CasperService.AncestryFinality finality = CasperService.finalityOnAncestry(
                    anchor, store, slotsPerEpoch, anchorEpoch);
            if (finality == null || !finality.complete) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "bond release finality ancestry is incomplete at " + anchor.getHash());
            }
            return finality.highestFinalizedEpoch >= match.releaseEpoch();
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "bond release ancestry is not derivable for " + blockHash + ":" + txHash, e);
        }
    }

    /** The nearest beacon (or genesis) DAG ancestor of a spending block. */
    private static Block spendRewardAnchor(Block block, BlockStoreInterface store)
            throws net.bigtai.exception.BlockStoreException {
        if (block == null) {
            return null;
        }
        java.util.ArrayDeque<Sha256Hash> queue = new java.util.ArrayDeque<>();
        java.util.Set<Sha256Hash> seen = new java.util.HashSet<>();
        if (block.getPrevBlockHash() != null) {
            queue.addLast(block.getPrevBlockHash());
        }
        if (block.getPrevBranchBlockHash() != null) {
            queue.addLast(block.getPrevBranchBlockHash());
        }
        int budget = 2 * NetworkParameters.CHAINLENGTH_CUTOFF;
        while (!queue.isEmpty() && budget-- > 0) {
            Sha256Hash hash = queue.removeFirst();
            if (hash == null || !seen.add(hash)) {
                continue;
            }
            Block parent = store.get(hash);
            if (parent == null) {
                continue; // missing dependency: caller defers
            }
            if (parent.getBlockType() == BlockType.BLOCKTYPE_BEACON
                    || parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return parent;
            }
            if (parent.getPrevBlockHash() != null) {
                queue.addLast(parent.getPrevBlockHash());
            }
            if (parent.getPrevBranchBlockHash() != null) {
                queue.addLast(parent.getPrevBranchBlockHash());
            }
        }
        return null;
    }

    public static boolean isGuardedBondOutput(Sha256Hash blockHash, Sha256Hash txHash, long index,
            BlockStoreInterface store, long slotsPerEpoch) throws net.bigtai.exception.BlockStoreException {
        net.bigtai.core.StakeBond bond = store.getStakeBondByOutput(blockHash, txHash, index);
        if (bond != null) {
            return store.getStakeDeposit(bond.getPubkey()) != null;
        }
        // C-6: the bond exists as soon as the STAKE block exists, even before the
        // bond row is written (confirm-time application). Derive it from the
        // block: a BIG output >= MIN_STAKE of a STAKE block is guarded until it
        // is genuinely spent (a withdrawal deletes the stake and frees it).
        Block stakeBlock = store.get(blockHash);
        if (stakeBlock == null || stakeBlock.getBlockType() != BlockType.BLOCKTYPE_STAKE) {
            return false;
        }
        Transaction stakeTx = null;
        for (Transaction t : stakeBlock.getTransactions()) {
            if (t.getHash().equals(txHash)) {
                stakeTx = t;
                break;
            }
        }
        if (stakeTx == null || index < 0 || index >= stakeTx.getOutputs().size()) {
            return false;
        }
        net.bigtai.core.TransactionOutput bondedOut = stakeTx.getOutput((int) index);
        if (!bondedOut.getValue().isBIG()
                || bondedOut.getValue().getValue().compareTo(MIN_STAKE) < 0) {
            return false;
        }
        // The block-derived guard covers the window BEFORE the STAKE block is
        // confirmed (no bond row exists yet). Once it is confirmed, the bond
        // rows are authoritative: a withdrawal deletes them and frees the
        // output, so a confirmed block without a bond row is released, not
        // guarded.
        if (CanonicalConfirmation.isBlockConfirmedOnCanonicalBranch(blockHash, store)) {
            // STK-2 (review 2026-12-05): a STAKE deferred by the churn cap is
            // confirmed but has no bond row yet. Releasing its output here let
            // the owner spend it before the deferred apply ran; the apply then
            // saw a spent output and wrote no bond, leaving full election weight
            // with nothing slashable. Keep it guarded while the transition is
            // still owed.
            if (stakeTransitionPending(blockHash, store)) {
                return true;
            }
            return false;
        }
        // A reverted deposit keeps its row but deactivates it: the bond was
        // released, so the output must be spendable again.
        net.bigtai.core.StakeRecord owner = store.getStakeDepositByOutput(blockHash, txHash);
        if (owner != null && owner.getActivatedEpoch() < 0) {
            return false;
        }
        net.bigtai.core.UTXO bondedUtxo = store.getTransactionOutput(blockHash, txHash, index);
        return bondedUtxo == null || bondedUtxo.getSpenderBlockHash() == null
                || net.bigtai.core.Sha256Hash.ZERO_HASH.equals(bondedUtxo.getSpenderBlockHash());
    }

    /**
     * STK-2: true when this block's transition is still queued for a later
     * apply-epoch (churn deferral / retry). A store failure must defer, never
     * release the bond.
     */
    static boolean stakeTransitionPending(Sha256Hash blockHash, BlockStoreInterface store) {
        if (blockHash == null) {
            return false;
        }
        String blockHex = Utils.HEX.encode(blockHash.getBytes());
        try {
            // STK-N17 writes `p_<beacon>_<block>`; a scan by the `_<block>`
            // suffix finds every beacon that queued this block. (The old
            // `p_<block>` row is still accepted for an upgraded store.)
            for (Map.Entry<String, byte[]> e : store.getPosStateByServicePrefix(
                    net.bigtai.server.service.PosTransitionService.SERVICE,
                    net.bigtai.server.service.PosTransitionService.PENDING_PREFIX).entrySet()) {
                String key = e.getKey();
                if (!key.endsWith("_" + blockHex)
                        && !key.equals(net.bigtai.server.service.PosTransitionService.PENDING_PREFIX + blockHex)) {
                    continue;
                }
                byte[] marker = e.getValue();
                // Review of d843bc856: only a CHURN deferral (last byte 1) is a
                // chain fact every node shares. A failure-retry marker is
                // node-local; using it would make the same spend valid on one
                // node and not another.
                if (marker != null && marker.length > 0 && marker[marker.length - 1] == 1) {
                    return true;
                }
            }
            return false;
        } catch (UnsupportedOperationException notSupported) {
            // A store that cannot enumerate keys: fall back to the legacy row.
            try {
                byte[] marker = store.getPosState(net.bigtai.server.service.PosTransitionService.SERVICE,
                        net.bigtai.server.service.PosTransitionService.PENDING_PREFIX + blockHex);
                return marker != null && marker.length > 0 && marker[marker.length - 1] == 1;
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "pending stake transition state is not readable for " + blockHash, e);
            }
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "pending stake transition state is not readable for " + blockHash, e);
        }
    }

    /**
     * Marks the deposit output spend-pending so the depositor's wallet treats it as
     * locked.
     */
    private void lockBondedOutput(Block block, Transaction tx, long outputIndex, BlockStoreInterface store)
            throws Exception {
        if (outputIndex < 0 || outputIndex >= tx.getOutputs().size()) {
            return;
        }
        TransactionOutput out = tx.getOutput((int) outputIndex);
        if (!out.getValue().isBIG()) {
            return;
        }
        UTXO utxo = new UTXO();
        utxo.setBlockHash(block.getHash());
        utxo.setHash(tx.getHash());
        utxo.setIndex(outputIndex);
        utxo.setValue(out.getValue());
        store.updateTransactionOutputSpendPending(List.of(utxo));
    }

    /**
     * The expected proposer's ML-DSA pubkey for {@code slot}: deterministic
     * selection over the epoch's validator snapshot with the selection seed —
     * the same inputs beacon validation uses (see
     * RandaoService.selectionMixForSlot).
     */
    /** The confirmed reward tip block, or null when it cannot be read. */
    private static Block confirmedTipBlock(BlockStoreInterface store) {
        try {
            net.bigtai.core.TXReward tip = store.getMaxConfirmedReward();
            return tip == null ? null : store.get(tip.getBlockHash());
        } catch (Exception e) {
            return null;
        }
    }

    // ---- slash ledger (phase-3 evaluation point) -------------------------

    /**
     * pos_state service holding, per validator, the CHAINLENGTH at which its
     * slash was applied (the slashing block's parent reward chainlength).
     *
     * <p>This is the storage seed for {@code plan/l0-consensus-redesign.md}'s
     * evaluation point: "slashed" must be answerable for the state at a block's
     * parent, not only for "now". Without a chainlength, a syncing node that
     * already applied a later slash rejects a historical EXIT the mesh confirmed
     * (C9), and every node's answer depends on how far it has replayed.
     */
    public static final String SLASH_LEDGER_SERVICE = "posslash";

    /** The chainlength a block is evaluated against: its parent's reward chainlength. */
    public static long evaluationChainlength(Block block, BlockStoreInterface store) {
        if (block == null) {
            return -1L;
        }
        // F3 (2026-12-04 review): only a BEACON carries RewardInfo in tx 0.
        // Parsing tx 0 of an EXIT/STAKE/SLASHING container threw, returned -1,
        // and callers fell back to epoch 0 — every validator that joined after
        // epoch 0 was permanently exit-ineligible and the slashed-at check was
        // skipped. For any other block the position is its parent's reward
        // chainlength (deterministic from the block's own ancestry).
        if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
            long fromPrev = parentRewardChainlength(block.getPrevBlockHash(), store);
            if (fromPrev >= 0) {
                return fromPrev;
            }
            return parentRewardChainlength(block.getPrevBranchBlockHash(), store);
        }
        try {
            Sha256Hash prev = new net.bigtai.core.RewardInfo()
                    .parseChecked(block.getTransactions().get(0).getData()).getPrevRewardHash();
            return store.getRewardChainLength(prev);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof net.bigtai.exception.BlockStoreException) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "stake chain position is not readable", e);
            }
            return -1L;
        }
    }

    /** Record the EARLIEST chainlength at which {@code pubkey} was slashed. */
    public static void recordSlashAt(byte[] pubkey, long chainlength, BlockStoreInterface store) {
        if (pubkey == null || chainlength < 0) {
            return;
        }
        try {
            String key = Utils.HEX.encode(pubkey);
            byte[] existing = store.getPosState(SLASH_LEDGER_SERVICE, key);
            if (existing != null) {
                // C5: upgraded rows carry "position:generation".
                long prev = parsePosition(existing);
                if (prev >= 0 && prev <= chainlength) {
                    return;
                }
            }
            store.savePosState(SLASH_LEDGER_SERVICE, key,
                    Long.toString(chainlength).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // F2: propagate the failed ledger write so the enclosing
            // confirmation rolls back instead of committing partial slash state.
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash ledger write failed for " + Utils.HEX.encode(pubkey), e);
        }
    }

    /**
     * The chainlength at which {@code pubkey} was slashed, or {@code -1} when the
     * ledger has no record. The single read used by the C5 penalty window: the
     * live slash count and the live withdrawable epochs are node-local, this
     * position is not.
     */
    public static long slashChainlengthOf(byte[] pubkey, BlockStoreInterface store) {
        if (pubkey == null) {
            return -1L;
        }
        try {
            byte[] v = store.getPosState(SLASH_LEDGER_SERVICE, Utils.HEX.encode(pubkey));
            if (v == null) {
                return -1L;
            }
            return parsePosition(v);
        } catch (Exception e) {
            return -1L;
        }
    }

    /**
     * pos_state service holding, per validator, the CHAINLENGTH of its EXIT
     * block. Slashing already has such a position ledger ({@link
     * #SLASH_LEDGER_SERVICE}); exit state had only the node-local {@code
     * stake_deposits.exiting} flag, which made the ancestry-derived election set
     * depend on how far THIS node had applied blocks. Recording the position at
     * apply time makes "exited as of the anchor" a chain fact.
     */
    public static final String EXIT_LEDGER_SERVICE = "posexit";
    /** Record the EARLIEST chainlength at which {@code pubkey} requested exit. */
    public static void recordExitAt(byte[] pubkey, long chainlength, BlockStoreInterface store) {
        if (pubkey == null || chainlength < 0) {
            return;
        }
        try {
            String key = Utils.HEX.encode(pubkey);
            byte[] existing = store.getPosState(EXIT_LEDGER_SERVICE, key);
            if (existing != null) {
                // C5: upgraded rows carry "position:generation".
                long prev = parsePosition(existing);
                if (prev >= 0 && prev <= chainlength) {
                    return;
                }
            }
            store.savePosState(EXIT_LEDGER_SERVICE, key,
                    Long.toString(chainlength).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // F2: propagate the failed ledger write so the enclosing
            // confirmation rolls back instead of committing partial exit state.
            throw new net.bigtai.server.data.TransientCheckException(
                    "exit ledger write failed for " + Utils.HEX.encode(pubkey), e);
        }
    }

    /** Remove a withdrawn exit position (the EXIT block was reorged away). */
    public static void clearExitAt(byte[] pubkey, BlockStoreInterface store) {
        if (pubkey == null) {
            return;
        }
        try {
            store.deletePosState(EXIT_LEDGER_SERVICE, Utils.HEX.encode(pubkey));
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // F2: a failed revert write must abort the unwind, not leave the
            // node excluding a validator the surviving chain still contains.
            throw new net.bigtai.server.data.TransientCheckException(
                    "exit ledger delete failed for " + Utils.HEX.encode(pubkey), e);
        }
    }

    /**
     * True when {@code pubkey} had requested exit at or before {@code
     * chainlength}. A validator with no ledger row has not exited as of any
     * position.
     */
    public static boolean isExitedAsOf(byte[] pubkey, long chainlength, BlockStoreInterface store) {
        if (pubkey == null || chainlength < 0) {
            return false;
        }
        try {
            byte[] v = store.getPosState(EXIT_LEDGER_SERVICE, Utils.HEX.encode(pubkey));
            if (v == null) {
                return false;
            }
            long position = parsePosition(v);
            return position >= 0 && position <= chainlength;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // S3 (2026-12-17 review): a read failure is missing chain state, not
            // "not exited". Returning false kept an exited validator in the set
            // on this node only.
            throw new net.bigtai.server.data.TransientCheckException(
                    "exit ledger is not readable for " + Utils.HEX.encode(pubkey), e);
        }
    }

    /** True when the ledger knows any slash position for {@code pubkey}. */
    public static boolean hasSlashRecord(byte[] pubkey, BlockStoreInterface store) {
        if (pubkey == null) {
            return false;
        }
        try {
            return store.getPosState(SLASH_LEDGER_SERVICE, Utils.HEX.encode(pubkey)) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * True when {@code pubkey} was slashed at or before {@code chainlength} —
     * the decision's predicate: a verdict is a function of the chain position
     * being evaluated, never of how far this node has replayed. A validator with
     * no ledger row is never slashed as of any position.
     */
    public static boolean isSlashedAsOf(byte[] pubkey, long chainlength, BlockStoreInterface store) {
        if (pubkey == null || chainlength < 0) {
            return false;
        }
        try {
            byte[] v = store.getPosState(SLASH_LEDGER_SERVICE, Utils.HEX.encode(pubkey));
            if (v == null) {
                return false;
            }
            long position = parsePosition(v);
            return position >= 0 && position <= chainlength;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash ledger position is not derivable", e);
        }
    }

    /**
     * Branch-keyed confirmation record for a slash: {@code <pubkey>:<beacon>} in
     * the {@code posslash} service. The legacy per-pubkey row is still written
     * for the correlation penalty and gate-off replay; this row answers "was
     * this slash confirmed on the anchor's branch?".
     */
    public static void recordSlashConfirmedAt(byte[] pubkey, long chainlength, Block confirmingBeacon,
            BlockStoreInterface store) {
        recordSlashConfirmedAt(pubkey, chainlength,
                confirmingBeacon != null ? confirmingBeacon.getHash() : null, store);
    }

    public static void recordSlashConfirmedAt(byte[] pubkey, long chainlength, Sha256Hash confirmingBeaconHash,
            BlockStoreInterface store) {
        recordSlashConfirmedAt(pubkey, chainlength, confirmingBeaconHash, currentGeneration(pubkey, store), store);
    }

    /** Confirmation records the generation carried by the branch outcome, never a local row lookup. */
    public static void recordSlashConfirmedAt(byte[] pubkey, long chainlength, Sha256Hash confirmingBeaconHash,
            Sha256Hash generation, BlockStoreInterface store) {
        if (generation == null) {
            // N6(c): a confirmed container while the key has no live deposit has
            // no generation to scope to. Never write a bare record.
            return;
        }
        recordBranchPosition(SLASH_LEDGER_SERVICE, pubkey, chainlength, confirmingBeaconHash, generation, store);
        // STK-N15: the CONFIRMED position is authoritative. A save-time row may
        // hold the container's own (submitter-chosen) parent; overwrite it so
        // the legacy fallback agrees with the branch record every node uses.
        forceLedgerPosition(SLASH_LEDGER_SERVICE, pubkey, chainlength, generation, store);
    }

    /** Branch-keyed confirmation record for an exit, in the {@code posexit} service. */
    public static void recordExitConfirmedAt(byte[] pubkey, long chainlength, Block confirmingBeacon,
            BlockStoreInterface store) {
        recordExitConfirmedAt(pubkey, chainlength,
                confirmingBeacon != null ? confirmingBeacon.getHash() : null, store);
    }

    public static void recordExitConfirmedAt(byte[] pubkey, long chainlength, Sha256Hash confirmingBeaconHash,
            BlockStoreInterface store) {
        recordExitConfirmedAt(pubkey, chainlength, confirmingBeaconHash,
                branchGenerationForExit(pubkey, confirmingBeaconHash, store), store);
    }

    /**
     * F4: the confirmation record is scoped to the branch-derived generation
     * (the originating STAKE block on the confirming beacon's ancestry), never
     * to this node's mutable stake row. Two nodes holding the same branch but
     * different local rows must write the same branch and legacy ledger
     * values, or exit exclusion and withdrawable timing diverge.
     */
    public static void recordExitConfirmedAt(byte[] pubkey, long chainlength, Sha256Hash confirmingBeaconHash,
            Sha256Hash generation, BlockStoreInterface store) {
        if (generation == null) {
            return;
        }
        recordBranchPosition(EXIT_LEDGER_SERVICE, pubkey, chainlength, confirmingBeaconHash, generation, store);
        forceLedgerPosition(EXIT_LEDGER_SERVICE, pubkey, chainlength, generation, store);
    }

    /**
     * The generation identity an EXIT confirmation applies to, resolved from
     * the branch ending at {@code confirmingBeaconHash}: the latest confirmed
     * STAKE generation for the key, or the synthetic genesis-seed identity when
     * the key has no STAKE generation on the branch. A missing/unreadable
     * branch state is a retryable read failure.
     */
    public static Sha256Hash branchGenerationForExit(byte[] pubkey, Sha256Hash confirmingBeaconHash,
            BlockStoreInterface store) {
        if (pubkey == null || confirmingBeaconHash == null || store == null) {
            return null;
        }
        try {
            AncestryFold.BranchGeneration generation = latestBranchGeneration(pubkey, confirmingBeaconHash,
                    store);
            if (generation != null && generation.originStakeBlock() != null) {
                return generation.originStakeBlock();
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "exit confirmation generation ancestry is not readable", e);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "exit confirmation generation ancestry is not readable", e);
        }
        if (isGenesisSeedIdentity(pubkey, store)) {
            return Sha256Hash.of(pubkey);
        }
        return null;
    }

    /**
     * The generation (earliest bond of the current deposit) this node knows for
     * a pubkey. N2 (2026-12-14 review): the generation must be the caller's
     * branch-derived identity; this helper is only the local-row view used by
     * callers that already hold the row. The active-set reader passes the
     * candidate's own block hash instead.
     */
    public static Sha256Hash currentGeneration(byte[] pubkey, BlockStoreInterface store) {
        if (pubkey == null || store == null) {
            return null;
        }
        try {
            return generationOf(store.getStakeDeposit(pubkey));
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake generation is not readable for " + Utils.HEX.encode(pubkey), e);
        }
    }

    /**
     * The generation identity of a stake row: the earliest bond's STAKE block, or
     * a stable synthetic id for a genesis seed (which has no STAKE block).
     */
    public static Sha256Hash generationOf(StakeRecord row) {
        if (row == null || row.getPubkey() == null) {
            return null;
        }
        if (row.getBlockHash() != null) {
            return row.getBlockHash();
        }
        return Sha256Hash.of(row.getPubkey());
    }

    /** Branch release fact prefix: brel_<pubkeyHex>:<generationHex>:<anchorHash>. */
    private static final String BRANCH_RELEASE_PREFIX = "brel_";
    /**
     * Per-confirming-beacon withdrawal release outcome. It is a branch fact
     * (which pubkeys this beacon released), not a pre-release snapshot: on a
     * reorg the state is recomputed from the remaining branch's fold.
     */
    private static final String WITHDRAW_RELEASE_PREFIX = "wrel_";

    private static String withdrawalReleaseKey(Block confirmingBeacon, byte[] pubkey) {
        return WITHDRAW_RELEASE_PREFIX + Utils.HEX.encode(confirmingBeacon.getHash().getBytes())
                + "_" + Utils.HEX.encode(pubkey);
    }

    /** Legacy epoch marker prefix retained only for cleanup of old rows. */
    private static final String WITHDRAW_EPOCH_PREFIX = "wep_";

    private static String recordBranchRelease(StakeRecord stake, long epoch, Sha256Hash anchorHash,
            BlockStoreInterface store) {
        if (stake == null || stake.getPubkey() == null || store == null) {
            return null;
        }
        Sha256Hash anchor = anchorHash;
        if (anchor == null) {
            try {
                net.bigtai.core.TXReward tip = store.getMaxConfirmedReward();
                anchor = tip == null ? null : tip.getBlockHash();
            } catch (Exception ignore) {
                anchor = null;
            }
        }
        if (anchor == null) {
            return null;
        }
        Sha256Hash generation = generationOf(stake);
        if (generation == null) {
            return null;
        }
        String key = BRANCH_RELEASE_PREFIX + Utils.HEX.encode(stake.getPubkey()) + ":"
                + generation + ":" + anchor;
        try {
            store.savePosState(WITHDRAW_SERVICE, key,
                    Long.toString(epoch).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return key;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch bond-release fact could not be recorded for pubkey="
                            + Utils.HEX.encode(stake.getPubkey()), e);
        }
    }

    private static AncestryFold branchFold(Block anchor, BlockStoreInterface store)
            throws net.bigtai.exception.BlockStoreException {
        return branchFold(anchor.getHash(), store, anchor.getParams());
    }

    /** Body-free branch fold: only the anchor hash + persisted branch facts are required. */
    private static AncestryFold branchFold(Sha256Hash anchorHash, BlockStoreInterface store)
            throws net.bigtai.exception.BlockStoreException {
        return branchFold(anchorHash, store, null);
    }

    /** Public branch fold for branch-derived validators outside this service. */
    public static AncestryFold branchFoldFor(Sha256Hash anchorHash, BlockStoreInterface store)
            throws net.bigtai.exception.BlockStoreException {
        if (anchorHash == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch fold anchor is unavailable");
        }
        return branchFold(anchorHash, store);
    }

    private static AncestryFold branchFold(Sha256Hash anchorHash, BlockStoreInterface store,
            NetworkParameters anchorParams) throws net.bigtai.exception.BlockStoreException {
        long anchorChainlength = store.getRewardChainLength(anchorHash);
        if (anchorChainlength < 0) {
            BranchFacts.BeaconFact fact = BranchFacts.read(anchorHash, store);
            if (fact != null) {
                anchorChainlength = fact.chainlength();
            }
        }
        if (anchorChainlength < 0) {
            try {
                Block anchor = store.get(anchorHash);
                if (anchor != null && anchor.getTransactions() != null
                        && !anchor.getTransactions().isEmpty()
                        && anchor.getTransactions().get(0).getData() != null) {
                    net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                            .parseChecked(anchor.getTransactions().get(0).getData());
                    anchorChainlength = ri == null ? -1L : ri.getChainlength();
                }
            } catch (Exception ignore) {
                anchorChainlength = -1L;
            }
        }
        NetworkParameters params = anchorParams != null ? anchorParams : store.getParams();
        return AncestryFold.walk(anchorHash, anchorChainlength, store, params);
    }

    /**
     * True when {@code stakeBlock} belongs to an accepted bond generation on
     * the branch containing {@code confirmingBeacon}. Uses the SAME
     * finalized-release re-stake predicate as the ancestry fold, never local
     * stake-row flags.
     */
    public static boolean stakeAcceptedOnBranch(Block stakeBlock, Block confirmingBeacon,
            BlockStoreInterface store) throws net.bigtai.exception.BlockStoreException {
        if (stakeBlock == null || confirmingBeacon == null || store == null) {
            return false;
        }
        AncestryFold fold = branchFold(confirmingBeacon, store);
        AncestryFold.Derived derived = fold.derive(store);
        if (derived.acceptedStakeBlocks().contains(stakeBlock.getHash())) {
            return true;
        }
        String pubHex = null;
        try {
            if (stakeBlock.getTransactions() != null && !stakeBlock.getTransactions().isEmpty()) {
                byte[][] parts = parseStakeDepositData(stakeBlock.getTransactions().get(0).getData());
                if (parts.length > 0 && parts[0] != null) {
                    pubHex = Utils.HEX.encode(parts[0]);
                }
            }
        } catch (Exception ignore) {
            pubHex = null;
        }
        if (pubHex != null) {
            for (AncestryFold.BranchGeneration g : derived.generations()) {
                if (pubHex.equals(g.pubkeyHex())) {
                    // A prior generation exists on this branch, but this block
                    // was not accepted by the fold: reject the re-stake.
                    return false;
                }
            }
        }
        // No branch generation for this key (manual/legacy fixture or an
        // unreferenced confirming batch): keep the local path's decision.
        return true;
    }

    /** The branch generation covering {@code offencePositionBound}, or null. */
    public static AncestryFold.BranchGeneration branchGenerationAtOffence(byte[] pubkey,
            long offencePositionBound, Sha256Hash branchAnchor, BlockStoreInterface store)
            throws net.bigtai.exception.BlockStoreException {
        if (pubkey == null || branchAnchor == null || store == null) {
            return null;
        }
        AncestryFold fold = branchFold(branchAnchor, store);
        String pubHex = Utils.HEX.encode(pubkey);
        NetworkParameters params = store.getParams();
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        long offenceEpoch = slots > 0 ? Math.max(0L, (offencePositionBound + 1) / slots) : -1L;
        AncestryFold.BranchGeneration match = null;
        for (AncestryFold.BranchGeneration g : fold.generations(store)) {
            if (!pubHex.equals(g.pubkeyHex())) {
                continue;
            }
            if (g.startPosition() > offencePositionBound + 1L) {
                continue;
            }
            match = g; // generations are in ascending accepted order
        }
        if (match == null) {
            return null;
        }
        if (match.activationEpoch() >= 0 && offenceEpoch >= 0
                && match.activationEpoch() > offenceEpoch) {
            return null;
        }
        if (match.exitPosition() >= 0 && match.exitPosition() <= offencePositionBound) {
            return null;
        }
        if (match.slashPosition() >= 0 && match.slashPosition() <= offencePositionBound) {
            return null;
        }
        return match;
    }

    /** True when {@code generation}'s withdrawal release is a fact of this branch before evidence. */
    public static boolean branchGenerationReleasedBefore(AncestryFold.BranchGeneration generation,
            Sha256Hash evidenceAnchor, BlockStoreInterface store)
            throws net.bigtai.exception.BlockStoreException {
        if (generation == null || evidenceAnchor == null || store == null || generation.releaseEpoch() < 0) {
            return false;
        }
        BranchFacts.BeaconFact anchorFact = BranchFacts.read(evidenceAnchor, store);
        Block anchor = null;
        long anchorChainlength = store.getRewardChainLength(evidenceAnchor);
        if (anchorFact == null) {
            anchor = store.get(evidenceAnchor);
            if (anchor == null) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "slashing evidence anchor block is unavailable: " + evidenceAnchor);
            }
            if (anchor.getBlockType() != BlockType.BLOCKTYPE_BEACON
                    && anchor.getBlockType() != BlockType.BLOCKTYPE_INITIAL) {
                throw new net.bigtai.exception.VerificationException(
                        "slashing evidence anchor is a non-beacon block: " + evidenceAnchor);
            }
        }
        NetworkParameters params = anchor != null && anchor.getParams() != null
                ? anchor.getParams() : store.getParams();
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        if (slots <= 0) {
            return false;
        }
        try {
            if (anchorChainlength < 0 && anchor != null
                    && anchor.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                anchorChainlength = 0L;
            }
            if (anchorChainlength < 0 && anchor != null && anchor.getTransactions() != null
                    && !anchor.getTransactions().isEmpty()
                    && anchor.getTransactions().get(0).getData() != null) {
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(anchor.getTransactions().get(0).getData());
                anchorChainlength = ri == null ? -1L : ri.getChainlength();
            }
            if (anchorChainlength < 0 && anchorFact != null) {
                anchorChainlength = anchorFact.chainlength();
            }
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing evidence anchor position is not derivable", e);
        }
        if (anchorChainlength < 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing evidence anchor position is not derivable for " + evidenceAnchor);
        }
        long anchorEpoch = anchorChainlength / slots;
        if (generation.releaseEpoch() > anchorEpoch) {
            return false;
        }
        // The release tranche is processed once the branch has finalized that
        // epoch. Finality is itself derived from the branch's embedded votes,
        // never from local rows/markers or an apply-written ledger marker.
        AncestryFold fold = branchFold(evidenceAnchor, store);
        List<AncestryFold.BranchGeneration> generations;
        try {
            generations = fold.generations(store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch active set for bond release is not derivable", e);
        }
        BlockStoreInterface branchStore = AncestryFold.branchDerivedActiveStore(store, generations, slots);
        CasperService.AncestryFinality finality = CasperService.finalityOnAncestry(
                evidenceAnchor, anchorChainlength, branchStore, slots, anchorEpoch);
        if (finality == null || !finality.complete) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "bond release finality ancestry is incomplete at " + evidenceAnchor);
        }
        return finality.highestFinalizedEpoch >= generation.releaseEpoch();
    }

    /**
     * 2026-12-23 review item 1/decision 6: whether the validator's bond
     * generation was released on the branch ending at {@code evidenceAnchor}
     * BEFORE this evidence. The answer is reconstructed from the branch's
     * STAKE/EXIT/SLASHING facts, deterministic churn tranche and finality; it
     * never depends on whether a local stake row still exists.
     */
    public static boolean bondReleasedOnAncestry(byte[] pubkey, Sha256Hash generation,
            Sha256Hash evidenceAnchor, BlockStoreInterface store) {
        if (pubkey == null || evidenceAnchor == null || store == null) {
            return false;
        }
        try {
            AncestryFold fold = branchFold(evidenceAnchor, store);
            String pubHex = Utils.HEX.encode(pubkey);
            AncestryFold.BranchGeneration match = null;
            for (AncestryFold.BranchGeneration g : fold.generations(store)) {
                if (!pubHex.equals(g.pubkeyHex())) {
                    continue;
                }
                if (generation != null && !generation.equals(g.originStakeBlock())) {
                    continue;
                }
                match = g;
            }
            return match != null && branchGenerationReleasedBefore(match, evidenceAnchor, store);
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "bond release ancestry is not readable for " + Utils.HEX.encode(pubkey), e);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // C2: a generic failure is missing/unreadable branch state, not a
            // deterministic "bond not released" verdict. Returning false here
            // made one node consume a slash no-op while its peers applied it.
            throw new net.bigtai.server.data.TransientCheckException(
                    "bond release ancestry is not readable for " + Utils.HEX.encode(pubkey), e);
        }
    }

    /**
     * Branch-derived existing STAKE generation at {@code branchAnchor},
     * including slashed/exited state, withdrawal credentials, activation and
     * RANDAO commitment. This is the single consensus source used by both the
     * STAKE verifier and the STAKE apply path. When the branch carries no
     * lifecycle evidence at all (legacy/manual fixture), the local stake row is
     * kept as an explicit compatibility fallback; if the ancestry itself is
     * unavailable, a retryable TransientCheckException is thrown.
     */
    public static StakeRecord stakeGenerationOnBranch(byte[] pubkey, Sha256Hash branchAnchor,
            BlockStoreInterface store) {
        if (pubkey == null || store == null) {
            return null;
        }
        if (branchAnchor == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake branch ancestry is unavailable for " + Utils.HEX.encode(pubkey));
        }
        AncestryFold fold;
        AncestryFold.Derived derived;
        try {
            fold = branchFoldFor(branchAnchor, store);
            derived = fold.derive(store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            if (isLegacyAncestryAnchor(branchAnchor, store)) {
                return localStakeDeposit(store, pubkey);
            }
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            if (isLegacyAncestryAnchor(branchAnchor, store)) {
                return localStakeDeposit(store, pubkey);
            }
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake branch ancestry is not readable at " + branchAnchor, e);
        } catch (RuntimeException e) {
            if (isLegacyAncestryAnchor(branchAnchor, store)) {
                return localStakeDeposit(store, pubkey);
            }
            throw e;
        }
        String pubHex = Utils.HEX.encode(pubkey);
        boolean branchHasEvidence = (derived.generations() != null && !derived.generations().isEmpty())
                || (derived.lifecycleEvents() != null && !derived.lifecycleEvents().isEmpty());
        if (!branchHasEvidence) {
            // A readable branch with no lifecycle events is an empty branch
            // state, not permission to consult this node's local row: a node
            // that applied a stake on a sibling branch would otherwise judge
            // this candidate from that sibling's credentials/flags while a
            // fold-only node sees null. Only a synthetic legacy anchor keeps
            // the compatibility fallback, and a genesis-seed row is a chain
            // fixture with no STAKE generation yet. A real genesis parent is
            // readable (the fold stops at BLOCKTYPE_INITIAL), so a sibling
            // local non-seed row is never returned for it.
            if (isLegacyAncestryAnchor(branchAnchor, store)) {
                return localStakeDeposit(store, pubkey);
            }
            StakeRecord local = localStakeDeposit(store, pubkey);
            return isGenesisSeed(local) ? local : null;
        }
        StakeRecord branchRecord = derived.stakes() == null ? null : derived.stakes().get(pubHex);
        if (branchRecord != null) {
            StakeRecord record = new StakeRecord(branchRecord.getPubkey(),
                    branchRecord.getAmount(), branchRecord.getWithdrawalCredentials());
            record.setBlockHash(branchRecord.getBlockHash());
            record.setTxHash(branchRecord.getTxHash());
            record.setActivatedEpoch(branchRecord.getActivatedEpoch());
            record.setRandaoCommitment(branchRecord.getRandaoCommitment());
            record.setSlashed(derived.slashed() != null && derived.slashed().containsKey(pubHex));
            record.setExiting(derived.exited() != null && derived.exited().containsKey(pubHex));
            long bestStart = -1L;
            long withdrawable = -1L;
            if (derived.generations() != null) {
                for (AncestryFold.BranchGeneration g : derived.generations()) {
                    if (g != null && pubHex.equals(g.pubkeyHex()) && g.startPosition() >= bestStart) {
                        bestStart = g.startPosition();
                        withdrawable = g.withdrawableEpoch();
                    }
                }
            }
            record.setWithdrawableEpoch(withdrawable);
            return record;
        }
        boolean slashed = false;
        boolean exited = false;
        boolean sawLifecycle = false;
        if (derived.lifecycleEvents() != null) {
            for (AncestryFold.LifecycleEvent e : derived.lifecycleEvents()) {
                if (e == null || e.pubkey() == null
                        || !java.util.Arrays.equals(e.pubkey(), pubkey)) {
                    continue;
                }
                sawLifecycle = true;
                if (e.kind() == 'L') {
                    slashed = true;
                } else if (e.kind() == 'X') {
                    exited = true;
                }
            }
        }
        if (sawLifecycle && (slashed || exited)) {
            StakeRecord retired = new StakeRecord(pubkey, java.math.BigInteger.ZERO, null);
            retired.setSlashed(slashed);
            retired.setExiting(exited);
            return retired;
        }
        return null;
    }

    /**
     * True when a candidate STAKE at {@code branchAnchor} is a branch-accepted
     * replacement generation: the latest accepted generation for the key
     * exited (never slashed) and its deterministic withdrawal release epoch is
     * finalized on this branch. Shared by the verifier so a valid re-stake is
     * not permanently Invalid; missing ancestry defers.
     */
    public static boolean stakeResteakAcceptedOnBranch(byte[] pubkey, Sha256Hash branchAnchor,
            BlockStoreInterface store) {
        if (pubkey == null || store == null) {
            return false;
        }
        if (branchAnchor == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake re-stake ancestry is unavailable for " + Utils.HEX.encode(pubkey));
        }
        try {
            AncestryFold fold = branchFoldFor(branchAnchor, store);
            AncestryFold.Derived derived = fold.derive(store);
            if (derived == null || derived.generations() == null
                    || derived.generations().isEmpty()) {
                return false;
            }
            String pubHex = Utils.HEX.encode(pubkey);
            AncestryFold.BranchGeneration latest = null;
            for (AncestryFold.BranchGeneration g : derived.generations()) {
                if (g == null || !pubHex.equals(g.pubkeyHex())) {
                    continue;
                }
                if (latest == null || g.startPosition() >= latest.startPosition()) {
                    latest = g;
                }
            }
            if (latest == null || latest.slashPosition() >= 0
                    || latest.exitPosition() < 0 || latest.releaseEpoch() < 0) {
                return false;
            }
            if (derived.slashed() != null && derived.slashed().containsKey(pubHex)) {
                return false;
            }
            NetworkParameters params = store.getParams();
            long slots = params != null ? params.getSlotsPerEpoch() : 0L;
            if (slots <= 0) {
                return false;
            }
            return AncestryFold.releaseFinalizedBefore(branchAnchor, latest.releaseEpoch(),
                    slots, store, derived.generations());
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake re-stake ancestry is not readable at " + branchAnchor, e);
        } catch (RuntimeException e) {
            throw e;
        }
    }

    private static StakeRecord localStakeDeposit(BlockStoreInterface store, byte[] pubkey) {
        try {
            return store.getStakeDeposit(pubkey);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "local stake deposit is not readable for " + Utils.HEX.encode(pubkey), e);
        }
    }

    /** Best-effort derivation of a STAKE record from blocks on the ancestry. */
    public static StakeRecord findStakeRecordOnAncestry(byte[] pubkey, Sha256Hash anchorHash,
            BlockStoreInterface store) {
        if (pubkey == null || anchorHash == null || store == null) {
            return null;
        }
        try {
            AncestryFold fold = branchFold(anchorHash, store);
            String pubHex = Utils.HEX.encode(pubkey);
            AncestryFold.BranchGeneration match = null;
            for (AncestryFold.BranchGeneration g : fold.generations(store)) {
                if (pubHex.equals(g.pubkeyHex())) {
                    match = g;
                }
            }
            return match == null ? null : stakeRecordFromGeneration(match, store);
        } catch (Exception ignore) {
            return null;
        }
    }

    private static StakeRecord stakeRecordFromGeneration(AncestryFold.BranchGeneration generation,
            BlockStoreInterface store) throws net.bigtai.exception.BlockStoreException {
        if (generation == null || generation.pubkey() == null) {
            return null;
        }
        StakeRecord record = new StakeRecord(generation.pubkey(), generation.amount(),
                generation.withdrawalCredentials());
        record.setBlockHash(generation.originStakeBlock());
        record.setTxHash(generation.txHash());
        record.setActivatedEpoch(generation.activationEpoch());
        return record;
    }

    /** True when a confirmed live generation for {@code pubkey} existed at the offence position. */
    public static boolean validatorActiveAtOffenceFromBlocks(BlockStoreInterface store,
            Sha256Hash anchorHash, byte[] pubkey, long offencePositionBound) {
        if (store == null || anchorHash == null || pubkey == null) {
            return false;
        }
        try {
            return branchGenerationAtOffence(pubkey, offencePositionBound, anchorHash, store) != null;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "offence ancestry is not readable for " + Utils.HEX.encode(pubkey), e);
        }
    }

    /**
     * True when the branch ending at {@code anchorHash} has any confirmed
     * STAKE/EXIT/SLASHING lifecycle fact. When it does, the branch is
     * authoritative and a local stake row must never override it; only the
     * legacy fixture case (no lifecycle blocks at all) may consult local rows.
     */
    public static boolean branchHasLifecycleEvents(BlockStoreInterface store, Sha256Hash anchorHash) {
        if (store == null || anchorHash == null) {
            return false;
        }
        try {
            AncestryFold fold = branchFold(anchorHash, store);
            AncestryFold.Derived derived = fold.derive(store);
            return !derived.generations().isEmpty()
                    || !derived.slashed().isEmpty()
                    || !derived.exited().isEmpty();
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch lifecycle ancestry is not readable at " + anchorHash, e);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch lifecycle ancestry is not readable at " + anchorHash, e);
        }
    }

    /**
     * True when confirming {@code slashingBlock} at {@code confirmingBeacon}
     * would actually slash (not consume a deterministic no-op because the bond
     * generation was released before the evidence or the offence predates the
     * generation). Validation-mode folds use this to predict the branch
     * outcome an unconfirmed parent will record at confirmation; it performs
     * no state writes.
     */
    public static boolean slashingWouldApplyOnBranch(Block slashingBlock, Sha256Hash confirmingBeacon,
            BlockStoreInterface store) {
        if (slashingBlock == null || confirmingBeacon == null || store == null
                || slashingBlock.getTransactions() == null || slashingBlock.getTransactions().isEmpty()) {
            return false;
        }
        try {
            Transaction tx = slashingBlock.getTransactions().get(0);
            if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
                return false;
            }
            Map<String, Object> data;
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> parsed = Json.jsonmapper().readValue(tx.getData(), Map.class);
                data = parsed;
            } catch (Exception malformedEvidence) {
                // Deterministic malformed evidence is rejected by
                // checkSlashingSolidity; it is not a missing chain read.
                return false;
            }
            NetworkParameters params = slashingBlock.getParams() != null
                    ? slashingBlock.getParams() : store.getParams();
            long slotsPerEpoch = Math.max(1L, params != null ? params.getSlotsPerEpoch() : 1L);
            Sha256Hash evidenceAnchor = branchAnchorBefore(confirmingBeacon, store);
            if (evidenceAnchor == null) {
                evidenceAnchor = slashingBlock.getPrevBlockHash();
            }
            byte[] pubkey;
            long offencePositionBound;
            long offencePositionForGenerationCheck;
            if (data.get("bridgeSigning1") != null) {
                net.bigtai.core.BridgeSigningRecord record =
                        SlashingService.parseBridgeSigningRecord(data.get("bridgeSigning1"));
                if (record == null) {
                    return false;
                }
                pubkey = record.signerPubkeyBytes();
                // Same own-position anchor as applySlashing for bridge evidence.
                evidenceAnchor = SlashingService.slashingBlockBranchAnchor(slashingBlock, store);
                if (evidenceAnchor == null) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "slashing block branch anchor is unavailable for "
                                    + slashingBlock.getHashAsString());
                }
                // F3 (2026-12-26 review): the deterministic TARGET epoch is the
                // offence position; the record-supplied source epoch is not.
                long offenceEpoch = Math.max(0L, record.getEpoch());
                offencePositionBound = Math.max(0L, offenceEpoch * slotsPerEpoch - 1L);
                offencePositionForGenerationCheck = offenceEpoch * slotsPerEpoch;
            } else if (Boolean.TRUE.equals(data.get("proposal"))) {
                Block b1 = parseEvidenceBeacon(data.get("beacon1"), params);
                Block b2 = parseEvidenceBeacon(data.get("beacon2"), params);
                net.bigtai.core.SlotData sd1 = slotDataOfBeacon(b1);
                if (sd1 == null) {
                    return false;
                }
                pubkey = expectedProposerPubkeyForEvidence(slashingBlock, sd1.getSlot(), store,
                        slotsPerEpoch);
                long offencePosition = Math.min(evidenceChainlength(b1), evidenceChainlength(b2));
                offencePositionBound = offencePosition >= 0 ? offencePosition
                        : Math.max(0L, chainPositionOf(slashingBlock, store));
                offencePositionForGenerationCheck = offencePosition;
            } else {
                AttestationData att1;
                AttestationData att2;
                try {
                    att1 = Json.jsonmapper().convertValue(data.get("attestation1"),
                            AttestationData.class);
                    att2 = Json.jsonmapper().convertValue(data.get("attestation2"),
                            AttestationData.class);
                } catch (Exception malformedEvidence) {
                    return false;
                }
                if (att1 == null || att2 == null || att1.getValidatorPubkey() == null) {
                    return false;
                }
                pubkey = att1.getValidatorPubkey();
                long offenceEpoch = slashingAttestationOffenceEpoch(slashingBlock, att1, att2,
                        params, store);
                if (offenceEpoch < 0) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "slashing offence position is not derivable for "
                                    + slashingBlock.getHashAsString());
                }
                offencePositionBound = Math.max(0L, offenceEpoch * slotsPerEpoch - 1L);
                offencePositionForGenerationCheck = offenceEpoch * slotsPerEpoch;
            }
            if (pubkey == null) {
                return false;
            }
            AncestryFold.BranchGeneration branchGen = branchGenerationAtOffence(pubkey,
                    offencePositionBound, evidenceAnchor, store);
            boolean branchHasHistory = branchHasLifecycleEvents(store, evidenceAnchor);
            StakeRecord stake;
            if (branchGen != null) {
                if (branchGenerationReleasedBefore(branchGen, evidenceAnchor, store)) {
                    return false;
                }
                stake = stakeRecordFromGeneration(branchGen, store);
            } else if (branchHasHistory) {
                return false;
            } else {
                stake = store.getStakeDeposit(pubkey);
            }
            if (stake == null) {
                return false;
            }
            return !offencePredatesGeneration(slashingBlock, stake,
                    offencePositionForGenerationCheck, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing branch applicability is not readable for "
                            + slashingBlock.getHashAsString(), e);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing branch applicability is not readable for "
                            + slashingBlock.getHashAsString(), e);
        }
    }

    /**
     * Consuming slashing verification on the confirming branch: a live bond
     * existed at the offence (even if it was released before this evidence),
     * reconstructed purely from ancestry. A released bond still returns true
     * here because its transition is a deterministic consumed no-op.
     */
    public static boolean slashingAppliesOnBranch(Block slashingBlock, Sha256Hash branchAnchor,
            BlockStoreInterface store) {
        if (slashingBlock == null || branchAnchor == null || store == null
                || slashingBlock.getTransactions() == null || slashingBlock.getTransactions().isEmpty()) {
            return false;
        }
        try {
            Transaction tx = slashingBlock.getTransactions().get(0);
            if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
                return false;
            }
            Map<String, Object> data;
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> parsed = Json.jsonmapper().readValue(tx.getData(), Map.class);
                data = parsed;
            } catch (Exception malformedEvidence) {
                return false;
            }
            NetworkParameters params = slashingBlock.getParams() != null
                    ? slashingBlock.getParams() : store.getParams();
            long slotsPerEpoch = Math.max(1L, params != null ? params.getSlotsPerEpoch() : 1L);
            byte[] pubkey;
            long offencePositionBound;
            if (data.get("bridgeSigning1") != null) {
                net.bigtai.core.BridgeSigningRecord record =
                        SlashingService.parseBridgeSigningRecord(data.get("bridgeSigning1"));
                if (record == null) {
                    return false;
                }
                pubkey = record.signerPubkeyBytes();
                // Same own-position anchor as applySlashing for bridge evidence.
                branchAnchor = SlashingService.slashingBlockBranchAnchor(slashingBlock, store);
                if (branchAnchor == null) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "slashing block branch anchor is unavailable for "
                                    + slashingBlock.getHashAsString());
                }
                // F3 (2026-12-26 review): the deterministic TARGET epoch is the
                // offence position; the record-supplied source epoch is not.
                long offenceEpoch = Math.max(0L, record.getEpoch());
                offencePositionBound = Math.max(0L, offenceEpoch * slotsPerEpoch - 1L);
            } else if (Boolean.TRUE.equals(data.get("proposal"))) {
                Block b1 = parseEvidenceBeacon(data.get("beacon1"), params);
                Block b2 = parseEvidenceBeacon(data.get("beacon2"), params);
                net.bigtai.core.SlotData sd1 = slotDataOfBeacon(b1);
                if (sd1 == null) {
                    return false;
                }
                pubkey = expectedProposerPubkeyForEvidence(slashingBlock, sd1.getSlot(), store, slotsPerEpoch);
                long offencePosition = Math.min(evidenceChainlength(b1), evidenceChainlength(b2));
                offencePositionBound = offencePosition >= 0 ? offencePosition
                        : Math.max(0L, chainPositionOf(slashingBlock, store));
            } else {
                AttestationData att1;
                AttestationData att2;
                try {
                    att1 = Json.jsonmapper().convertValue(data.get("attestation1"),
                            AttestationData.class);
                    att2 = Json.jsonmapper().convertValue(data.get("attestation2"),
                            AttestationData.class);
                } catch (Exception malformedEvidence) {
                    return false;
                }
                if (att1 == null || att2 == null || att1.getValidatorPubkey() == null) {
                    return false;
                }
                pubkey = att1.getValidatorPubkey();
                long offenceEpoch = slashingAttestationOffenceEpoch(slashingBlock, att1, att2,
                        params, store);
                if (offenceEpoch < 0) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "slashing offence position is not derivable for "
                                    + slashingBlock.getHashAsString());
                }
                offencePositionBound = Math.max(0L, offenceEpoch * slotsPerEpoch - 1L);
            }
            if (pubkey == null) {
                return false;
            }
            if (branchGenerationAtOffence(pubkey, offencePositionBound, branchAnchor, store) != null) {
                return true;
            }
            return !branchHasLifecycleEvents(store, branchAnchor)
                    && validatorActiveAtOffenceLegacyRow(store, branchAnchor, pubkey,
                            offencePositionBound, slotsPerEpoch);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing branch applicability is not readable", e);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing branch applicability is not readable", e);
        }
    }

    private static boolean validatorActiveAtOffenceLegacyRow(BlockStoreInterface store,
            Sha256Hash branchAnchor, byte[] pubkey, long offencePositionBound, long slotsPerEpoch) {
        try {
            long offenceEpoch = Math.max(0L, offencePositionBound / Math.max(1L, slotsPerEpoch));
            for (StakeRecord record : store.getActiveStakeDepositsOnAncestryAtPosition(
                    offenceEpoch, branchAnchor, offencePositionBound)) {
                if (record != null && record.getPubkey() != null
                        && Arrays.equals(record.getPubkey(), pubkey)) {
                    return true;
                }
            }
        } catch (UnsupportedOperationException unsupportedFixture) {
            // Minimal/mock fixture stores may not implement the ancestry reader.
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "offence ancestry active set is not readable for "
                            + Utils.HEX.encode(pubkey), e);
        }
        return false;
    }

    /** Overwrites a legacy per-pubkey ledger with the confirmed position. */
    private static void forceLedgerPosition(String service, byte[] pubkey, long position,
            Sha256Hash generation, BlockStoreInterface store) {
        if (pubkey == null || position < 0 || generation == null || store == null) {
            return;
        }
        try {
            store.savePosState(service, Utils.HEX.encode(pubkey),
                    ledgerValue(position, generation));
        } catch (Exception e) {
            // N24 (2026-12-14 review): a swallowed confirmed-ledger write let the
            // legacy fallback disagree with the branch record. Defer the batch.
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirmed ledger write failed for " + Utils.HEX.encode(pubkey), e);
        }
    }

    /** Record the branch position of a slashing block (parses the evidence key). */
    public void recordSlashConfirmation(Block slashingBlock, Block confirmingBeacon, BlockStoreInterface store) {
        recordSlashConfirmation(slashingBlock, confirmingBeacon, slashLedgerPosition(slashingBlock, store), store);
    }

    /**
     * STK-N15: record a slash at the CONFIRMING BEACON'S PARENT position, not the
     * container's own parent. Every confirmation path passes the same position
     * so the branch and legacy ledgers agree.
     */
    public void recordSlashConfirmation(Block slashingBlock, Block confirmingBeacon, long position,
            BlockStoreInterface store) {
        if (slashingBlock == null || confirmingBeacon == null || position < 0
                || slashingBlock.getTransactions().isEmpty()) {
            return;
        }
        Transaction tx = slashingBlock.getTransactions().get(0);
        if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
            byte[] pubkey = slashingEvidencePubkey(data, slashingBlock, store);
            if (pubkey != null) {
                recordSlashConfirmedAt(pubkey, position, confirmingBeacon, store);
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            log.debug("Could not record branch slash confirmation for {}: {}",
                    slashingBlock.getHashAsString(), e.getMessage());
        }
    }

    /** Record the branch position of an EXIT block. */
    public static void recordExitConfirmation(Block exitBlock, Block confirmingBeacon, BlockStoreInterface store) {
        recordExitConfirmation(exitBlock, confirmingBeacon, chainPositionOf(exitBlock, store), store);
    }

    /** STK-N15: record an exit at the CONFIRMING BEACON'S PARENT position. */
    public static void recordExitConfirmation(Block exitBlock, Block confirmingBeacon, long position,
            BlockStoreInterface store) {
        if (exitBlock == null || confirmingBeacon == null || position < 0
                || exitBlock.getTransactions().isEmpty()) {
            return;
        }
        Transaction tx = exitBlock.getTransactions().get(0);
        if (!EXIT_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
            String pubkeyHex = (String) data.get("pubkey");
            if (pubkeyHex != null) {
                byte[] pubkey = Utils.HEX.decode(pubkeyHex);
                recordExitConfirmedAt(pubkey, position, confirmingBeacon.getHash(),
                        branchGenerationForExit(pubkey, confirmingBeacon.getHash(), store), store);
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            log.debug("Could not record branch exit confirmation for {}: {}",
                    exitBlock.getHashAsString(), e.getMessage());
        }
    }

    private static void recordBranchPosition(String service, byte[] pubkey, long position,
            Sha256Hash confirmingBeaconHash, Sha256Hash generation, BlockStoreInterface store) {
        if (pubkey == null || position < 0 || confirmingBeaconHash == null || generation == null
                || store == null) {
            return;
        }
        try {
            // STK-N16/N6: scope the record to the validator GENERATION the caller
            // derived from the branch. A bare record is never written.
            store.savePosState(service, Utils.HEX.encode(pubkey) + ":" + confirmingBeaconHash.toString(),
                    ledgerValue(position, generation));
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch ledger write failed for " + Utils.HEX.encode(pubkey), e);
        }
    }

    /** STK-N16: a ledger value carries the offence position and its generation. */
    private static byte[] ledgerValue(long position, Sha256Hash generation) {
        String value = Long.toString(position) + (generation != null ? ":" + generation : "");
        return value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** The generation a ledger value was recorded against, or null for a legacy row. */
    private static Sha256Hash ledgerGeneration(byte[] value) {
        if (value == null) {
            return null;
        }
        String text = new String(value, java.nio.charset.StandardCharsets.UTF_8).trim();
        int sep = text.indexOf(':');
        if (sep < 0 || sep + 1 >= text.length()) {
            return null;
        }
        try {
            return Sha256Hash.wrap(text.substring(sep + 1));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * STK-N16/N6 (2026-12-14 review): only a record scoped to the CURRENT
     * generation applies. A bare record (no generation) must match nothing on
     * the fresh chain; writing one is no longer allowed.
     */
    private static boolean generationMatches(byte[] value, Sha256Hash currentGeneration) {
        Sha256Hash recorded = ledgerGeneration(value);
        if (recorded == null) {
            return false;
        }
        return currentGeneration != null && currentGeneration.equals(recorded);
    }

    /** Drop branch-keyed slash/exit records written by an unconfirmed beacon. */
    public static void clearBranchLedgersForBeacon(Sha256Hash beaconHash, BlockStoreInterface store) {
        if (beaconHash == null || store == null) {
            return;
        }
        refuseUnwindAtOrBelowFinalized(beaconHash, store);
        String suffix = ":" + beaconHash.toString();
        for (String service : new String[] { SLASH_LEDGER_SERVICE, EXIT_LEDGER_SERVICE }) {
            try {
                for (String key : store.getPosStateKeysByServicePrefix(service, "")) {
                    if (key.endsWith(suffix)) {
                        store.deletePosState(service, key);
                    }
                }
            } catch (UnsupportedOperationException notSupported) {
                // A store that cannot enumerate keys has no branch-key view to
                // delete here; this is a stable capability, not a read failure.
                log.debug("branch ledger delete unsupported for {}", service);
            } catch (Exception e) {
                // N24 (2026-12-14 review): a half-deleted ledger leaves this node's
                // branch view different from its peers. Defer the unwind.
                throw new net.bigtai.server.data.TransientCheckException(
                        "branch ledger delete failed for " + service, e);
            }
        }
    }

    /**
     * Drop the immutable branch-position facts anchored at an unconfirmed
     * reward beacon. Facts of surviving ancestors (and of a newly selected
     * sibling) stay untouched; replaying the surviving branch therefore yields
     * exactly the state of a node that never confirmed the orphaned beacon.
     */
    public static void clearBranchEffectFactsForBeacon(Sha256Hash beaconHash, BlockStoreInterface store) {
        if (beaconHash == null || store == null) {
            return;
        }
        refuseUnwindAtOrBelowFinalized(beaconHash, store);
        String beaconHex = Utils.HEX.encode(beaconHash.getBytes());
        try {
            store.deletePosState(BranchFacts.SERVICE, BranchFacts.key(beaconHash));
        } catch (UnsupportedOperationException ignore) {
            // minimal fixture store
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch beacon fact could not be cleared for " + beaconHash, e);
        }
        net.bigtai.server.service.base.ReferenceVerdicts.clearOutcomesForBeacon(store, beaconHash);
        net.bigtai.server.service.BridgeLightClientCommitments
                .clearConfirmedReferences(beaconHash, store);
        try {
            AncestryCheckpointIndex.clearForBeacon(store, beaconHash);
        } catch (UnsupportedOperationException ignore) {
            // minimal fixture store
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "checkpoint index could not be cleared for " + beaconHash, e);
        }
        try {
            for (String service : new String[] { WITHDRAW_SERVICE, SLASH_OUTCOME_SERVICE,
                    SLASH_PROGRESS_SERVICE }) {
                String prefix = service.equals(WITHDRAW_SERVICE) ? null : beaconHex + "|";
                Map<String, byte[]> rows = store.getPosStateByServicePrefix(service,
                        prefix == null ? "" : prefix);
                if (rows == null) {
                    continue;
                }
                for (String key : rows.keySet()) {
                    if (key == null) {
                        continue;
                    }
                    boolean remove;
                    if (service.equals(WITHDRAW_SERVICE)) {
                        remove = key.startsWith("relb_" + beaconHex + "_")
                                || key.startsWith("wrel_" + beaconHex + "_")
                                || key.endsWith(":" + beaconHex);
                    } else {
                        remove = key.startsWith(prefix);
                    }
                    if (remove) {
                        store.deletePosState(service, key);
                    }
                }
            }
            // Applied evidence markers anchored to this confirming beacon.
            String evidencePrefix = EVIDENCE_APPLIED_PREFIX + "b_" + beaconHex + "_";
            Map<String, byte[]> evidenceRows = store.getPosStateByServicePrefix(
                    SLASH_EVIDENCE_SERVICE, evidencePrefix);
            if (evidenceRows != null) {
                for (String key : evidenceRows.keySet()) {
                    if (key != null && key.startsWith(evidencePrefix)) {
                        store.deletePosState(SLASH_EVIDENCE_SERVICE, key);
                    }
                }
            }
        } catch (UnsupportedOperationException ignore) {
            // minimal fixture store
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch effect facts could not be cleared for " + beaconHash, e);
        }
    }

    /** True when this validator was slashed on the branch rooted at the anchor. */
    public static boolean isSlashedOnAncestry(byte[] pubkey, Sha256Hash anchorHash, long anchorChainlength,
            BlockStoreInterface store) {
        return isSlashedOnAncestry(pubkey, currentGeneration(pubkey, store), anchorHash, anchorChainlength, store);
    }

    /**
     * N2 (2026-12-14 review): the branch-derived variant. {@code generation} is
     * the candidate's own STAKE block (the earliest bond of the deposit this
     * branch sees), never this node's current row.
     */
    public static boolean isSlashedOnAncestry(byte[] pubkey, Sha256Hash generation, Sha256Hash anchorHash,
            long anchorChainlength, BlockStoreInterface store) {
        return ledgerHasPositionOnAncestry(SLASH_LEDGER_SERVICE, pubkey, generation, anchorHash,
                anchorChainlength, store, () -> isSlashedAsOf(pubkey, anchorChainlength, store));
    }

    /**
     * STK-N22 (2026-12-13 review): the latest slash position for {@code pubkey}
     * that was CONFIRMED on {@code anchorHash}'s ancestry at or below
     * {@code maxChainlength}. Returns {@code -1} when the branch has none. The
     * legacy per-pubkey row is only used when no branch record exists at all.
     */
    public static long slashChainlengthOnAncestry(byte[] pubkey, Sha256Hash anchorHash,
            long maxChainlength, BlockStoreInterface store) {
        return slashChainlengthOnAncestry(pubkey, currentGeneration(pubkey, store), anchorHash,
                maxChainlength, store);
    }

    public static long slashChainlengthOnAncestry(byte[] pubkey, Sha256Hash generation, Sha256Hash anchorHash,
            long maxChainlength, BlockStoreInterface store) {
        if (pubkey == null || anchorHash == null || store == null) {
            return -1L;
        }
        try {
            String prefix = Utils.HEX.encode(pubkey) + ":";
            boolean sawBranchRecord = false;
            long best = -1L;
            for (Map.Entry<String, byte[]> e : store.getPosStateByServicePrefix(
                    SLASH_LEDGER_SERVICE, prefix).entrySet()) {
                sawBranchRecord = true;
                if (!generationMatches(e.getValue(), generation)) {
                    continue; // STK-N16/N6: another generation's offence
                }
                long position = parsePosition(e.getValue());
                if (position < 0 || (maxChainlength >= 0 && position > maxChainlength)) {
                    continue;
                }
                String beaconHex = e.getKey().substring(prefix.length());
                Sha256Hash confirmingBeacon;
                try {
                    confirmingBeacon = Sha256Hash.wrap(beaconHex);
                } catch (Exception ignore) {
                    continue;
                }
                if (blockOnAncestry(confirmingBeacon, anchorHash, store)) {
                    best = Math.max(best, position);
                }
            }
            if (sawBranchRecord) {
                return best;
            }
            long legacy = slashChainlengthOf(pubkey, store);
            return legacy >= 0 && (maxChainlength < 0 || legacy <= maxChainlength) ? legacy : -1L;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash ancestry ledger is not derivable", e);
        }
    }

    /** True when this validator had exited on the branch rooted at the anchor. */
    public static boolean isExitedOnAncestry(byte[] pubkey, Sha256Hash anchorHash, long anchorChainlength,
            BlockStoreInterface store) {
        return isExitedOnAncestry(pubkey, currentGeneration(pubkey, store), anchorHash, anchorChainlength, store);
    }

    public static boolean isExitedOnAncestry(byte[] pubkey, Sha256Hash generation, Sha256Hash anchorHash,
            long anchorChainlength, BlockStoreInterface store) {
        return ledgerHasPositionOnAncestry(EXIT_LEDGER_SERVICE, pubkey, generation, anchorHash,
                anchorChainlength, store, () -> isExitedAsOf(pubkey, anchorChainlength, store));
    }

    private static boolean ledgerHasPositionOnAncestry(String service, byte[] pubkey, Sha256Hash generation,
            Sha256Hash anchorHash, long anchorChainlength, BlockStoreInterface store,
            java.util.function.BooleanSupplier legacy) {
        if (pubkey == null || anchorHash == null || store == null) {
            return false;
        }
        try {
            String prefix = Utils.HEX.encode(pubkey) + ":";
            boolean sawBranchRecord = false;
            for (Map.Entry<String, byte[]> e : store.getPosStateByServicePrefix(service, prefix).entrySet()) {
                sawBranchRecord = true;
                if (!generationMatches(e.getValue(), generation)) {
                    continue; // STK-N16/N6: another generation's record
                }
                long position = parsePosition(e.getValue());
                if (position < 0 || (anchorChainlength >= 0 && position > anchorChainlength)) {
                    continue;
                }
                String beaconHex = e.getKey().substring(prefix.length());
                Sha256Hash confirmingBeacon;
                try {
                    confirmingBeacon = Sha256Hash.wrap(beaconHex);
                } catch (Exception ignore) {
                    continue;
                }
                if (blockOnAncestry(confirmingBeacon, anchorHash, store)) {
                    return true;
                }
            }
            if (!sawBranchRecord && legacy.getAsBoolean()) {
                return true;
            }
            // Validation of a candidate child whose parent beacon is still
            // unconfirmed: the parent's accepted EXIT/SLASHING reference has
            // no confirmation-applied posexit/posslash ledger row on this
            // node yet. Derive the same branch lifecycle from the
            // validation-mode ancestry facts so both nodes exclude the same
            // validator. Confirmation keeps the durable ledger only.
            if (net.bigtai.server.service.base.ReferenceVerdicts.isValidationStore(store)) {
                AncestryFold.Derived derived = validationBranchLifecycle(store, anchorHash,
                        anchorChainlength);
                if (derived != null) {
                    Sha256Hash branchGeneration = branchGenerationFor(derived, pubkey, generation);
                    return SLASH_LEDGER_SERVICE.equals(service)
                            ? derived.isSlashedOnBranch(pubkey, branchGeneration, anchorChainlength)
                            : derived.isExitedOnBranch(pubkey, branchGeneration, anchorChainlength);
                }
            }
            return false;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash/exit ancestry ledger is not derivable", e);
        }
    }

    private static Sha256Hash branchGenerationFor(AncestryFold.Derived derived, byte[] pubkey,
            Sha256Hash fallback) {
        if (derived == null || pubkey == null) {
            return fallback;
        }
        String pubHex = Utils.HEX.encode(pubkey);
        Sha256Hash latest = null;
        for (AncestryFold.BranchGeneration g : derived.generations()) {
            if (g != null && pubHex.equals(g.pubkeyHex()) && g.originStakeBlock() != null) {
                latest = g.originStakeBlock();
            }
        }
        return latest != null ? latest : fallback;
    }

    /**
     * Branch lifecycle for validation-mode readers when the anchor beacon has
     * not been confirmed locally yet. Returns null when the anchor is confirmed
     * (the durable confirmation ledgers are then authoritative).
     */
    private static AncestryFold.Derived validationBranchLifecycle(BlockStoreInterface store,
            Sha256Hash anchorHash, long positionBound) throws Exception {
        if (store == null || anchorHash == null) {
            return null;
        }
        Block anchor = store.get(anchorHash);
        if (anchor == null || anchor.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
            return null;
        }
        boolean confirmed;
        try {
            confirmed = CanonicalConfirmation.isConfirmed(anchorHash, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "validation anchor confirmation is not readable at " + anchorHash, e);
        }
        if (confirmed) {
            return null;
        }
        NetworkParameters params;
        try {
            params = store.getParams();
        } catch (UnsupportedOperationException unsupported) {
            // Minimal fixture stores have no chain configuration/lifecycle.
            return null;
        }
        AncestryFold fold = AncestryFold.walk(anchorHash, positionBound, store, params);
        return fold.derive(store);
    }

    public static byte[] expectedProposerPubkey(long slot, BlockStoreInterface store, long slotsPerEpoch)
            throws Exception {
        Block[] confirmedTip = new Block[1];
        java.util.function.Supplier<Block> tip = () -> {
            if (confirmedTip[0] == null) {
                confirmedTip[0] = confirmedTipBlock(store);
            }
            return confirmedTip[0];
        };
        List<StakeRecord> validators = SlotService.selectionValidators(slot, tip, store, slotsPerEpoch);
        if (validators.isEmpty()) {
            return null;
        }
        // C2: slashing evidence must name the proposer the SAME election names.
        // The boundary epoch of `slot` is in the past, so walking back from the
        // current confirmed tip reaches the same boundary every node holds.
        byte[] mix = net.bigtai.server.service.RandaoService.seedForAncestry(tip.get(), slot,
                slotsPerEpoch, store);
        long idx = SlotService.selectProposerForSlot(slot, validators, mix);
        if (idx < 0 || idx >= validators.size()) {
            return null;
        }
        return validators.get((int) idx).getPubkey();
    }

    /**
     * C9 (SLASHING half): the proposer a proposal-equivocation proof must name,
     * evaluated from the chain's SNAPSHOT for the evidence slot.
     *
     * <p>
     * Legacy {@link #expectedProposerPubkey} falls back to the node's LIVE
     * validator set when the epoch snapshot is missing, so the same proof can be
     * valid on one node and invalid on another — and becomes invalid as the node
     * replays. Under the state-transition gate the snapshot is required: a
     * missing snapshot means the evidence cannot be authenticated yet, which is
     * a retryable "not yet", never a different verdict.
     */
    public static byte[] expectedProposerPubkeyForEvidence(Block container, long slot, BlockStoreInterface store,
            long slotsPerEpoch) {
        // The snapshot is required unconditionally: the state-transition model
        // applies at every epoch, so there is no legacy live-set fallback left.
        long epoch = slotsPerEpoch > 0 ? slot / slotsPerEpoch : -1;
        try {
            List<StakeRecord> validators = evidenceSnapshot(container, epoch, slot, store, slotsPerEpoch);
            if (validators == null || validators.isEmpty()) {
                return null; // fail closed: no snapshot, no authentication
            }
            // H-5 (phase-2 review): the seed must come from the block that
            // CARRIES the evidence (its own ancestry), not this node's current
            // confirmed tip. A tip-derived seed made the authenticated proposer
            // depend on local sync/reorg progress, so two nodes could accept
            // different (or reject each other's) evidence for the same offence.
            //
            // A SLASHING/STAKE container is not a beacon and carries no slot:
            // its own hash is mutable while the evidence transaction is being
            // added. Resolve the seed from its chain parent in that case, so
            // the seed names the container's chain position, not its bytes.
            net.bigtai.core.Block seedAnchor = container;
            if (seedAnchor != null && !hasSlotData(seedAnchor)) {
                Block parent = null;
                try {
                    parent = seedAnchor.getPrevBlockHash() != null
                            ? store.get(seedAnchor.getPrevBlockHash()) : null;
                } catch (Exception e) {
                    // H1 (2026-12-09 review): a failed parent read must defer, not
                    // authenticate against a seed this node cannot derive.
                    throw new net.bigtai.server.data.TransientCheckException(
                            "evidence container parent read failed", e);
                }
                if (parent != null) {
                    seedAnchor = parent;
                }
            }
            if (seedAnchor == null) {
                // M8: no container ancestry = no chain seed. The old code fell
                // back to this node's confirmed tip and then to the local
                // randao/fseed, so two nodes at different finality could accept
                // different proposers for the same evidence.
                return null;
            }
            // M8/H11: use the SAME ancestry election seed as the beacon path —
            // the commit–reveal epoch mix, or the chain boundary hash when the
            // ancestry carries no commit/reveal set. A walk that cannot reach
            // the boundary has no chain seed: fail closed instead of selecting a
            // proposer from the node-local randao/fseed.
            byte[] mix = net.bigtai.server.service.RandaoService
                    .electionSeedForAncestry(seedAnchor, slot, slotsPerEpoch, store);
            if (mix == null) {
                // C1: an unavailable ancestry seed is missing chain state, not
                // a different (node-local) proposer. Defer instead of returning
                // a verdict that depends on this node's view.
                throw new net.bigtai.server.data.TransientCheckException(
                        "slashing-evidence chain seed is not derivable from the container ancestry");
            }
            long idx = SlotService.selectProposerForSlot(slot, validators, mix);
            if (idx < 0 || idx >= validators.size()) {
                return null;
            }
            return validators.get((int) idx).getPubkey();
        } catch (net.bigtai.server.data.TransientCheckException e) {
            // VAL-5 (review 2026-12-05): a read failure must defer the evidence,
            // not authenticate against a different proposer than a peer.
            throw e;
        } catch (Exception e) {
            if (e instanceof net.bigtai.exception.BlockStoreException) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "slashing-evidence proposer is not derivable", e);
            }
            return null;
        }
    }

    /**
     * True when the evidence slot's selection snapshot is present. Under gate B a
     * missing snapshot means "cannot authenticate YET" — the caller must defer,
     * not reject, or a node that has not frozen the snapshot (or pruned it)
     * permanently disagrees with one that has.
     */
    public static boolean hasEvidenceSnapshot(Block container, long slot, BlockStoreInterface store,
            long slotsPerEpoch) {
        long epoch = slotsPerEpoch > 0 ? slot / slotsPerEpoch : -1;
        List<StakeRecord> validators = evidenceSnapshot(container, epoch, slot, store, slotsPerEpoch);
        return validators != null && !validators.isEmpty();
    }

    /**
     * The snapshot the evidence proposer must be derived from: the SAME
     * boundary-keyed row the election read path uses. Reading the shared
     * {@code validators_<epoch>} row directly made slashing evidence depend on a
     * row that a reorg unwind deliberately leaves untouched; a node that saw the
     * losing sibling first could therefore authenticate a different proposer
     * than one that never saw it (second-review K6 residual).
     */
    private static List<StakeRecord> evidenceSnapshot(Block container, long epoch, long slot,
            BlockStoreInterface store, long slotsPerEpoch) {
        // C4 (2026-12-09 review): a SLASHING/STAKE container carries no SlotData.
        // Passing it to boundaryHashForSnapshot made the walk treat the container
        // itself as the boundary (its slot epoch is unknowable), so
        // chainDomainBoundary failed and the evidence fell back to the shared
        // validators_<E-2> row — which a reorg unwind deliberately leaves stale.
        // Resolve the boundary from the container's chain parent instead.
        Block anchor = evidenceSnapshotAnchor(container, store);
        if (anchor == null) {
            // C1: an evidence container whose ancestry cannot be positioned has
            // no chain fact to authenticate against. Never read the node-local
            // shared validators_<epoch> row: a reorg unwind leaves it stale, so
            // two nodes would name different proposers for the same offence.
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing-evidence ancestry anchor is unavailable");
        }
        Sha256Hash boundary;
        try {
            boundary = net.bigtai.server.service.RandaoService
                    .boundaryHashForSnapshot(anchor, slot, slotsPerEpoch, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "evidence boundary snapshot is not readable", e);
        }
        if (boundary == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing-evidence chain boundary is unavailable for slot " + slot);
        }
        boolean chainDomain;
        try {
            chainDomain = SlotService.chainDomainBoundary(boundary, store, slotsPerEpoch);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing-evidence chain boundary position is not readable", e);
        }
        if (!chainDomain) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing-evidence chain boundary has no chain-domain position for slot " + slot);
        }
        try {
            List<StakeRecord> keyed = SlotService.getBoundaryValidatorSnapshot(epoch - 2, boundary, store,
                    slotsPerEpoch);
            // N3 (2026-11-30 review): an empty/absent boundary set is a chain
            // fact, not a reason to read the shared validators_<epoch> row.
            return keyed != null ? keyed : new java.util.ArrayList<>();
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "evidence boundary snapshot is not readable", e);
        }
    }

    /**
     * C4: the ancestry anchor for evidence. A beacon carries its own SlotData;
     * a SLASHING/STAKE/EXIT container must use its chain parent, whose SlotData
     * names the branch position (the container itself has no slot).
     */
    private static Block evidenceSnapshotAnchor(Block container, BlockStoreInterface store) {
        if (container == null) {
            return null;
        }
        if (hasSlotData(container)) {
            return container;
        }
        try {
            return container.getPrevBlockHash() != null ? store.get(container.getPrevBlockHash()) : null;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof net.bigtai.exception.BlockStoreException) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "evidence container parent is not readable", e);
            }
            return null;
        }
    }

    /** True when the block carries (and can be keyed by) a signed SlotData. */
    private static boolean hasSlotData(Block block) {
        try {
            return net.bigtai.core.SlotDataCodec.of(block) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static byte[] sha256(byte[] in) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(in);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ---- C5: one offence, one identity, one mint -------------------------

    /** pos_state service holding the evidence→container ledger (C5). */
    public static final String SLASH_EVIDENCE_SERVICE = "posslash_ev";
    /** Applied container per evidence hash. */
    private static final String EVIDENCE_APPLIED_PREFIX = "a_";
    /** Candidate containers per evidence hash (for promotion after a revert). */
    private static final String EVIDENCE_CANDIDATE_PREFIX = "c_";
    /** Candidate containers per VALIDATOR (promotion across different evidence). */
    private static final String EVIDENCE_VALIDATOR_PREFIX = "v_";

    /**
     * Deterministic, order-independent identity of ONE slashing offence.
     *
     * <p>
     * A slashing block is just a container. Two honest nodes that receive two
     * containers of the same evidence in opposite orders must agree on which one
     * applied and on the mint it produced. The identity is therefore
     * {@code H(kind, sort(pair) , reporter)} over the canonical signed content
     * plus the signature bytes, never the container's block hash and never the
     * order the pair was written in.
     *
     * <p>
     * The reporter is part of the identity on purpose: a container cannot
     * re-point the payout of an existing offence by carrying a different
     * {@code reporter} field, because doing so names a different evidence hash
     * and is refused once the first evidence for that validator has applied.
     */
    public static Sha256Hash evidenceHash(AttestationData a1, AttestationData a2, String reporterHex) {
        if (a1 == null || a2 == null) {
            return null;
        }
        return pairEvidenceHash("attestation", a1.getMessageHash(), a1.getSignature(),
                a2.getMessageHash(), a2.getSignature(), reporterHex);
    }

    /** Proposal-equivocation variant of {@link #evidenceHash(AttestationData, AttestationData, String)}. */
    public static Sha256Hash evidenceHash(Block b1, Block b2, String reporterHex) {
        net.bigtai.core.SlotData sd1 = slotDataOfBeacon(b1);
        net.bigtai.core.SlotData sd2 = slotDataOfBeacon(b2);
        if (sd1 == null || sd2 == null) {
            return null;
        }
        try {
            return pairEvidenceHash("proposal",
                    net.bigtai.core.BeaconCommitment.compute(b1, sd1), sd1.getProposerSignature(),
                    net.bigtai.core.BeaconCommitment.compute(b2, sd2), sd2.getProposerSignature(), reporterHex);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Sha256Hash pairEvidenceHash(String kind, Sha256Hash m1, byte[] s1, Sha256Hash m2, byte[] s2,
            String reporterHex) {
        if (m1 == null || m2 == null) {
            return null;
        }
        byte[] e1 = concat(m1.getBytes(), s1 == null ? new byte[0] : s1);
        byte[] e2 = concat(m2.getBytes(), s2 == null ? new byte[0] : s2);
        // Order-independent: sort the two signed members by unsigned bytes.
        byte[] first = compareUnsigned(e1, e2) <= 0 ? e1 : e2;
        byte[] second = first == e1 ? e2 : e1;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(out)) {
            dos.write(kind.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            dos.writeInt(first.length);
            dos.write(first);
            dos.writeInt(second.length);
            dos.write(second);
            String reporter = reporterHex == null ? "" : reporterHex.toLowerCase(java.util.Locale.ROOT);
            dos.write(reporter.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return Sha256Hash.of(out.toByteArray());
    }

    private static int compareUnsigned(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int cmp = Integer.compare(a[i] & 0xff, b[i] & 0xff);
            if (cmp != 0) {
                return cmp;
            }
        }
        return Integer.compare(a.length, b.length);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /**
     * The evidence identity carried by a slashing block's proof transaction, or
     * null when the payload is not a well-formed proof.
     *
     * <p>Proposal equivocation is identified by the two signed BEACON
     * commitments (C-9), so the proof carries the two full beacons and this
     * method needs the network parameters to deserialize them.
     */
    public static Sha256Hash evidenceHashOf(Map<String, Object> data, NetworkParameters params) {
        if (data == null) {
            return null;
        }
        String reporterHex = data.get("reporter") instanceof String ? (String) data.get("reporter") : null;
        try {
            if (data.get("bridgeSigning1") != null) {
                net.bigtai.core.BridgeSigningRecord r1 =
                        SlashingService.parseBridgeSigningRecord(data.get("bridgeSigning1"));
                if (r1 == null || r1.digest() == null) {
                    return null;
                }
                if (data.get("bridgeSigning2") != null) {
                    net.bigtai.core.BridgeSigningRecord r2 =
                            SlashingService.parseBridgeSigningRecord(data.get("bridgeSigning2"));
                    if (r2 == null || r2.digest() == null) {
                        return null;
                    }
                    return pairEvidenceHash("bridge-sidecar", r1.digest(),
                            r1.signatureBytes(), r2.digest(), r2.signatureBytes(), reporterHex);
                }
                // R5 review fix: finalizedEpoch is untrusted evidence input and
                // is ignored by consensus (finality comes from the branch).
                // Keeping it out of the identity prevents replayed markers for
                // the same record with different claimed epochs.
                return singleEvidenceHash("bridge-finality", r1.digest(),
                        r1.signatureBytes(), reporterHex);
            }
            if (Boolean.TRUE.equals(data.get("proposal"))) {
                Block b1 = parseEvidenceBeacon(data.get("beacon1"), params);
                Block b2 = parseEvidenceBeacon(data.get("beacon2"), params);
                return evidenceHash(b1, b2, reporterHex);
            }
            AttestationData a1 = Json.jsonmapper().convertValue(data.get("attestation1"), AttestationData.class);
            AttestationData a2 = Json.jsonmapper().convertValue(data.get("attestation2"), AttestationData.class);
            return evidenceHash(a1, a2, reporterHex);
        } catch (Exception e) {
            return null;
        }
    }

    private static long parseEvidenceLong(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException invalid) {
                return -1L;
            }
        }
        return -1L;
    }

    private static Sha256Hash singleEvidenceHash(String kind, Sha256Hash digest, byte[] signature,
            String reporterHex) {
        if (digest == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(out)) {
            dos.write(kind.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            dos.write(digest.getBytes());
            byte[] sig = signature == null ? new byte[0] : signature;
            dos.writeInt(sig.length);
            dos.write(sig);
            String reporter = reporterHex == null ? "" : reporterHex.toLowerCase(java.util.Locale.ROOT);
            dos.write(reporter.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return Sha256Hash.of(out.toByteArray());
    }

    /** Hex encoding of a beacon carried inside proposal-equivocation evidence. */
    public static String evidenceBeaconHex(Block beacon) {
        return Utils.HEX.encode(beacon.unsafeBitcoinSerialize());
    }

    /** Decodes a beacon carried inside proposal-equivocation evidence, or null. */
    public static Block parseEvidenceBeacon(Object hex, NetworkParameters params) {
        if (!(hex instanceof String) || params == null) {
            return null;
        }
        try {
            return params.getDefaultSerializer().makeBlock(Utils.HEX.decode((String) hex));
        } catch (Exception e) {
            return null;
        }
    }

    /** The evidence identity of a slashing block, or null when it cannot be determined. */
    public static Sha256Hash evidenceHashOfBlock(Block block, BlockStoreInterface store) {
        if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_SLASHING
                || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return null;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return null;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
            return evidenceHashOf(data, block.getParams());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * SX-6 (2026-12-17 review): true when this offence has already applied to
     * the chain. The apply path writes a durable applied marker, so a duplicate
     * submission after a restart can be refused BEFORE it creates another
     * slashing block. A container that has not applied yet is not blocked (a
     * failed proposal must stay retryable).
     */
    public static boolean isEvidenceApplied(Sha256Hash evidence, BlockStoreInterface store) {
        if (evidence == null || store == null) {
            return false;
        }
        try {
            String evidenceHex = Utils.HEX.encode(evidence.getBytes());
            byte[] container = store.getPosState(SLASH_EVIDENCE_SERVICE,
                    EVIDENCE_APPLIED_PREFIX + evidenceHex);
            if (container == null || container.length == 0) {
                // Branch-scoped markers: a confirmed container on any branch
                // still proves this offence was consumed; a rejected copy only
                // carries its branch outcome and never blocks proposal here.
                try {
                    Map<String, byte[]> rows = store.getPosStateByServicePrefix(
                            SLASH_EVIDENCE_SERVICE, EVIDENCE_APPLIED_PREFIX + "b_");
                    if (rows != null) {
                        for (Map.Entry<String, byte[]> row : rows.entrySet()) {
                            if (row.getKey() != null && row.getKey().endsWith("_" + evidenceHex)
                                    && row.getValue() != null && row.getValue().length > 0) {
                                container = row.getValue();
                                break;
                            }
                        }
                    }
                } catch (Exception ignore) {
                    container = null;
                }
            }
            if (container == null || container.length == 0) {
                return false;
            }
            // S2 (2026-12-17 review): the marker names the container that
            // applied it. Trust it only while that container is STILL CONFIRMED;
            // a reorg that unconfirms it (or a revert that failed and left a
            // stale marker) must not block re-proposal on the winning branch.
            return CanonicalConfirmation.isBlockConfirmedOnCanonicalBranch(
                    Sha256Hash.wrap(container), store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // An unreadable marker is not proof of a duplicate; let the
            // proposer try (the apply path is idempotent anyway).
            return false;
        }
    }

    /** Extracts the SlotData carried by a beacon, or null. */
    public static net.bigtai.core.SlotData slotDataOfBeacon(Block block) {
        if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_BEACON
                || block.getTransactions() == null) {
            return null;
        }
        for (Transaction tx : block.getTransactions()) {
            if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                try {
                    return net.bigtai.core.SlotDataCodec.decode(tx);
                } catch (Exception e) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Proposal equivocation (slashable, like Ethereum's proposer slashing): two
     * DIFFERENT signed beacons for the SAME slot, both authentic under the
     * elected proposer's key. The signature covers the whole-beacon commitment
     * (C-9), so the evidence carries the two full beacons and cannot be framed
     * onto an honest key.
     */
    public static boolean isProposalEquivocation(Block b1, Block b2, byte[] proposerPubkey) {
        if (b1 == null || b2 == null || proposerPubkey == null) {
            return false;
        }
        net.bigtai.core.SlotData sd1 = slotDataOfBeacon(b1);
        net.bigtai.core.SlotData sd2 = slotDataOfBeacon(b2);
        if (sd1 == null || sd2 == null) {
            return false;
        }
        if (sd1.getSlot() != sd2.getSlot()) {
            return false;
        }
        if (sd1.getProposerSignature() == null || sd2.getProposerSignature() == null) {
            return false;
        }
        Sha256Hash c1;
        Sha256Hash c2;
        try {
            c1 = net.bigtai.core.BeaconCommitment.compute(b1, sd1);
            c2 = net.bigtai.core.BeaconCommitment.compute(b2, sd2);
        } catch (RuntimeException e) {
            return false;
        }
        if (c1.equals(c2)) {
            return false; // identical proposal — not an equivocation
        }
        return PQScriptUtils.verifyPQ(proposerPubkey, sd1.getProposerSignature(), c1)
                && PQScriptUtils.verifyPQ(proposerPubkey, sd2.getProposerSignature(), c2);
    }

    /**
     * Records a beacon sighting for its slot (at ingest) and, when a DIFFERENT
     * beacon was already sighted for the same slot, submits proposal-equivocation
     * evidence as a consensus slashing block. Sightings are evidence, not chain
     * state — they are never unrecorded by reorgs. Only sightings AUTHENTICATED
     * under the elected proposer's key are recorded (a forged-signature beacon
     * can neither pollute the registry nor trigger slash attempts), and the
     * registry is capped per slot (two sightings already prove an equivocation).
     */
    private static final int MAX_SLOT_SIGHTINGS = 4;

    public void checkSlotSightingForEquivocation(Block block, BlockStoreInterface store) {
        try {
            net.bigtai.core.SlotData sd = slotDataOfBeacon(block);
            if (sd == null || sd.getProposerSignature() == null) {
                return;
            }
            byte[] proposer = expectedProposerPubkey(sd.getSlot(), store, networkParameters.getSlotsPerEpoch());
            if (proposer == null
                    || !PQScriptUtils.verifyPQ(proposer, sd.getProposerSignature(),
                            net.bigtai.core.BeaconCommitment.compute(block, sd))) {
                return; // not signed by the elected proposer — ignore
            }
            String key = "slotsight_" + sd.getSlot();
            byte[] existing = store.getPosState("pos", key);
            String hashes = existing != null ? new String(existing, java.nio.charset.StandardCharsets.UTF_8) : "";
            String self = block.getHashAsString();
            boolean known = false;
            int count = 0;
            for (String h : hashes.split(",")) {
                if (h.isEmpty()) {
                    continue;
                }
                count++;
                if (h.equals(self)) {
                    known = true;
                    continue;
                }
                Block prior = store.get(Sha256Hash.wrap(Utils.HEX.decode(h)));
                net.bigtai.core.SlotData priorSd = slotDataOfBeacon(prior);
                if (priorSd != null) {
                    submitProposalSlashing(prior, block, store);
                }
            }
            if (!known && count < MAX_SLOT_SIGHTINGS) {
                String updated = hashes.isEmpty() ? self : hashes + "," + self;
                store.savePosState("pos", key, updated.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            log.debug("slot sighting check failed for {}: {}", block.getHashAsString(), e.getMessage());
        }
    }

    /**
     * Proposes a PROPOSAL-equivocation slashing as a consensus BLOCKTYPE_SLASHING
     * block carrying the two conflicting signed beacons. Verified locally first
     * (no evidence spam), then validated/applied by every node (see
     * applySlashingBlock).
     */
    public void submitProposalSlashing(Block b1, Block b2,
            BlockStoreInterface store) throws Exception {
        net.bigtai.core.SlotData sd1 = slotDataOfBeacon(b1);
        net.bigtai.core.SlotData sd2 = slotDataOfBeacon(b2);
        if (sd1 == null || sd2 == null || sd1.getSlot() != sd2.getSlot()) {
            return;
        }
        byte[] proposer = expectedProposerPubkey(sd1.getSlot(), store, networkParameters.getSlotsPerEpoch());
        if (proposer == null || !isProposalEquivocation(b1, b2, proposer)) {
            return;
        }
        StakeRecord stake = store.getStakeDeposit(proposer);
        if (stake == null || stake.isSlashed()) {
            return; // nothing to slash / already slashed
        }
        Map<String, Object> data = new HashMap<>();
        data.put("proposal", Boolean.TRUE);
        data.put("beacon1", evidenceBeaconHex(b1));
        data.put("beacon2", evidenceBeaconHex(b2));
        byte[] reporter = localReporterPubkey();
        if (reporter != null) {
            data.put("reporter", Utils.HEX.encode(reporter));
        }
        byte[] payload = Json.jsonmapper().writeValueAsBytes(data);
        // S2 (2026-12-17 review): the proposal path needs the same duplicate
        // guard as the attestation path.
        Sha256Hash evidence = evidenceHashOf(data, networkParameters);
        if (isEvidenceApplied(evidence, store)) {
            log.info("Proposal-equivocation evidence already applied; not proposing a duplicate");
            return;
        }

        TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
        Block head = store.get(maxConfirmedReward.getBlockHash());
        Block b = Block.createBlock(networkParameters, head, head);
        b.setBlockType(BlockType.BLOCKTYPE_SLASHING);

        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(SLASHING_DATA_CLASS);
        tx.setData(payload);
        b.addTransaction(tx);

        blockSaveService.saveBlock(b, store);
        log.info("Proposal-equivocation slashing block proposed for slot {}: {}",
                sd1.getSlot(), b.getHashAsString());
    }

    /**
     * Proposes a slashing as a consensus BLOCKTYPE_SLASHING block carrying the
     * two conflicting attestations. The actual slash + confiscation is applied
     * by every node when the block is validated/saved (see applySlashingBlock),
     * so nodes never diverge by slashing on locally-observed attestations.
     */
    public void submitSlashing(AttestationData att1, AttestationData att2, BlockStoreInterface store)
            throws Exception {
        if (att1 == null || att2 == null || !Arrays.equals(att1.getValidatorPubkey(), att2.getValidatorPubkey())) {
            return;
        }
        byte[] slashingPayload = buildSlashingData(att1, att2);
        // SX-6: refuse an already-applied offence before reading the tip or
        // creating another block. Unlike an in-memory "handled" set, this
        // survives a restart.
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.jsonmapper().readValue(slashingPayload, Map.class);
            Sha256Hash evidence = evidenceHashOf(data, networkParameters);
            if (isEvidenceApplied(evidence, store)) {
                log.info("SLASHING evidence {} already applied; not proposing a duplicate",
                        evidence == null ? "?" : evidence);
                return;
            }
        } catch (Exception e) {
            // Payload construction is deterministic; a read failure here is not
            // proof of a duplicate. Continue and let the apply path dedupe.
            log.debug("Could not check the slashing evidence marker", e);
        }

        TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
        Block head = store.get(maxConfirmedReward.getBlockHash());
        Block b = Block.createBlock(networkParameters, head, head);
        b.setBlockType(BlockType.BLOCKTYPE_SLASHING);

        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(SLASHING_DATA_CLASS);
        tx.setData(slashingPayload);
        b.addTransaction(tx);

        blockSaveService.saveBlock(b, store);
        log.info("Slashing block proposed for pubkey={}: {}",
                Utils.HEX.encode(att1.getValidatorPubkey()), b.getHashAsString());
    }

    /**
     * F5: propose a BLOCKTYPE_SLASHING block carrying bridge sidecar evidence
     * ({@code bridgeSigning1} + either conflicting {@code bridgeSigning2} or
     * {@code finalizedEpoch}). The endpoint path pre-verifies the evidence;
     * this method re-checks the signatures/predicate so a direct caller cannot
     * propose a malformed proof, and reuses the applied-evidence marker.
     */
    public void submitBridgeSlashing(Map<String, Object> evidence, BlockStoreInterface store)
            throws Exception {
        if (evidence == null || evidence.get("bridgeSigning1") == null) {
            return;
        }
        net.bigtai.core.BridgeSigningRecord record1 =
                SlashingService.parseBridgeSigningRecord(evidence.get("bridgeSigning1"));
        if (record1 == null) {
            return;
        }
        boolean slashable;
        if (evidence.get("bridgeSigning2") != null) {
            net.bigtai.core.BridgeSigningRecord record2 =
                    SlashingService.parseBridgeSigningRecord(evidence.get("bridgeSigning2"));
            slashable = SlashingService.isSlashableBridgeSidecar(record1, record2, store,
                    networkParameters);
        } else {
            net.bigtai.server.service.CasperService.ChainFinalityAnchor branchFinality =
                    SlashingService.finalizedAnchorAtLocalTip(store, networkParameters);
            slashable = SlashingService.contradictsFinalizedCheckpoint(record1,
                    branchFinality, store, networkParameters);
        }
        if (!slashable) {
            return;
        }
        Map<String, Object> data = new HashMap<>();
        data.put("bridgeSigning1", evidence.get("bridgeSigning1"));
        if (evidence.get("bridgeSigning2") != null) {
            data.put("bridgeSigning2", evidence.get("bridgeSigning2"));
        }
        byte[] reporter = localReporterPubkey();
        if (reporter != null) {
            data.put("reporter", Utils.HEX.encode(reporter));
        }
        byte[] payload = Json.jsonmapper().writeValueAsBytes(data);
        Sha256Hash evidenceHash = evidenceHashOf(data, networkParameters);
        if (isEvidenceApplied(evidenceHash, store)) {
            log.info("Bridge sidecar slashing evidence {} already applied; not proposing a duplicate",
                    evidenceHash == null ? "?" : evidenceHash);
            return;
        }
        TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
        Block head = store.get(maxConfirmedReward.getBlockHash());
        Block b = Block.createBlock(networkParameters, head, head);
        b.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(SLASHING_DATA_CLASS);
        tx.setData(payload);
        b.addTransaction(tx);
        blockSaveService.saveBlock(b, store);
        log.info("Bridge sidecar slashing block proposed for pubkey={}: {}",
                record1.signerPubkeyHex(), b.getHashAsString());
    }

    /**
     * N6(a) (2026-12-14 review): evidence whose container predates the current
     * generation's deposit cannot seize the new bond. A genesis seed (no STAKE
     * block) has no generation position and is not gated.
     */
    /**
     * C7 (2026-12-15 review): compare the offence's own chain position, not the
     * slashing container's parent. A container can be proposed long after the
     * equivocation; using its position let old evidence seize a new generation.
     */
    /** STK-N31: the evidence beacon's own reward-chain position, or -1. */
    private static long evidenceChainlength(Block beacon) {
        if (beacon == null || beacon.getTransactions() == null || beacon.getTransactions().isEmpty()) {
            return -1L;
        }
        try {
            net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                    .parseChecked(beacon.getTransactions().get(0).getData());
            return ri == null ? -1L : ri.getChainlength();
        } catch (Exception e) {
            return -1L;
        }
    }

    /**
     * SX-3/H-5 (2026-12-17 review): the offence position is derived from the
     * assigned slot, so the signed {@code epoch} must be that slot's own epoch.
     * {@link AttestationData#authentic} proves the slot but not the epoch field;
     * without this an offender could lower {@code epoch} to dodge the generation
     * gate.
     */
    static boolean attestationEpochMatchesSlot(AttestationData att, NetworkParameters params) {
        return att != null && params != null && att.getEpoch() == params.getEpochForSlot(att.getSlot());
    }

    /**
     * The CHAIN epoch of an attestation slashing offence, shared by the
     * verifier, reference verdicts and confirmation apply.
     *
     * <p>An attestation's {@code slot}/{@code epoch} are wall-clock slot
     * domain (millions of epochs ahead of chainlength), while
     * {@code targetEpoch} is the chain epoch being voted on. Deriving the
     * offence position from the slot epoch made applicability and generation
     * selection disagree with {@code ServiceBaseCheck}.
     *
     * <p>A targetless proof keeps the pre-existing fallback: the slashing
     * container parent's chain epoch. Rejecting targetless evidence would be
     * an L0 evidence-rule change and is intentionally not applied here.
     * A missing/pruned parent or an underivable parent epoch is missing chain
     * state, not a deterministic negative outcome: callers must defer instead
     * of vetoing the reference or consuming a terminal no-op.
     */
    public static long slashingAttestationOffenceEpoch(Block slashingBlock, AttestationData att1,
            AttestationData att2, NetworkParameters params, BlockStoreInterface store)
            throws net.bigtai.exception.BlockStoreException {
        if (att1 == null || att2 == null) {
            return -1L;
        }
        long target1 = att1.getTargetEpoch();
        long target2 = att2.getTargetEpoch();
        if (target1 >= 0 && target2 >= 0) {
            return Math.min(target1, target2);
        }
        String slashingId = slashingBlock == null ? "?" : slashingBlock.getHashAsString();
        if (slashingBlock == null || slashingBlock.getPrevBlockHash() == null
                || params == null || store == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing container parent is unavailable for targetless evidence "
                            + slashingId);
        }
        Block parent;
        try {
            parent = store.get(slashingBlock.getPrevBlockHash());
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing container parent is not readable for " + slashingId, e);
        }
        if (parent == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing container parent is missing or pruned for " + slashingId
                            + " (parent " + slashingBlock.getPrevBlockHash() + ")");
        }
        long epoch = SlotService.chainEpochOfAnchor(parent, store, params.getSlotsPerEpoch());
        if (epoch < 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing container parent chain epoch is not derivable for " + slashingId
                            + " (parent " + parent.getHashAsString() + ")");
        }
        return epoch;
    }

    private static boolean offencePredatesGeneration(Block slash, StakeRecord stake, long offencePosition,
            BlockStoreInterface store) throws Exception {
        if (slash == null || stake == null || stake.getBlockHash() == null) {
            return false;
        }
        // SX-2 (2026-12-17 review): a genesis seed that re-stakes keeps the
        // bootstrap generation. Without this, the seed could confirm its first
        // STAKE before the evidence is applied and make its own past offence
        // "predate" the new generation, escaping the slash.
        if (isSeedReplacement(stake.getBlockHash(), store)) {
            return false;
        }
        long depositPosition = earliestStakeConfirmationPosition(stake.getBlockHash(), store);
        if (offencePosition < 0) {
            offencePosition = chainPositionOf(slash, store);
        }
        return depositPosition >= 0 && offencePosition >= 0 && offencePosition < depositPosition;
    }

    private byte[] buildSlashingData(AttestationData att1, AttestationData att2) throws Exception {        Map<String, Object> data = new HashMap<>();
        data.put("attestation1", att1);
        data.put("attestation2", att2);
        byte[] reporter = localReporterPubkey();
        if (reporter != null) {
            data.put("reporter", Utils.HEX.encode(reporter));
        }
        return Json.jsonmapper().writeValueAsBytes(data);
    }

    /**
     * The node's configured validator ML-DSA pubkey (whistleblower identity),
     * or null when no validator key is configured (test/sync-only nodes).
     */
    private byte[] localReporterPubkey() {
        if (validatorKeyFile != null && !validatorKeyFile.isEmpty()) {
            try {
                String pubkeyHex = net.bigtai.crypto.ValidatorKeyStore
                        .readIdentity(java.nio.file.Path.of(validatorKeyFile)).get("pubkey");
                return Utils.HEX.decode(pubkeyHex);
            } catch (Exception e) {
                return null;
            }
        }
        if (configuredValidatorKeyHex == null || configuredValidatorKeyHex.isEmpty()) {
            return null;
        }
        try {
            PQKey key = PQKey.fromPrivateKeyHex(configuredValidatorKeyHex);
            return key != null ? key.getPubKey() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Consensus application of a BLOCKTYPE_SLASHING block: verifies the two
     * embedded attestations really form a slashable pattern, then marks the
     * validator slashed and CONFISCATES the bonded output. Runs on every node
     * that accepts the block, so the UTXO-set change is consensus-driven.
     */
    public void applySlashingBlock(Block block, BlockStoreInterface store) throws Exception {
        applySlashing(block, store, -1L, null, false);
    }

    /**
     * Confirm-time variant: {@code burnPosition} is the confirming beacon's
     * reward-chain position. The burn record must use it, never the slashing
     * container's parent, or a late slash rewrites an earlier epoch's weight.
     */
    public void applySlashingBlock(Block block, BlockStoreInterface store, long burnPosition)
            throws Exception {
        applySlashing(block, store, burnPosition, null, false);
    }

    /**
     * STK-N2: confirmation-time variant that also knows the confirming beacon.
     * The correlated penalty is computed at that position (not the container's
     * parent), so evidence packed into a genesis-parent container cannot buy
     * the 1/16 floor.
     */
    public void applySlashingBlock(Block block, BlockStoreInterface store, long burnPosition,
            Sha256Hash confirmingAnchor) throws Exception {
        applySlashing(block, store, burnPosition, confirmingAnchor, false);
    }

    /**
     * STK-N2 save-time variant used by the production ingest paths: confiscate
     * the bond and mark the offender, but DEFER the refund/reporter mint until
     * confirmation, when the penalty can be computed at the confirming
     * position. A direct/test caller of {@link #applySlashingBlock(Block,
     * BlockStoreInterface)} keeps the legacy immediate mint.
     */
    public void applySlashingBlockDeferred(Block block, BlockStoreInterface store) throws Exception {
        applySlashing(block, store, -1L, null, true);
    }

    /**
     * STK-N2 save-time variant with a known confirmation position (used when a
     * previously-confirmed container is re-promoted after a revert). The bond
     * burn is recorded at that position; the penalty/refund mint is still
     * deferred to {@link #applySlashingConfirmed}.
     */
    public void applySlashingBlockDeferred(Block block, BlockStoreInterface store, long burnPosition)
            throws Exception {
        applySlashing(block, store, burnPosition, null, true);
    }

    /** Confirming-beacon aware deferred apply: release applicability uses the confirming branch. */
    public void applySlashingBlockDeferred(Block block, BlockStoreInterface store, long burnPosition,
            Sha256Hash confirmingAnchor) throws Exception {
        applySlashing(block, store, burnPosition, confirmingAnchor, true);
    }

    /** Per-confirming-block terminal outcome: applied effect or deterministic no-op. */
    private static final String SLASH_OUTCOME_SERVICE = "slashout";

    private static String slashOutcomeKey(Sha256Hash confirmingAnchor, Block block) {
        return slashOutcomeKey(confirmingAnchor, block == null ? null : block.getHash());
    }

    private static String slashOutcomeKey(Sha256Hash confirmingAnchor, Sha256Hash blockHash) {
        if (confirmingAnchor == null) {
            return blockHash == null ? null : blockHash.toString();
        }
        return Utils.HEX.encode(confirmingAnchor.getBytes()) + "|" + blockHash;
    }

    /**
     * The recorded applied/no-op outcome of {@code slashingBlock} at this
     * confirming branch position, or null when no outcome has been recorded.
     */
    static Boolean slashAppliedOnBranch(Sha256Hash confirmingAnchor, Sha256Hash slashingBlock,
            BlockStoreInterface store) {
        if (confirmingAnchor == null || slashingBlock == null || store == null) {
            return null;
        }
        try {
            byte[] raw = store.getPosState(SLASH_OUTCOME_SERVICE,
                    slashOutcomeKey(confirmingAnchor, slashingBlock));
            if (raw == null) {
                return null;
            }
            String outcome = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
            if (outcome.isEmpty()) {
                return null;
            }
            return !outcome.startsWith("noop");
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash outcome is unreadable for " + slashingBlock, e);
        }
    }

    private static void recordSlashOutcome(Block block, String outcome, StakeRecord stake,
            BlockStoreInterface store, Sha256Hash confirmingAnchor) {
        recordSlashOutcome(block, outcome, stake == null ? null : stake.getPubkey(), stake,
                store, confirmingAnchor, null, -1L, -1L, -1L);
    }

    /**
     * Records the ONE terminal outcome of {@code block} at this confirming
     * branch position. The record carries the complete applying generation,
     * stake fields, penalty/mint facts and positions so confirmation can apply
     * that recorded outcome directly without consulting any local stake row.
     */
    private static void recordSlashOutcome(Block block, String outcome, byte[] pubkey, StakeRecord stake,
            BlockStoreInterface store, Sha256Hash confirmingAnchor, SlashProgress progress,
            long burnPosition, long confirmingPosition, long withdrawableEpoch) {
        if (block == null || block.getHash() == null || store == null) {
            return;
        }
        byte[] effectivePubkey = pubkey != null ? pubkey : (stake == null ? null : stake.getPubkey());
        StringBuilder value = new StringBuilder();
        value.append(outcome);
        value.append('|').append(effectivePubkey == null ? "-" : Utils.HEX.encode(effectivePubkey));
        value.append('|').append(stake == null || stake.getBlockHash() == null ? "-"
                : Utils.HEX.encode(stake.getBlockHash().getBytes()));
        if (stake != null) {
            value.append('|').append(stake.getAmount() == null ? "0" : stake.getAmount().toString());
            value.append('|').append(stake.getWithdrawalCredentials() == null ? "-"
                    : Utils.HEX.encode(stake.getWithdrawalCredentials()));
            value.append('|').append(stake.getActivatedEpoch());
            value.append('|').append(stake.getWithdrawableEpoch());
            value.append('|').append(stake.isExiting());
            value.append('|').append(stake.isSlashed());
            value.append('|').append(stake.getTxHash() == null ? "-"
                    : Utils.HEX.encode(stake.getTxHash().getBytes()));
        } else {
            value.append("|0|-|-1|-1|false|false|-");
        }
        BigInteger seized = progress == null ? BigInteger.ZERO : progress.seized();
        BigInteger penalty = progress == null ? BigInteger.ZERO : progress.penalty();
        boolean minted = progress != null && progress.minted();
        value.append('|').append(seized);
        value.append('|').append(penalty);
        value.append('|').append(minted);
        value.append('|').append(burnPosition);
        value.append('|').append(confirmingPosition);
        value.append('|').append(withdrawableEpoch);
        value.append('|').append(seized.subtract(penalty).max(BigInteger.ZERO));
        value.append('|').append(penalty.divide(BigInteger.valueOf(WHISTLEBLOWER_REWARD_DIVISOR)));
        Sha256Hash mintTxHash = slashMintTxHashOf(block, store);
        value.append('|').append(mintTxHash == null ? "-" : Utils.HEX.encode(mintTxHash.getBytes()));
        value.append('|').append(block.getHash() == null ? "-" : block.getHash().toString());
        try {
            store.savePosState(SLASH_OUTCOME_SERVICE, slashOutcomeKey(confirmingAnchor, block),
                    value.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (confirmingAnchor != null && block.getHash() != null) {
                BranchFacts.updateSlashOutcome(confirmingAnchor, block.getHash(),
                        !outcome.startsWith("noop"), store);
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash outcome could not be recorded for " + block.getHashAsString(), e);
        }
    }

    private static void recordSlashOutcome(Block block, String outcome, byte[] pubkey, StakeRecord stake,
            BlockStoreInterface store, Sha256Hash confirmingAnchor) {
        recordSlashOutcome(block, outcome, pubkey, stake, store, confirmingAnchor, null, -1L, -1L, -1L);
    }

    private static long slashOutcomeWithdrawable(BlockStoreInterface store, NetworkParameters params,
            long burnPosition) {
        if (burnPosition < 0 || params == null || params.getSlotsPerEpoch() <= 0) {
            return -1L;
        }
        return burnPosition / params.getSlotsPerEpoch()
                + withdrawalDelayEpochs(params.getSlotsPerEpoch());
    }

    private static Sha256Hash slashMintTxHashOf(Block block, BlockStoreInterface store) {
        if (block == null || block.getHash() == null || store == null) {
            return null;
        }
        try {
            Sha256Hash evidence = evidenceHashOfBlock(block, store);
            if (evidence != null) {
                return Sha256Hash.of(concat(
                        "slash-mint".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        evidence.getBytes()));
            }
            if (block.getTransactions() != null && !block.getTransactions().isEmpty()) {
                return block.getTransactions().get(0).getHash();
            }
        } catch (Exception ignore) {
            // fall through
        }
        return null;
    }

    private static String readSlashOutcome(Block block, BlockStoreInterface store,
            Sha256Hash confirmingAnchor) {
        if (block == null) {
            return null;
        }
        return readSlashOutcome(block.getHash(), store, confirmingAnchor);
    }

    private static String readSlashOutcome(Sha256Hash blockHash, BlockStoreInterface store,
            Sha256Hash confirmingAnchor) {
        try {
            byte[] raw = store.getPosState(SLASH_OUTCOME_SERVICE,
                    slashOutcomeKey(confirmingAnchor, blockHash));
            return raw == null ? null : new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash outcome is unreadable for " + blockHash, e);
        }
    }

    private void consumeSlashNoOp(Block block, Sha256Hash evidence, byte[] pubkey, String reason,
            BlockStoreInterface store, Sha256Hash confirmingAnchor) throws Exception {
        recordSlashOutcome(block, "noop", pubkey, null, store, confirmingAnchor);
        try {
            saveSlashProgress(block, BigInteger.ZERO, BigInteger.ZERO, true, store, confirmingAnchor);
        } catch (Exception ignore) {
            // the branch-scoped outcome is authoritative
        }
        clearSlashingMintOutputs(block, store);
        log.info("SLASHING evidence for {} is a consumed no-op ({})",
                Utils.HEX.encode(pubkey), reason);
    }

    /**
     * Branch position before the confirming beacon: the beacon's reward parent.
     * Slashing applicability/release must be judged at the parent state so the
     * candidate beacon's own references (e.g. a new STAKE in the same beacon)
     * cannot change the verdict.
     */
    private static Sha256Hash branchAnchorBefore(Sha256Hash confirmingBeacon, BlockStoreInterface store) {
        if (confirmingBeacon == null) {
            return null;
        }
        try {
            Block b = store.get(confirmingBeacon);
            if (b != null && b.getBlockType() == BlockType.BLOCKTYPE_BEACON
                    && b.getTransactions() != null && !b.getTransactions().isEmpty()
                    && b.getTransactions().get(0).getData() != null) {
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                if (ri != null && ri.getPrevRewardHash() != null) {
                    return ri.getPrevRewardHash();
                }
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing branch anchor is not readable at " + confirmingBeacon, e);
        }
        return confirmingBeacon;
    }

    private boolean attestationPairAuthentic(AttestationData first, AttestationData second,
            BlockStoreInterface store) {
        if (first == null || second == null) {
            return false;
        }
        if (store == null) {
            return first.authentic(networkParameters) && second.authentic(networkParameters);
        }
        try {
            AttestationScheduleService.View firstView =
                    AttestationScheduleService.forVote(first, store, networkParameters);
            AttestationScheduleService.View secondView =
                    AttestationScheduleService.forVote(second, store, networkParameters);
            if (firstView.validators().isEmpty() || secondView.validators().isEmpty()
                    || firstView.assignedSlot(first.getValidatorPubkey()) < 0
                    || secondView.assignedSlot(second.getValidatorPubkey()) < 0) {
                return first.authentic(networkParameters) && second.authentic(networkParameters);
            }
            return firstView.authentic(first, networkParameters)
                    && secondView.authentic(second, networkParameters);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            return false;
        }
    }

    private void applySlashing(Block block, BlockStoreInterface store, long burnPosition,
            Sha256Hash confirmingAnchor, boolean deferMints) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_SLASHING || block.getTransactions().isEmpty()) {
            return;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
        // C5: one offence has ONE identity. Under the gate, the first CONFIRMED
        // container of an evidence hash applies and every later container of the
        // same evidence is a deterministic no-op on every node — not "first
        // received wins". The candidate is still recorded so a revert can promote
        // the next container in (chainlength, hash) order.
        Sha256Hash evidence = stateTransitionActive(block, store) ? evidenceHashOf(data, block.getParams()) : null;
        if (evidence != null) {
            String evidenceHex = Utils.HEX.encode(evidence.getBytes());
            store.savePosState(SLASH_EVIDENCE_SERVICE,
                    EVIDENCE_CANDIDATE_PREFIX + evidenceHex + "_" + block.getHash().toString(),
                    block.getHash().getBytes());
            // Also index the candidate by VALIDATOR, so reverting the applying
            // container can promote a confirmed container carrying a DIFFERENT
            // offence against the same validator (the per-evidence index cannot
            // find those).
            byte[] candidateValidator = slashingEvidencePubkey(data, block, store);
            if (candidateValidator != null) {
                store.savePosState(SLASH_EVIDENCE_SERVICE,
                        EVIDENCE_VALIDATOR_PREFIX + Utils.HEX.encode(candidateValidator) + "_"
                                + block.getHash().toString(),
                        block.getHash().getBytes());
            }
            byte[] appliedBytes = store.getPosState(SLASH_EVIDENCE_SERVICE,
                    markupEvidenceKey(confirmingAnchor, evidence));
            if (appliedBytes != null) {
                if (betterContainer(block, appliedBytes, store)) {
                    // The better container owns the branch fact by the
                    // deterministic (chainlength, hash) ordering. Do NOT undo
                    // the worse container's shared state/mints/ledger rows —
                    // that reversal could erase a sibling branch's confirmed
                    // slash. Record this container's outcome from the already
                    // materialized branch facts and move the evidence owner.
                    // Read the recorded outcome by HASH: the previous block's
                    // body may be pruned, and a body read failure must defer
                    // rather than invent a no-op outcome.
                    String previousOutcome = readSlashOutcome(Sha256Hash.wrap(appliedBytes), store,
                            confirmingAnchor);
                    SlashOutcomeRecord prev = parseSlashOutcome(previousOutcome);
                    store.savePosState(SLASH_EVIDENCE_SERVICE,
                            markupEvidenceKey(confirmingAnchor, evidence), block.getHash().getBytes());
                    if (prev != null && "applied".equals(prev.status()) && prev.stake() != null) {
                        recordSlashOutcome(block, "applied", prev.pubkey(), prev.stake(), store,
                                confirmingAnchor,
                                new SlashProgress(prev.seized(), prev.penalty(), prev.minted()),
                                prev.burnPosition(), prev.confirmingPosition(), prev.withdrawableEpoch());
                    } else {
                        recordSlashOutcome(block, "noop", candidateValidator, null, store, confirmingAnchor);
                        clearSlashingMintOutputs(block, store);
                    }
                    log.info("Better SLASHING container {} owns evidence {} (no in-place undo)",
                            block.getHashAsString(), evidenceHex);
                    return;
                }
                // Another (better or equal) container owns this evidence on
                // this branch position. An event has ONE outcome on a branch; a
                // later arrival must never undo/reverse shared state written by
                // the applying container.
                net.bigtai.server.service.base.ConsensusFixMetrics.noteDuplicateSlashSkipped();
                recordSlashOutcome(block, "noop", candidateValidator, null, store, confirmingAnchor);
                clearSlashingMintOutputs(block, store);
                log.info("SLASHING block {} carries evidence {} already applied — deterministic no-op",
                        block.getHashAsString(), evidenceHex);
                return;
            }
        }
        if (data.get("bridgeSigning1") != null) {
            // 2026-12-26 review: a block that reaches application must pass the
            // SAME bridge re-validation it passed on admission. A mismatch is
            // an invariant breach, never a silent no-outcome return.
            if (networkParameters == null
                    || !networkParameters.isBridgeLightClientEnabled()) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "bridge sidecar slashing evidence is not applicable on a non-light-client chain for "
                                + block.getHashAsString());
            }
            // F5: bridge sidecar conflict or finalized-checkpoint
            // contradiction. The digest and both ML-DSA signatures are
            // re-verified here; the validator must be active at the record's
            // target epoch and the offence must not predate its generation.
            net.bigtai.core.BridgeSigningRecord record1 =
                    SlashingService.parseBridgeSigningRecord(data.get("bridgeSigning1"));
            if (record1 == null) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "bridge sidecar evidence is malformed at application for "
                                + block.getHashAsString());
            }
            // Every bridge-evidence branch check uses the SLASHING block's own
            // chain position: the same anchor admission, sweep, confirmation
            // validation and application evaluate, never the later beacon.
            Sha256Hash evidenceAnchor = SlashingService.slashingBlockBranchAnchor(block, store);
            if (evidenceAnchor == null) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "slashing block branch anchor is unavailable for "
                                + block.getHashAsString());
            }
            boolean slashable;
            if (data.get("bridgeSigning2") != null) {
                net.bigtai.core.BridgeSigningRecord record2 =
                        SlashingService.parseBridgeSigningRecord(data.get("bridgeSigning2"));
                slashable = SlashingService.isSlashableBridgeSidecar(record1, record2,
                        store, networkParameters);
            } else {
                net.bigtai.server.service.CasperService.ChainFinalityAnchor branchFinality =
                        SlashingService.finalizedAnchorForSlashingBlock(block, store,
                                networkParameters);
                slashable = SlashingService.contradictsFinalizedCheckpoint(record1,
                        branchFinality, store, networkParameters);
            }
            if (!slashable) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "bridge sidecar evidence no longer validates at the block's own "
                                + "branch position for " + block.getHashAsString());
            }
            byte[] pubkey = record1.signerPubkeyBytes();
            if (pubkey == null || pubkey.length == 0) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "bridge sidecar evidence has no signer at application for "
                                + block.getHashAsString());
            }
            long slotsPerEpoch = Math.max(1L, networkParameters.getSlotsPerEpoch());
            // F3 (2026-12-26 review): deterministic TARGET epoch, not the
            // record-supplied source epoch.
            long offenceEpoch = Math.max(0L, record1.getEpoch());
            long offencePositionBound = Math.max(0L, offenceEpoch * slotsPerEpoch - 1L);
            AncestryFold.BranchGeneration branchGen = branchGenerationAtOffence(pubkey,
                    offencePositionBound, evidenceAnchor, store);
            boolean branchHasHistory = branchHasLifecycleEvents(store, evidenceAnchor);
            StakeRecord stake;
            if (branchGen != null) {
                if (branchGenerationReleasedBefore(branchGen, evidenceAnchor, store)) {
                    consumeSlashNoOp(block, evidence, pubkey, "bond released before evidence",
                            store, confirmingAnchor);
                    return;
                }
                stake = stakeRecordFromGeneration(branchGen, store);
                if (stake != null && store.getStakeDeposit(pubkey) == null) {
                    store.saveStakeDeposit(stake);
                }
            } else if (branchHasHistory) {
                consumeSlashNoOp(block, evidence, pubkey, "no live bond on branch", store,
                        confirmingAnchor);
                return;
            } else {
                stake = store.getStakeDeposit(pubkey);
            }
            if (stake == null) {
                consumeSlashNoOp(block, evidence, pubkey, "no live bond on branch", store,
                        confirmingAnchor);
                return;
            }
            if (offencePredatesGeneration(block, stake, offenceEpoch * slotsPerEpoch, store)) {
                consumeSlashNoOp(block, evidence, pubkey, "offence predates generation", store,
                        confirmingAnchor);
                return;
            }
            SlashProgress progress = readSlashProgress(block, store, confirmingAnchor);
            boolean slashApplied = finishSlash(block, pubkey, stake, progress, data, evidence,
                    burnPosition, confirmingAnchor, deferMints, store);
            SlashProgress slashAfter = readSlashProgress(block, store, confirmingAnchor);
            recordSlashOutcome(block, slashApplied ? "applied" : "noop", pubkey,
                    slashApplied ? stake : null, store, confirmingAnchor, slashAfter,
                    burnPosition, burnPosition,
                    slashOutcomeWithdrawable(store, networkParameters, burnPosition));
            if (!slashApplied) {
                clearSlashingMintOutputs(block, store);
            }
            log.info("Validator slashed for conflicting bridge sidecar via consensus block {}: "
                    + "pubkey={} applied={}", block.getHashAsString(),
                    Utils.HEX.encode(pubkey), slashApplied);
            return;
        }
        if (Boolean.TRUE.equals(data.get("proposal"))) {
            // Proposal equivocation: two different signed beacons, same slot,
            // by the elected proposer — verified here by every node.
            Block b1 = parseEvidenceBeacon(data.get("beacon1"), networkParameters);
            Block b2 = parseEvidenceBeacon(data.get("beacon2"), networkParameters);
            net.bigtai.core.SlotData sd1 = slotDataOfBeacon(b1);
            net.bigtai.core.SlotData sd2 = slotDataOfBeacon(b2);
            if (sd1 == null || sd2 == null) {
                return;
            }
            byte[] proposer = expectedProposerPubkeyForEvidence(block, sd1.getSlot(), store,
                    networkParameters.getSlotsPerEpoch());
            if (proposer == null) {
                // STK-N19 (2026-12-13 review): a null expected proposer means the
                // election set is not derivable from this node's chain read. A
                // validated slash must not become a no-op (with its applied
                // marker saved) on just this node; defer the confirmation.
                throw new net.bigtai.server.data.TransientCheckException(
                        "expected proposer is not derivable for slashing block "
                                + block.getHashAsString());
            }
            if (!isProposalEquivocation(b1, b2, proposer)) {
                return; // forged / unauthenticated proposal proof — ignore
            }
            StakeRecord stake = null;
            // STK-N31 (2026-12-16 review): a proposal slot is wall-clock, while
            // the deposit position is a chain position. Use the evidence
            // beacons' own reward chainlength.
            long offencePosition = Math.min(evidenceChainlength(b1), evidenceChainlength(b2));
            long slotsPerEpoch = Math.max(1L, networkParameters.getSlotsPerEpoch());
            long offenceBound = offencePosition >= 0 ? offencePosition
                    : Math.max(0L, chainPositionOf(block, store));
            Sha256Hash evidenceAnchor = confirmingAnchor != null
                    ? branchAnchorBefore(confirmingAnchor, store) : block.getPrevBlockHash();
            AncestryFold.BranchGeneration branchGen = branchGenerationAtOffence(proposer, offenceBound,
                    evidenceAnchor, store);
            boolean branchHasHistory = branchHasLifecycleEvents(store, evidenceAnchor);
            if (branchGen != null) {
                if (branchGenerationReleasedBefore(branchGen, evidenceAnchor, store)) {
                    consumeSlashNoOp(block, evidence, proposer, "bond released before evidence", store, confirmingAnchor);
                    return;
                }
                // Derive the active generation from ancestry on every node; a
                // local stake row is never the source of the application fact.
                stake = stakeRecordFromGeneration(branchGen, store);
                if (stake != null && store.getStakeDeposit(proposer) == null) {
                    store.saveStakeDeposit(stake);
                }
            } else if (branchHasHistory) {
                consumeSlashNoOp(block, evidence, proposer, "no live bond on branch", store, confirmingAnchor);
                return;
            } else {
                // Legacy fixture path: no confirmed lifecycle blocks exist on
                // this branch at all.
                stake = store.getStakeDeposit(proposer);
            }
            if (stake == null) {
                consumeSlashNoOp(block, evidence, proposer, "no live bond on branch", store, confirmingAnchor);
                return;
            }
            if (offencePredatesGeneration(block, stake, offencePosition, store)) {
                consumeSlashNoOp(block, evidence, proposer, "offence predates generation", store, confirmingAnchor);
                return; // N6(a): old evidence cannot seize a new generation
            }
            SlashProgress progress = readSlashProgress(block, store, confirmingAnchor);
            // H-10: the penalty is bounded by the value actually seized. A
            // genesis/config seed has no bonded UTXO, so nothing is taken and
            // no penalty/refund/reporter value may be minted.
            boolean slashApplied = finishSlash(block, proposer, stake, progress, data, evidence, burnPosition,
                    confirmingAnchor, deferMints, store);
            SlashProgress slashAfter = readSlashProgress(block, store, confirmingAnchor);
            recordSlashOutcome(block, slashApplied ? "applied" : "noop", proposer,
                    slashApplied ? stake : null, store, confirmingAnchor, slashAfter, burnPosition,
                    burnPosition, slashOutcomeWithdrawable(store, networkParameters, burnPosition));
            if (!slashApplied) {
                clearSlashingMintOutputs(block, store);
            }
            log.info("Validator slashed for proposal equivocation via consensus block {}: slot={} applied={}",
                    block.getHashAsString(), sd1.getSlot(), slashApplied);
            return;
        }
        AttestationData att1 = Json.jsonmapper().convertValue(data.get("attestation1"), AttestationData.class);
        AttestationData att2 = Json.jsonmapper().convertValue(data.get("attestation2"), AttestationData.class);
        if (att1 == null || att2 == null
                || !Arrays.equals(att1.getValidatorPubkey(), att2.getValidatorPubkey())
                || !attestationPairAuthentic(att1, att2, store)) {
            return; // forged / unauthenticated slashing proof — ignore
        }
        // SX-3/H-5 (2026-12-17 review): the offence position must be a chain
        // fact. `authentic` proves the assigned slot but not that the signed
        // `epoch` field matches it, so an offender could lower `epoch` to dodge
        // the generation gate. Require the epoch to be the slot's own epoch and
        // derive the position from the slot, never from the submitter's target.
        if (!attestationEpochMatchesSlot(att1, networkParameters)
                || !attestationEpochMatchesSlot(att2, networkParameters)) {
            return;
        }        // K1 (2026-12-04 review): surround stays disabled in the apply path for
        // the same reason as block validation — an honest post-reorg source
        // regression is strict epoch containment but is not equivocation.
        if (!SlashingService.isSlashableAttestationPair(att1, att2)) {
            return;
        }

        byte[] pubkey = att1.getValidatorPubkey();
        long slotsPerEpoch = Math.max(1L, networkParameters.getSlotsPerEpoch());
        long offenceEpoch = slashingAttestationOffenceEpoch(block, att1, att2,
                networkParameters, store);
        if (offenceEpoch < 0) {
            // Unpositionable evidence is missing chain state, never a
            // deterministic no-op: defer so confirmation retries it.
            throw new net.bigtai.server.data.TransientCheckException(
                    "attestation offence position is not derivable for "
                            + block.getHashAsString());
        }
        long offencePositionBound = Math.max(0L, offenceEpoch * slotsPerEpoch - 1L);
        Sha256Hash evidenceAnchor = confirmingAnchor != null
                ? branchAnchorBefore(confirmingAnchor, store) : block.getPrevBlockHash();
        AncestryFold.BranchGeneration branchGen = branchGenerationAtOffence(pubkey,
                offencePositionBound, evidenceAnchor, store);
        boolean branchHasHistory = branchHasLifecycleEvents(store, evidenceAnchor);
        StakeRecord stake;
        if (branchGen != null) {
            if (branchGenerationReleasedBefore(branchGen, evidenceAnchor, store)) {
                consumeSlashNoOp(block, evidence, pubkey, "bond released before evidence", store, confirmingAnchor);
                return;
            }
            // Ancestry is authoritative: derive the generation on every node,
            // including nodes that never recorded the local stake row.
            stake = stakeRecordFromGeneration(branchGen, store);
            if (stake != null && store.getStakeDeposit(pubkey) == null) {
                store.saveStakeDeposit(stake);
            }
        } else if (branchHasHistory) {
            consumeSlashNoOp(block, evidence, pubkey, "no live bond on branch", store, confirmingAnchor);
            return;
        } else {
            // Legacy fixture path: no confirmed lifecycle blocks on this branch.
            stake = store.getStakeDeposit(pubkey);
        }
        if (stake == null) {
            consumeSlashNoOp(block, evidence, pubkey, "no live bond on branch", store, confirmingAnchor);
            return;
        }
        if (offencePredatesGeneration(block, stake, offenceEpoch * slotsPerEpoch, store)) {
            consumeSlashNoOp(block, evidence, pubkey, "offence predates generation", store, confirmingAnchor);
            return; // N6(a): old evidence cannot seize a new generation
        }
        SlashProgress progress = readSlashProgress(block, store, confirmingAnchor);
        boolean slashApplied = finishSlash(block, pubkey, stake, progress, data, evidence, burnPosition,
                confirmingAnchor, deferMints, store);
        SlashProgress slashAfter = readSlashProgress(block, store, confirmingAnchor);
        recordSlashOutcome(block, slashApplied ? "applied" : "noop", pubkey,
                slashApplied ? stake : null, store, confirmingAnchor, slashAfter, burnPosition,
                burnPosition, slashOutcomeWithdrawable(store, networkParameters, burnPosition));
        if (!slashApplied) {
            clearSlashingMintOutputs(block, store);
        }
        log.info("Validator slashed via consensus block {}: pubkey={} applied={}",
                block.getHashAsString(), Utils.HEX.encode(pubkey), slashApplied);
    }

    /**
     * Creates or resumes the slash. At SAVE time the production path defers the
     * penalty and the refund/reporter mint; the first CONFIRMATION (a non-null
     * {@code confirmingAnchor}) computes the penalty at that position and mints.
     * A direct caller with {@code deferMints=false} keeps the legacy immediate
     * mint.
     */
    private boolean finishSlash(Block block, byte[] pubkey, StakeRecord stake, SlashProgress progress,
            Map<String, Object> data, Sha256Hash evidence, long burnPosition,
            Sha256Hash confirmingAnchor, boolean deferMints, BlockStoreInterface store)
            throws Exception {
        if (progress == null) {
            if (stake == null || stake.isSlashed()) {
                return false;
            }
            BigInteger seized = confiscateBond(pubkey, stake, block, burnPosition, store);
            if (deferMints) {
                // STK-N2: the penalty is decided at the confirming position;
                // when that position is unknown at save time, confirmation (or
                // the recorded outcome it consumes) decides it once. The mints
                // themselves are always applied by the confirmation half.
                BigInteger penalty = seized.signum() <= 0 ? BigInteger.ZERO
                        : (confirmingAnchor != null
                                ? slashingPenaltyAt(stake, block, store, confirmingAnchor, burnPosition)
                                : BigInteger.ZERO);
                if (penalty.compareTo(seized) > 0) {
                    penalty = seized;
                }
                SlashProgress created = saveSlashProgress(block, seized, penalty, false, store, confirmingAnchor);
                completeSlash(block, pubkey, stake, created, data, evidence, store, false, confirmingAnchor);
                return true;
            }
            BigInteger penalty = seized.signum() <= 0 ? BigInteger.ZERO
                    : (confirmingAnchor != null
                            ? slashingPenaltyAt(stake, block, store, confirmingAnchor, burnPosition)
                            : slashingPenalty(stake, block, store));
            if (penalty.compareTo(seized) > 0) {
                penalty = seized;
            }
            SlashProgress created = saveSlashProgress(block, seized, penalty, true, store, confirmingAnchor);
            completeSlash(block, pubkey, stake, created, data, evidence, store, true, confirmingAnchor);
            return true;
        }
        if (!progress.minted() && confirmingAnchor != null) {
            BigInteger penalty = stake == null ? BigInteger.ZERO
                    : slashingPenaltyAt(stake, block, store, confirmingAnchor, burnPosition);
            if (penalty.compareTo(progress.seized()) > 0) {
                penalty = progress.seized();
            }
            SlashProgress finalized = saveSlashProgress(block, progress.seized(), penalty, true, store, confirmingAnchor);
            completeSlash(block, pubkey, stake, finalized, data, evidence, store, true, confirmingAnchor);
            return true;
        }
        // Retry / already-minted / still-deferred: re-assert state, never mint twice.
        completeSlash(block, pubkey, stake, progress, data, evidence, store, false, confirmingAnchor);
        return true;
    }

    /**
     * H-c: per-container slash progress. It is written AFTER the seizure is
     * calculated (and the bond rows are marked) but BEFORE the slash flag is
     * updated, so a retry after a partial write resumes with the ORIGINAL
     * seized/penalty values instead of recomputing from a half-burned bond set.
     */
    private static final String SLASH_PROGRESS_SERVICE = "slashprogress";

    private record SlashProgress(BigInteger seized, BigInteger penalty, boolean minted) {
    }

    private static String slashProgressKey(Sha256Hash confirmingAnchor, Block block) {
        if (confirmingAnchor == null) {
            return block.getHash().toString();
        }
        return Utils.HEX.encode(confirmingAnchor.getBytes()) + "|" + block.getHash();
    }

    private static SlashProgress readSlashProgress(Block block, BlockStoreInterface store) {
        return readSlashProgress(block, store, null);
    }

    private static SlashProgress readSlashProgress(Block block, BlockStoreInterface store,
            Sha256Hash confirmingAnchor) {
        try {
            byte[] raw = store.getPosState(SLASH_PROGRESS_SERVICE,
                    slashProgressKey(confirmingAnchor, block));
            if (raw == null) {
                return null;
            }
            String[] parts = new String(raw, java.nio.charset.StandardCharsets.UTF_8).split("\\|", -1);
            if (parts.length < 3) {
                // A two-field record predates the deferred-mint lifecycle. On the
                // fresh chain no such row can be written; treating it as "already
                // minted" would silently suppress the refund/reporter mint.
                throw new IllegalStateException("legacy two-field slash progress record");
            }
            boolean minted = Boolean.parseBoolean(parts[2]);
            return new SlashProgress(new BigInteger(parts[0]), new BigInteger(parts[1]), minted);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash progress is unreadable for " + block.getHashAsString(), e);
        }
    }

    private static SlashProgress saveSlashProgress(Block block, BigInteger seized, BigInteger penalty,
            boolean minted, BlockStoreInterface store) {
        return saveSlashProgress(block, seized, penalty, minted, store, null);
    }

    private static SlashProgress saveSlashProgress(Block block, BigInteger seized, BigInteger penalty,
            boolean minted, BlockStoreInterface store, Sha256Hash confirmingAnchor) {
        SlashProgress progress = new SlashProgress(
                seized == null ? BigInteger.ZERO : seized,
                penalty == null ? BigInteger.ZERO : penalty,
                minted);
        try {
            byte[] encoded = (progress.seized + "|" + progress.penalty + "|" + progress.minted)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            store.savePosState(SLASH_PROGRESS_SERVICE, slashProgressKey(confirmingAnchor, block), encoded);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash progress could not be persisted for " + block.getHashAsString(), e);
        }
        return progress;
    }

    private void completeSlash(Block block, byte[] pubkey, StakeRecord stake, SlashProgress progress,
            Map<String, Object> data, Sha256Hash evidence, BlockStoreInterface store, boolean mint,
            Sha256Hash confirmingAnchor) throws Exception {
        if (stake == null) {
            return;
        }
        if (confirmingAnchor == null) {
            // Legacy direct save-half callers may use the pre-image undo path;
            // a branch-scoped slash is replayed from its immutable effects and
            // never stores a lifecycle snapshot.
            recordLifecyclePreimage(block, stake, store);
        }
        store.updateStakeSlashing(pubkey, -1L);
        recordSlashAt(pubkey, slashLedgerPosition(block, store), store);
        if (mint) {
            mintSlashingRefund(block, pubkey, stake, progress.seized(), progress.penalty(), store);
            BigInteger reporterReward = mintWhistleblowerReward(block, data, progress.penalty(), store);
            mintPenaltySink(block, progress.penalty().subtract(reporterReward), store);
        }
        markEvidenceApplied(block, evidence, store, confirmingAnchor);
    }

    /** Position written to the slash ledger: the slashing block's real chain position. */
    private long slashLedgerPosition(Block block, BlockStoreInterface store) {
        return chainPositionOf(block, store);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> slashingData(Block block) throws Exception {
        return Json.jsonmapper().readValue(block.getTransactions().get(0).getData(), Map.class);
    }

    /**
     * C5: is {@code candidate} the better container by the decision's ordering
     * {@code (chainlength, blockHash)}? A node that received the worse container
     * first must still converge on the same winner as one that received the
     * better one first.
     */
    private boolean betterContainer(Block candidate, byte[] appliedBytes, BlockStoreInterface store)
            throws Exception {
        if (appliedBytes == null) {
            return false;
        }
        Sha256Hash appliedHash = Sha256Hash.wrap(appliedBytes);
        // Confirmation provenance is available by hash, so a pruned applied
        // container is still known to be confirmed; never decide by body presence
        // or a node-local flag.
        if (!CanonicalConfirmation.isBlockConfirmedOnCanonicalBranch(appliedHash, store)) {
            return true; // stale marker: let the candidate apply
        }
        long candidatePosition = blockPositionOf(candidate.getHash(), store);
        long appliedPosition = blockPositionOf(appliedHash, store);
        if (candidatePosition != appliedPosition) {
            return candidatePosition < appliedPosition;
        }
        return candidate.getHash().toString().compareTo(appliedHash.toString()) < 0;
    }

    private static long blockPositionOf(Sha256Hash blockHash, BlockStoreInterface store) {
        net.bigtai.core.BlockEvaluation evaluation;
        try {
            evaluation = store.getBlockEvaluationsByhashs(blockHash);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing container position is unreadable for " + blockHash, e);
        }
        if (evaluation == null || evaluation.getChainlength() < 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing container position is unavailable for " + blockHash);
        }
        return evaluation.getChainlength();
    }

    private static String markupEvidenceKey(Sha256Hash confirmingAnchor, Sha256Hash evidence) {
        String evidenceHex = Utils.HEX.encode(evidence.getBytes());
        if (confirmingAnchor == null) {
            return EVIDENCE_APPLIED_PREFIX + evidenceHex;
        }
        return EVIDENCE_APPLIED_PREFIX + "b_" + Utils.HEX.encode(confirmingAnchor.getBytes())
                + "_" + evidenceHex;
    }

    /** True when {@code block} is the container that applied its evidence (C5). */
    private boolean isAppliedContainer(Block block, Map<String, Object> data, BlockStoreInterface store,
            Sha256Hash confirmingAnchor) throws Exception {
        Sha256Hash evidence = evidenceHashOf(data, block.getParams());
        if (evidence == null) {
            return true; // no identity: legacy semantics, the container owns its own apply
        }
        byte[] applied = store.getPosState(SLASH_EVIDENCE_SERVICE,
                markupEvidenceKey(confirmingAnchor, evidence));
        return applied != null && java.util.Arrays.equals(applied, block.getHash().getBytes());
    }

    /** Records that {@code evidence} applied in {@code block} on this branch (C5 ordering). */
    private static void markEvidenceApplied(Block block, Sha256Hash evidence, BlockStoreInterface store,
            Sha256Hash confirmingAnchor) throws Exception {
        if (evidence == null) {
            return;
        }
        store.savePosState(SLASH_EVIDENCE_SERVICE,
                markupEvidenceKey(confirmingAnchor, evidence), block.getHash().getBytes());
    }

    private static boolean ownsEvidenceMarker(Block block, Sha256Hash evidence, BlockStoreInterface store)
            throws Exception {
        String evidenceHex = Utils.HEX.encode(evidence.getBytes());
        byte[] legacy = store.getPosState(SLASH_EVIDENCE_SERVICE, EVIDENCE_APPLIED_PREFIX + evidenceHex);
        if (legacy != null && java.util.Arrays.equals(legacy, block.getHash().getBytes())) {
            return true;
        }
        try {
            Map<String, byte[]> rows = store.getPosStateByServicePrefix(
                    SLASH_EVIDENCE_SERVICE, EVIDENCE_APPLIED_PREFIX + "b_");
            if (rows != null) {
                for (Map.Entry<String, byte[]> row : rows.entrySet()) {
                    if (row.getKey() != null && row.getKey().endsWith("_" + evidenceHex)
                            && row.getValue() != null
                            && java.util.Arrays.equals(row.getValue(), block.getHash().getBytes())) {
                        return true;
                    }
                }
            }
        } catch (Exception ignore) {
            // unreadable branch markers: legacy check above still governs
        }
        return false;
    }

    private static boolean markerBeaconStillConfirmed(String key, String prefix,
            BlockStoreInterface store) throws Exception {
        if (key == null || !key.startsWith(prefix)) {
            return false;
        }
        String rest = key.substring(prefix.length());
        if (rest.length() < 64) {
            return false;
        }
        try {
            Sha256Hash beacon = Sha256Hash.wrap(rest.substring(0, 64));
            return CanonicalConfirmation.isConfirmed(beacon, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            return false;
        }
    }

    private static void deleteEvidenceMarkersOwnedBy(Block block, Sha256Hash evidence,
            BlockStoreInterface store) throws Exception {
        String evidenceHex = Utils.HEX.encode(evidence.getBytes());
        byte[] legacy = store.getPosState(SLASH_EVIDENCE_SERVICE, EVIDENCE_APPLIED_PREFIX + evidenceHex);
        if (legacy != null && java.util.Arrays.equals(legacy, block.getHash().getBytes())) {
            store.deletePosState(SLASH_EVIDENCE_SERVICE, EVIDENCE_APPLIED_PREFIX + evidenceHex);
        }
        try {
            String branchPrefix = EVIDENCE_APPLIED_PREFIX + "b_";
            Map<String, byte[]> rows = store.getPosStateByServicePrefix(
                    SLASH_EVIDENCE_SERVICE, branchPrefix);
            if (rows != null) {
                for (Map.Entry<String, byte[]> row : rows.entrySet()) {
                    if (row.getKey() != null && row.getKey().endsWith("_" + evidenceHex)
                            && row.getValue() != null
                            && java.util.Arrays.equals(row.getValue(), block.getHash().getBytes())
                            && !markerBeaconStillConfirmed(row.getKey(), branchPrefix, store)) {
                        store.deletePosState(SLASH_EVIDENCE_SERVICE, row.getKey());
                    }
                }
            }
        } catch (Exception ignore) {
            // best effort: stale branch marker is overwritten by the next apply
        }
    }

    /**
     * The validator identified by a slashing payload of EITHER kind
     * (attestation pair or proposal equivocation), or null when it cannot be
     * determined.
     */
    private byte[] slashingEvidencePubkey(Map<String, Object> data, Block block, BlockStoreInterface store) {
        try {
            if (data.get("bridgeSigning1") != null) {
                net.bigtai.core.BridgeSigningRecord record =
                        SlashingService.parseBridgeSigningRecord(data.get("bridgeSigning1"));
                return record == null ? null : record.signerPubkeyBytes();
            }
            if (data.get("attestation1") != null) {
                AttestationData att1 = Json.jsonmapper().convertValue(data.get("attestation1"),
                        AttestationData.class);
                return att1 != null ? att1.getValidatorPubkey() : null;
            }
            if (data.get("beacon1") != null) {
                Block b1 = parseEvidenceBeacon(data.get("beacon1"), networkParameters);
                net.bigtai.core.SlotData sd1 = slotDataOfBeacon(b1);
                // Must be the SAME resolver the proof check and the apply use
                // (C9: snapshot, fail-closed), or the confirm/revert half would
                // address a different validator than the one that was slashed.
                return sd1 != null ? expectedProposerPubkeyForEvidence(block, sd1.getSlot(), store,
                        networkParameters.getSlotsPerEpoch()) : null;
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof net.bigtai.exception.BlockStoreException
                    || e.getCause() instanceof net.bigtai.exception.BlockStoreException) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "slashing evidence pubkey could not be resolved", e);
            }
            return null;
        }
        return null;
    }

    /**
     * STK-N2 confirm-time half with the confirming beacon's ancestry/position.
     * The branch-scoped outcome recorded by the save/apply half is mandatory:
     * confirmation applies that ONE outcome (applied effect or deterministic
     * no-op) verbatim. It never reloads the local stake row or recomputes the
     * penalty from local state.
     */
    public void applySlashingConfirmed(Block block, long chainEpoch, BlockStoreInterface store,
            Sha256Hash confirmingAnchor, long confirmingPosition) throws Exception {
        if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_SLASHING
                || block.getTransactions().isEmpty()) {
            return;
        }
        if (confirmingAnchor == null || confirmingPosition < 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing confirmation requires a confirming beacon branch context for "
                            + block.getHashAsString());
        }
        Transaction tx = block.getTransactions().get(0);
        if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
        String outcome = readSlashOutcome(block, store, confirmingAnchor);
        SlashOutcomeRecord recorded = parseSlashOutcome(outcome);
        if (recorded == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash outcome is not recorded on this branch for "
                            + block.getHashAsString());
        }
        if ("noop".equals(recorded.status())) {
            // A deterministic consumed no-op stays a no-op forever on this
            // branch. It must never inspect or mutate whatever stake row a
            // later generation / sibling branch happened to leave behind, and
            // stale synthetic refund/reporter rows from an abandoned branch
            // must be removed exactly as a fresh replay never created them.
            clearSlashingMintOutputs(block, store);
            return;
        }
        byte[] pubkey = recorded.pubkey();
        if (pubkey == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "applied slash outcome is missing its validator for "
                            + block.getHashAsString());
        }
        if (!"applied".equals(recorded.status()) || !recorded.rich()
                || recorded.stake() == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash outcome is not a complete recorded branch effect for "
                            + block.getHashAsString());
        }
        applyRecordedSlashOutcome(block, data, pubkey, recorded, chainEpoch, store,
                confirmingAnchor, confirmingPosition);
    }

    /**
     * Confirmation applies the ONE recorded branch outcome verbatim: the
     * applying generation/stake fields, recorded penalty/seized/mint values,
     * positions and lifecycle. It never reloads whichever local stake row
     * happens to exist or recomputes the penalty from local state.
     */
    private void applyRecordedSlashOutcome(Block block, Map<String, Object> data, byte[] pubkey,
            SlashOutcomeRecord recorded, long chainEpoch, BlockStoreInterface store,
            Sha256Hash confirmingAnchor, long confirmingPosition) throws Exception {
        long delay = withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch());
        long withdrawable = recorded.withdrawableEpoch() >= 0
                ? recorded.withdrawableEpoch() : chainEpoch + delay;
        StakeRecord s = recorded.stake();
        StakeRecord materialized = new StakeRecord(pubkey, s.getAmount(), s.getWithdrawalCredentials());
        materialized.setBlockHash(recorded.generation() != null ? recorded.generation() : s.getBlockHash());
        materialized.setTxHash(s.getTxHash());
        materialized.setActivatedEpoch(s.getActivatedEpoch());
        materialized.setExiting(s.isExiting());
        materialized.setSlashed(true);
        materialized.setWithdrawableEpoch(withdrawable);

        // Materialize the recorded generation, replacing any row left by a
        // sibling branch or a later local replay. Never read its fields to
        // decide this outcome.
        StakeRecord local = store.getStakeDeposit(pubkey);
        if (local != null && !local.isRefundLock()) {
            store.deleteStakeDeposit(pubkey);
        }
        if (local == null || !local.isRefundLock()) {
            store.saveStakeDeposit(materialized);
        }

        SlashProgress progress = readSlashProgress(block, store, confirmingAnchor);
        BigInteger seized = recorded.seized() != null ? recorded.seized()
                : (progress != null ? progress.seized() : BigInteger.ZERO);
        BigInteger penalty = recorded.penalty() != null ? recorded.penalty()
                : (progress != null ? progress.penalty() : BigInteger.ZERO);
        boolean alreadyMinted = (progress != null && progress.minted()) || recorded.minted();
        if (!alreadyMinted) {
            saveSlashProgress(block, seized, penalty, true, store, confirmingAnchor);
            mintSlashingRefund(block, pubkey, materialized, seized, penalty, store);
            BigInteger reporterReward = mintWhistleblowerReward(block, data, penalty, store);
            mintPenaltySink(block, penalty.subtract(reporterReward), store);
            Sha256Hash evidence = stateTransitionActive(block, store)
                    ? evidenceHashOf(data, block.getParams()) : null;
            markEvidenceApplied(block, evidence, store, confirmingAnchor);
        }
        store.updateStakeSlashing(pubkey, withdrawable);
        if (confirmingAnchor != null && confirmingPosition >= 0) {
            recordSlashConfirmedAt(pubkey, confirmingPosition, confirmingAnchor,
                    recorded.generation(), store);
        }
        releaseRefundLockAt(block, recorded.withdrawableEpoch() >= 0 ? recorded.withdrawableEpoch()
                : chainEpoch + delay, store);
        confirmSlashingMints(block, store);
        log.info("Recorded slash outcome confirmed: pubkey={}, generation={}, penalty={}, withdrawable={}",
                Utils.HEX.encode(pubkey), recorded.generation(), penalty, withdrawable);
    }

    private static boolean isBeaconBlock(Sha256Hash hash, BlockStoreInterface store) {
        try {
            Block b = store.get(hash);
            return b != null && b.getBlockType() == BlockType.BLOCKTYPE_BEACON;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirming block is not readable: " + hash, e);
        }
    }

    private static AncestryFold.BranchGeneration latestBranchGeneration(byte[] pubkey,
            Sha256Hash anchorHash, BlockStoreInterface store) throws net.bigtai.exception.BlockStoreException {
        if (pubkey == null || anchorHash == null || store == null) {
            return null;
        }
        AncestryFold fold = branchFold(anchorHash, store);
        String pubHex = Utils.HEX.encode(pubkey);
        AncestryFold.BranchGeneration match = null;
        for (AncestryFold.BranchGeneration g : fold.generations(store)) {
            if (pubHex.equals(g.pubkeyHex())) {
                match = g;
            }
        }
        return match;
    }

    private record SlashOutcomeRecord(String status, byte[] pubkey, StakeRecord stake,
            Sha256Hash generation, BigInteger seized, BigInteger penalty, boolean minted,
            long burnPosition, long confirmingPosition, long withdrawableEpoch, boolean rich,
            Sha256Hash mintTxHash, Sha256Hash slashBlockHash) {
    }

    private static SlashOutcomeRecord parseSlashOutcome(String outcome) {
        if (outcome == null || outcome.isEmpty()) {
            return null;
        }
        String[] p = outcome.split("\\|", -1);
        if (p.length < 2) {
            return null;
        }
        String status = p[0];
        if (status.startsWith("noop")) {
            byte[] pub = "-".equals(p[1]) || p[1].isEmpty() ? null : Utils.HEX.decode(p[1]);
            return new SlashOutcomeRecord("noop", pub, null, null, BigInteger.ZERO,
                    BigInteger.ZERO, true, -1L, -1L, -1L, false, null, null);
        }
        try {
            byte[] pubkey = p.length > 1 && !"-".equals(p[1]) && !p[1].isEmpty()
                    ? Utils.HEX.decode(p[1]) : null;
            Sha256Hash generation = p.length > 2 && !"-".equals(p[2]) && !p[2].isEmpty()
                    ? Sha256Hash.wrap(p[2]) : null;
            StakeRecord stake = null;
            if (p.length >= 10 && pubkey != null) {
                stake = new StakeRecord(pubkey, new BigInteger(p[3]),
                        "-".equals(p[4]) || p[4].isEmpty() ? null : Utils.HEX.decode(p[4]));
                stake.setActivatedEpoch(Long.parseLong(p[5]));
                stake.setWithdrawableEpoch(Long.parseLong(p[6]));
                stake.setExiting(Boolean.parseBoolean(p[7]));
                stake.setSlashed(Boolean.parseBoolean(p[8]));
                if (generation != null) {
                    stake.setBlockHash(generation);
                }
                if (!"-".equals(p[9]) && !p[9].isEmpty()) {
                    stake.setTxHash(Sha256Hash.wrap(p[9]));
                }
            }
            boolean rich = p.length >= 18;
            BigInteger seized = rich ? new BigInteger(p[10]) : null;
            BigInteger penalty = rich ? new BigInteger(p[11]) : null;
            boolean minted = rich && Boolean.parseBoolean(p[12]);
            long burnPosition = rich ? Long.parseLong(p[13]) : -1L;
            long confirmingPosition = rich ? Long.parseLong(p[14]) : -1L;
            long withdrawable = rich ? Long.parseLong(p[15]) : -1L;
            Sha256Hash mintTxHash = p.length > 18 && !"-".equals(p[18]) && !p[18].isEmpty()
                    ? Sha256Hash.wrap(p[18]) : null;
            Sha256Hash slashBlockHash = p.length > 19 && !"-".equals(p[19]) && !p[19].isEmpty()
                    ? Sha256Hash.wrap(p[19]) : null;
            return new SlashOutcomeRecord(status, pubkey, stake, generation, seized, penalty,
                    minted, burnPosition, confirmingPosition, withdrawable, rich,
                    mintTxHash, slashBlockHash);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash outcome is malformed", e);
        }
    }




    /**
     * Reverts a STAKE block on reorg: deactivates the deposit(s) it created so
     * a reorged-out deposit no longer counts as active stake.
     */
    public void revertStakeBlock(Block block, BlockStoreInterface store) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_STAKE) {
            return;
        }
        if (stateTransitionActive(block, store)) {
            revertStakeBonds(block, store);
            return;
        }
        List<StakeRecord> affected = store.getStakeDepositsByBlockHash(block.getHash());
        for (StakeRecord stake : affected) {
            if (restoreSeedReplacement(block, stake, store)) {
                continue;
            }
            store.releaseStakeDeposit(stake.getPubkey());
            log.info("Reorg: deactivated stake deposit for pubkey={} (block {})",
                    Utils.HEX.encode(stake.getPubkey()), block.getHashAsString());
        }
    }

    /**
     * C6 revert: remove exactly the bonds this block created and bring the
     * aggregate back in line with what remains.
     *
     * <p>
     * This is deliberately NOT the legacy
     * {@code getStakeDepositsByBlockHash → releaseStakeDeposit} path. With a bond
     * set, that column names only the EARLIEST bond, so reverting a top-up would
     * deactivate the whole validator. Here the validator is deactivated only when
     * its LAST bond is gone; otherwise its amount and identity are recomputed from
     * the remaining bond rows.
     */
    private void revertStakeBonds(Block block, BlockStoreInterface store) throws Exception {
        List<net.bigtai.core.StakeBond> removed = store.getStakeBondsByBlock(block.getHash());
        if (removed.isEmpty()) {
            return;
        }
        Map<String, BigInteger> removedByPubkey = new HashMap<>();
        Map<String, byte[]> pubkeyByKey = new HashMap<>();
        for (net.bigtai.core.StakeBond bond : removed) {
            String key = Utils.HEX.encode(bond.getPubkey());
            pubkeyByKey.put(key, bond.getPubkey());
            removedByPubkey.merge(key,
                    bond.getAmount() == null ? BigInteger.ZERO : bond.getAmount(), BigInteger::add);
        }
        store.deleteStakeBondsByBlock(block.getHash());
        for (Map.Entry<String, BigInteger> entry : removedByPubkey.entrySet()) {
            byte[] pubkey = pubkeyByKey.get(entry.getKey());
            StakeRecord stake = store.getStakeDeposit(pubkey);
            if (stake == null) {
                continue;
            }
            // Incremental, mirroring applyBondToAggregate: only this block's
            // amount leaves; any legacy base the aggregate carries stays.
            BigInteger left = stake.getAmount().subtract(entry.getValue());
            long amount = left.signum() < 0 ? 0L : left.longValue();
            if (stake.getBlockHash() == null) {
                // Genesis/bootstrap base: there is no bond to lose the identity of.
                store.updateStakeDepositAmount(pubkey, amount, null, null, stake.getActivatedEpoch());
                continue;
            }
            List<net.bigtai.core.StakeBond> remaining = store.getStakeBonds(pubkey);
            if (remaining.isEmpty()) {
                if (restoreSeedReplacement(block, stake, store)) {
                    continue;
                }
                if (amount == 0L && !isGenesisSeed(stake)) {
                    // C3 (2026-12-09 review): the reverted STAKE was this key's
                    // only bond. A released row left behind (amount 0, OLD
                    // credentials) made a later STAKE with new credentials a
                    // no-op on this node only, because the H6 credential guard
                    // read the stale row. Remove it so the key is a clean slate,
                    // exactly as on a node that never saw the losing branch.
                    store.deleteStakeDeposit(pubkey);
                    log.info("Reorg: removed the last stake deposit for pubkey={} (block {})",
                            entry.getKey(), block.getHashAsString());
                    continue;
                }
                store.updateStakeDepositAmount(pubkey, amount, stake.getBlockHash(), stake.getTxHash(),
                        stake.getActivatedEpoch());
                store.releaseStakeDeposit(pubkey);
                log.info("Reorg: deactivated stake deposit for pubkey={} (last bond, block {})",
                        entry.getKey(), block.getHashAsString());
                continue;
            }
            net.bigtai.core.StakeBond first = remaining.get(0);
            store.updateStakeDepositAmount(pubkey, amount, first.getBlockHash(), first.getTxHash(),
                    stake.getActivatedEpoch());
            log.info("Reorg: removed {} bond(s) for pubkey={}, aggregate now {} (block {})",
                    removed.size(), entry.getKey(), amount, block.getHashAsString());
        }
    }

    /**
     * Reverts a SLASHING block on reorg by replaying the surviving branch's
     * immutable facts. There is no local-state undo: the surviving fold decides
     * the validator generation, bonds, slashing state, mints and release
     * markers for this node. The block must carry a branch-position outcome.
     */
    public void revertSlashingBlock(Block block, BlockStoreInterface store) throws Exception {
        if (block == null || block.getHash() == null
                || block.getBlockType() != BlockType.BLOCKTYPE_SLASHING
                || block.getTransactions().isEmpty()) {
            return;
        }
        reconcileUnwoundBranchStakeState(List.of(block), store);
    }

    public void activateValidator(byte[] pubkey, long epoch, BlockStoreInterface store) throws Exception {
        StakeRecord stake = store.getStakeDeposit(pubkey);
        if (stake == null) {
            throw new IllegalArgumentException("No stake deposit for pubkey");
        }
        if (stake.getActivatedEpoch() >= 0) {
            return; // already activated (chain-derived) — idempotent
        }
        store.updateStakeActivation(pubkey, epoch);
        log.info("Validator activated at epoch {}: pubkey={}", epoch, Utils.HEX.encode(pubkey));
    }

    /**
     * Legacy flag-only slashing used by store-level tests; consensus slashing
     * goes through applySlashingBlock.
     */
    public void slashValidator(byte[] pubkey, BlockStoreInterface store) throws Exception {
        StakeRecord stake = store.getStakeDeposit(pubkey);
        if (stake == null || stake.isSlashed())
            return;

        // Flag-only path (tests); derive the chain epoch from the confirmed
        // tip, not the wall clock.
        long chainEpoch = 0;
        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        if (tip != null) {
            chainEpoch = tip.getChainLength() / networkParameters.getSlotsPerEpoch();
        }
        store.updateStakeSlashing(pubkey, chainEpoch + withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()));
        log.info("Validator slashed (flag only): pubkey={}, withdrawable at epoch={}",
                Utils.HEX.encode(pubkey), chainEpoch + withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()));
    }

    /**
     * Marks the bonded deposit output as spent (burned/confiscated).
     * Consensus-driven.
     *
     * @return the value actually seized (H-10: zero when there is no bonded
     *         output to burn, e.g. a genesis/config seed)
     */
    public BigInteger confiscateBond(byte[] pubkey, StakeRecord stake, BlockStoreInterface store) throws Exception {
        return confiscateBond(pubkey, stake, null, store);
    }

    /**
     * C6: confiscation burns EVERY bonded output of the validator, not just the
     * row the aggregate happens to name. Under the bond set, the aggregate's
     * identity is the earliest bond, so burning only that one would leave every
     * later top-up output spendable after a slash.
     */
    public BigInteger confiscateBond(byte[] pubkey, StakeRecord stake, Block slashingBlock, BlockStoreInterface store)
            throws Exception {
        return confiscateBond(pubkey, stake, slashingBlock, -1L, store);
    }

    /**
     * C2 (2026-12-09 review): true when the bonded output was consumed by an
     * actual spending block. A {@code ZERO_HASH} spender is our own
     * confiscation marker, not a real spend; a missing row is treated as not
     * spent (legacy stores and tests).
     */
    private static boolean bondOutputSpentByRealSpend(net.bigtai.core.StakeBond bond,
            BlockStoreInterface store) throws Exception {
        net.bigtai.core.UTXO out = store.getTransactionOutput(bond.getBlockHash(), bond.getTxHash(),
                bond.getOutputIndex());
        return out != null && out.isSpent() && out.getSpenderBlockHash() != null
                && !Sha256Hash.ZERO_HASH.equals(out.getSpenderBlockHash());
    }

    /**
     * C2 (latest review): {@code burnPosition} is the reward-chain position of
     * the CONFIRMING beacon, not the slashing container's parent. A slash
     * created on an epoch-e parent but confirmed in e+2 must burn at e+2 so it
     * cannot retroactively change epoch e's weight. A negative value asks the
     * caller that has no confirmation context to derive it from the container
     * (legacy promotion/test paths); an underivable position is retryable and
     * never stored as {@code -1} ("not burned").
     */
    public BigInteger confiscateBond(byte[] pubkey, StakeRecord stake, Block slashingBlock,
            long burnPosition, BlockStoreInterface store) throws Exception {
        BigInteger seized = BigInteger.ZERO;
        if (slashingBlock != null && stateTransitionActive(slashingBlock, store)) {
            List<net.bigtai.core.StakeBond> all = store.getStakeBondsIncludingBurned(pubkey);
            List<net.bigtai.core.StakeBond> live = new ArrayList<>();
            if (all != null) {
                for (net.bigtai.core.StakeBond bond : all) {
                    // P2: ownership is a fact of the burn ledger, not of the
                    // single burned_by column (which may name another branch).
                    boolean burnedByThisSlash = burnOwnedByContainer(bond, slashingBlock.getHash(), store);
                    if (bond.getBurnedAt() >= 0) {
                        if (burnedByThisSlash && bond.getAmount() != null) {
                            // Retry of this same slash: the value was already
                            // recorded and the output carries our ZERO_HASH
                            // confiscation marker.
                            seized = seized.add(bond.getAmount());
                        }
                        continue; // another branch's burn, or already applied by us
                    }
                    // STK-N30: only the CURRENT generation's bonds may be
                    // seized. A bond that predates the aggregate's activation is
                    // an older deposit/generation.
                    if (stake.getActivatedEpoch() >= 0 && bond.getActivatedEpoch() >= 0
                            && bond.getActivatedEpoch() < stake.getActivatedEpoch()) {
                        continue;
                    }
                    // C2 (2026-12-09 review): a bond that a REAL spend already
                    // consumed is no longer seizable. The old code counted it
                    // (minting a refund/reporter reward from nothing) and wrote
                    // ZERO_HASH over the real spender, so a later unconfirm
                    // re-opened the confirmed spend.
                    if (bondOutputSpentByRealSpend(bond, store)) {
                        continue;
                    }
                    if (bond.getAmount() != null) {
                        seized = seized.add(bond.getAmount());
                    }
                    live.add(bond);
                }
            }
            if (!live.isEmpty() || seized.signum() > 0) {
                long position = burnPosition >= 0 ? burnPosition : chainPositionOf(slashingBlock, store);
                if (position < 0) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "bond burn position is not derivable for " + slashingBlock.getHashAsString());
                }
                for (net.bigtai.core.StakeBond bond : live) {
                    try {
                        store.updateTransactionOutputSpent(bond.getBlockHash(), bond.getTxHash(),
                                bond.getOutputIndex(), true, Sha256Hash.ZERO_HASH);
                        store.markStakeBondBurned(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex(),
                                position, slashingBlock.getHash());
                    } catch (Exception e) {
                        // A partial write is retryable; never report a smaller
                        // seizure as the final answer.
                        throw new net.bigtai.server.data.TransientCheckException(
                                "bond confiscation did not complete for " + Utils.HEX.encode(pubkey), e);
                    }
                }
                if (seized.signum() > 0) {
                    log.info("Confiscated {} bonded output(s) for pubkey={}", live.size(),
                            Utils.HEX.encode(pubkey));
                }
                return seized;
            }
        }
        if (stake.getBlockHash() == null) {
            return BigInteger.ZERO; // genesis/config seed: no bonded value to seize
        }
        Sha256Hash txHash = stake.getTxHash();
        if (txHash == null) {
            Block block = store.get(stake.getBlockHash());
            if (block == null || block.getTransactions().isEmpty()) {
                return BigInteger.ZERO;
            }
            txHash = block.getTransactions().get(0).getHash();
        }
        try {
            net.bigtai.core.UTXO existing = store.getTransactionOutput(stake.getBlockHash(), txHash, 0);
            if (existing != null && existing.isSpent() && existing.getSpenderBlockHash() != null
                    && !Sha256Hash.ZERO_HASH.equals(existing.getSpenderBlockHash())) {
                // C2: the bonded output was already spent by a real block. Do
                // not overwrite its spender or pay a refund for it.
                return BigInteger.ZERO;
            }
            store.updateTransactionOutputSpent(stake.getBlockHash(), txHash, 0, true, Sha256Hash.ZERO_HASH);
            // C2 gap (2026-12-06): the legacy fallback has no bonded row, so the
            // ZERO_HASH marker carried no branch identity. Record a burn row on
            // the burning branch (the burn table is outpoint-keyed, not bond-only).
            if (slashingBlock != null) {
                long position = burnPosition >= 0 ? burnPosition : chainPositionOf(slashingBlock, store);
                if (position < 0) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "bond burn position is not derivable for " + slashingBlock.getHashAsString());
                }
                store.markStakeBondBurned(stake.getBlockHash(), txHash, 0, position,
                        slashingBlock.getHash());
            }
            seized = stake.getAmount() == null ? BigInteger.ZERO : stake.getAmount();
            log.info("Confiscated bonded stake output for pubkey={}", Utils.HEX.encode(pubkey));
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "legacy bond confiscation did not complete for " + Utils.HEX.encode(pubkey), e);
        }
        return seized;
    }

    /**
     * A.7 read-only canonical slash outcome (seized bond value and correlated
     * penalty) derived from on-ancestry state. Mirrors {@link #confiscateBond}
     * and {@link #slashingPenaltyAt} without mutating any store row; missing
     * chain state returns {@code available=false} so the caller can defer.
     */
    public record CanonicalSlashOutcome(boolean available, String deferReason,
            BigInteger seized, BigInteger penalty) {
        static CanonicalSlashOutcome unavailable(String reason) {
            return new CanonicalSlashOutcome(false,
                    reason == null || reason.isBlank() ? "slash-outcome-unavailable" : reason,
                    BigInteger.ZERO, BigInteger.ZERO);
        }
    }

    /**
     * Read-only canonical slashout seized/penalty for one applying slashing
     * container at {@code confirmingAnchor} (or its legacy branch-less form).
     */
    public static CanonicalSlashOutcome canonicalSlashOutcome(Block slashing, byte[] pubkey,
            Sha256Hash generation, Sha256Hash confirmingAnchor, long burnPosition,
            BlockStoreInterface store, NetworkParameters params) {
        return canonicalSlashOutcome(slashing, pubkey, generation, confirmingAnchor, burnPosition,
                store, params, null);
    }

    /**
     * Same canonical slashout replay with an optional floor-baseline
     * {@link StakeRecord} for a pre-floor generation whose block body/facts are
     * no longer retained. The caller must have authenticated the record
     * against the verified floor membership image.
     */
    public static CanonicalSlashOutcome canonicalSlashOutcome(Block slashing, byte[] pubkey,
            Sha256Hash generation, Sha256Hash confirmingAnchor, long burnPosition,
            BlockStoreInterface store, NetworkParameters params,
            StakeRecord preFloorStake) {
        if (slashing == null || pubkey == null || store == null || params == null) {
            return CanonicalSlashOutcome.unavailable("slash-outcome-inputs-unavailable");
        }
        StakeService svc = new StakeService();
        svc.networkParameters = params;
        try {
            Sha256Hash evidenceAnchor = confirmingAnchor != null
                    ? branchAnchorBefore(confirmingAnchor, store)
                    : slashing.getPrevBlockHash();
            if (evidenceAnchor == null) {
                return CanonicalSlashOutcome.unavailable("slash-evidence-anchor-unavailable");
            }
            StakeRecord stake = canonicalSlashStake(pubkey, generation, evidenceAnchor, store,
                    params, preFloorStake);
            if (stake == null) {
                return CanonicalSlashOutcome.unavailable("slash-stake-unavailable");
            }
            long evalPosition = burnPosition >= 0 ? burnPosition
                    : (confirmingAnchor != null ? chainPositionOf(slashing, store)
                            : chainPositionOf(slashing, store));
            BigInteger seized = canonicalSlashSeized(pubkey, stake, slashing, evidenceAnchor,
                    evalPosition, store);
            if (seized == null) {
                return CanonicalSlashOutcome.unavailable("slash-seized-unavailable");
            }
            if (seized.signum() <= 0) {
                return new CanonicalSlashOutcome(true, null, BigInteger.ZERO, BigInteger.ZERO);
            }
            BigInteger penalty;
            try {
                Sha256Hash penaltyAnchor = confirmingAnchor != null ? confirmingAnchor
                        : slashing.getPrevBlockHash();
                penalty = svc.canonicalSlashingPenaltyAt(stake, slashing, store, penaltyAnchor,
                        evalPosition, params);
            } catch (net.bigtai.server.data.TransientCheckException e) {
                return CanonicalSlashOutcome.unavailable("slash-penalty-unavailable:"
                        + e.getMessage());
            } catch (Exception e) {
                return CanonicalSlashOutcome.unavailable("slash-penalty-unavailable:"
                        + e.getMessage());
            }
            if (penalty == null || penalty.signum() < 0) {
                penalty = BigInteger.ZERO;
            }
            if (penalty.compareTo(seized) > 0) {
                penalty = seized;
            }
            return new CanonicalSlashOutcome(true, null, seized, penalty);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            return CanonicalSlashOutcome.unavailable("slash-outcome-unavailable:"
                    + e.getMessage());
        } catch (Exception e) {
            return CanonicalSlashOutcome.unavailable("slash-outcome-unavailable:"
                    + e.getMessage());
        }
    }

    private static StakeRecord canonicalSlashStake(byte[] pubkey, Sha256Hash generation,
            Sha256Hash evidenceAnchor, BlockStoreInterface store, NetworkParameters params,
            StakeRecord preFloorStake)
            throws Exception {
        String pubHex = Utils.HEX.encode(pubkey);
        if (generation != null) {
            try {
                AncestryFold fold = branchFold(evidenceAnchor, store);
                for (AncestryFold.BranchGeneration g : fold.generations(store)) {
                    if (g != null && generation.equals(g.originStakeBlock())
                            && pubHex.equals(g.pubkeyHex())) {
                        return stakeRecordFromGeneration(g, store);
                    }
                }
            } catch (Exception ignore) {
                // fall back to the generation block body below
            }
            if (preFloorStake != null && generation.equals(preFloorStake.getBlockHash())
                    && preFloorStake.getPubkey() != null
                    && pubHex.equals(Utils.HEX.encode(preFloorStake.getPubkey()))) {
                return preFloorStake;
            }
            Block genBlock = store.get(generation);
            if (genBlock == null) {
                return null;
            }
            if (genBlock.getBlockType() != BlockType.BLOCKTYPE_STAKE) {
                return null;
            }
            StakeRecord record = stakeRecordFromBlock(genBlock, store, params);
            if (record == null || record.getPubkey() == null
                    || !pubHex.equals(Utils.HEX.encode(record.getPubkey()))) {
                return null;
            }
            long activation = stakeActivationOf(generation, evidenceAnchor, store);
            if (activation >= 0) {
                record.setActivatedEpoch(activation);
            }
            return record;
        }
        try {
            AncestryFold.BranchGeneration latest = latestBranchGeneration(pubkey,
                    evidenceAnchor, store);
            if (latest != null) {
                return stakeRecordFromGeneration(latest, store);
            }
        } catch (Exception ignore) {
            // fall through to local legacy row
        }
        return store.getStakeDeposit(pubkey);
    }

    private static BigInteger canonicalSlashSeized(byte[] pubkey, StakeRecord stake,
            Block slashingBlock, Sha256Hash evidenceAnchor, long evalPosition,
            BlockStoreInterface store) throws Exception {
        List<net.bigtai.core.StakeBond> all = store.getStakeBondsIncludingBurned(pubkey);
        if (all != null && !all.isEmpty()) {
            BigInteger seized = BigInteger.ZERO;
            for (net.bigtai.core.StakeBond bond : all) {
                if (bond == null) {
                    continue;
                }
                boolean burnedByThisSlash = burnOwnedByContainer(bond,
                        slashingBlock.getHash(), store);
                if (burnedByThisSlash) {
                    if (bond.getAmount() != null) {
                        seized = seized.add(bond.getAmount());
                    }
                    continue;
                }
                // A burn/spend visible on this branch at or before the
                // evaluation position removes the bond from the canonical
                // pre-slash bond set; a sibling-branch burn does not.
                if (StakeService.burnVisibleOnAncestry(bond, evidenceAnchor, evalPosition,
                        store)) {
                    continue;
                }
                if (StakeService.bondSpentOnAncestry(bond, evidenceAnchor, evalPosition, store)) {
                    continue;
                }
                if (stake.getActivatedEpoch() >= 0 && bond.getActivatedEpoch() >= 0
                        && bond.getActivatedEpoch() < stake.getActivatedEpoch()) {
                    continue;
                }
                if (bondOutputSpentByRealSpend(bond, store)) {
                    continue;
                }
                if (bond.getAmount() != null) {
                    seized = seized.add(bond.getAmount());
                }
            }
            return seized;
        }
        if (stake.getBlockHash() == null) {
            return BigInteger.ZERO;
        }
        Sha256Hash txHash = stake.getTxHash();
        if (txHash == null) {
            Block block = store.get(stake.getBlockHash());
            if (block == null || block.getTransactions() == null
                    || block.getTransactions().isEmpty()) {
                return null;
            }
            txHash = block.getTransactions().get(0).getHash();
        }
        net.bigtai.core.UTXO existing = store.getTransactionOutput(stake.getBlockHash(),
                txHash, 0);
        if (existing != null && existing.isSpent()
                && existing.getSpenderBlockHash() != null
                && !Sha256Hash.ZERO_HASH.equals(existing.getSpenderBlockHash())) {
            return BigInteger.ZERO;
        }
        return stake.getAmount() == null ? BigInteger.ZERO : stake.getAmount();
    }

    /**
     * A.7 read-only canonical correlated penalty replay from the branch fold:
     * the denominator is the canonical seat set, and the slashed-in-window
     * numerator comes from on-ancestry slash generation facts rather than this
     * node's local stake/ledger rows. Missing/incomplete ancestry defers.
     */
    private BigInteger canonicalSlashingPenaltyAt(StakeRecord stake, Block block,
            BlockStoreInterface store, Sha256Hash anchorHash, long evalChainlength,
            NetworkParameters params) throws Exception {
        if (stake == null || stake.getAmount() == null || stake.getAmount().signum() <= 0) {
            return BigInteger.ZERO;
        }
        BigInteger bond = stake.getAmount();
        BigInteger basePenalty = bond.divide(BigInteger.valueOf(SLASH_PENALTY_DIVISOR));
        long slots = Math.max(1L, params.getSlotsPerEpoch());
        Sha256Hash anchor = anchorHash != null ? anchorHash : block.getPrevBlockHash();
        long currentEpoch = evalChainlength >= 0 ? evalChainlength / slots
                : chainEpochOf(block, store);
        BigInteger totalEffective = BigInteger.ZERO;
        for (StakeRecord v : SlotService.seatValidatorsForEpoch(currentEpoch, anchor, store,
                slots)) {
            totalEffective = totalEffective.add(effectiveWeight(v));
        }
        if (totalEffective.signum() <= 0) {
            return bond;
        }
        AncestryFold fold = AncestryFold.walk(anchor, evalChainlength, store, params);
        if (!fold.isComplete()) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash-penalty ancestry is incomplete at " + anchor);
        }
        AncestryFold.Derived derived = fold.derive(store);
        long windowChainlength = correlationPenaltyWindowEpochs(slots) * slots;
        BigInteger slashedWeight = BigInteger.ZERO;
        if (evalChainlength >= 0) {
            for (Map.Entry<String, Long> entry : derived.slashed().entrySet()) {
                Long slashedAt = entry.getValue();
                if (slashedAt == null || slashedAt < 0 || slashedAt > evalChainlength) {
                    continue;
                }
                if (evalChainlength - slashedAt > windowChainlength) {
                    continue;
                }
                StakeRecord s = derived.stakes().get(entry.getKey());
                if (s == null) {
                    continue;
                }
                slashedWeight = slashedWeight.add(historicalOrSeedWeight(s, anchor,
                        evalChainlength, store));
            }
        }
        String stakePub = Utils.HEX.encode(stake.getPubkey());
        Long stakeSlash = derived.slashed().get(stakePub);
        boolean slashedOnBranch = stakeSlash != null && stakeSlash >= 0
                && (evalChainlength < 0 || stakeSlash <= evalChainlength);
        if (!slashedOnBranch) {
            slashedWeight = slashedWeight.add(historicalOrSeedWeight(stake, anchor,
                    evalChainlength, store));
        }
        BigInteger correlated = slashedWeight
                .multiply(BigInteger.valueOf(CORRELATION_PENALTY_MULTIPLIER))
                .multiply(bond)
                .divide(totalEffective);
        return correlated.min(bond).max(basePenalty);
    }

    /**
     * Whether the correlation-penalty schedule applies at {@code epoch}. Gated
     * by {@code pos.correlationSlashingActivationEpoch} so an already-running L0
     * never re-scores historical slashings: a live chain must set the activation
     * epoch above its current tip before upgrading.
     */
    public boolean isCorrelationSlashingActive(long epoch) {
        // Unconditional since the genesis re-cut: an already-running L0 must
        // still be cut from a fresh genesis rather than replayed.
        return true;
    }

    /**
     * The amount of a validator's bond burned for a slashing applied at
     * {@code block}. Deterministic by construction: every input is chain state
     * plus the block's own position — never a local clock — so all nodes derive
     * the same value for the same block.
     *
     * <p>
     * The penalty is {@code max(1/16, 3 × slashedStakeInWindow/totalEffectiveStake)}
     * of the bond, capped at the whole bond. A lone misbehaving validator in a
     * large set pays the 1/16 floor; a coordinated set that reaches the 1/3
     * threshold where an attack becomes possible loses the entire bond.
     */
    public BigInteger slashingPenalty(StakeRecord stake, Block block, BlockStoreInterface store) {
        try {
            long currentEpoch = chainEpochOf(block, store);
            long evalChainlength = chainPositionOf(block, store);
            return slashingPenaltyAt(stake, block, store, block.getPrevBlockHash(),
                    evalChainlength, currentEpoch);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash position is not derivable for " + block.getHashAsString(), e);
        }
    }

    /**
     * STK-N2: the correlated penalty evaluated at an explicit chain position —
     * the CONFIRMING beacon's ancestry/position — instead of the slashing
     * container's parent. A container packed under a genesis parent therefore
     * cannot buy the 1/16 floor.
     */
    public BigInteger slashingPenaltyAt(StakeRecord stake, Block block, BlockStoreInterface store,
            Sha256Hash anchorHash, long evalChainlength) {
        try {
            long slotsPerEpoch = Math.max(1L, networkParameters.getSlotsPerEpoch());
            long currentEpoch = evalChainlength >= 0
                    ? evalChainlength / slotsPerEpoch
                    : chainEpochOf(block, store);
            return slashingPenaltyAt(stake, block, store, anchorHash, evalChainlength, currentEpoch);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash position is not derivable for " + block.getHashAsString(), e);
        }
    }

    private BigInteger slashingPenaltyAt(StakeRecord stake, Block block, BlockStoreInterface store,
            Sha256Hash anchorHash, long evalChainlength, long currentEpoch) {
        if (stake == null || stake.getAmount() == null || stake.getAmount().signum() <= 0) {
            return BigInteger.ZERO;
        }
        BigInteger bond = stake.getAmount();
        BigInteger basePenalty = bond.divide(BigInteger.valueOf(SLASH_PENALTY_DIVISOR));
        if (!isCorrelationSlashingActive(currentEpoch)) {
            return basePenalty;
        }
        try {
            Sha256Hash anchor = anchorHash != null ? anchorHash : block.getPrevBlockHash();
            BigInteger totalEffective = BigInteger.ZERO;
            // L0-5: the denominator is the active set ON THIS BLOCK'S CHAIN (its
            // parent beacon), like the C5 numerator. getActiveStakeDeposits read
            // this node's slashed/exiting/confirmed columns, so two nodes could
            // mint different refund/whistleblower values for one slashing.
            for (StakeRecord v : SlotService.seatValidatorsForEpoch(currentEpoch, anchor, store,
                    networkParameters.getSlotsPerEpoch())) {
                totalEffective = totalEffective.add(effectiveWeight(v));
            }
            if (totalEffective.signum() <= 0) {
                // Nothing else protects the chain: this slash IS the correlated
                // set, so the whole bond is at risk.
                return bond;
            }
            BigInteger slashedWeight = BigInteger.ZERO;
            if (stateTransitionActive(block, store)) {
                // C5: count what the CHAIN says was slashed as of this block's
                // position. `isSlashed()`/`withdrawableEpoch` are this node's
                // applied state, so two nodes replaying at different speeds
                // computed different penalties for the same block.
                long windowChainlength = correlationPenaltyWindowEpochs(
                        networkParameters.getSlotsPerEpoch()) * networkParameters.getSlotsPerEpoch();
                for (StakeRecord s : store.getAllStakeDeposits()) {
                    if (s.isRefundLock()) {
                        continue; // the refund-lock rows are not validator stake
                    }
                    long slashedAt = slashChainlengthOnAncestry(s.getPubkey(), anchor, evalChainlength, store);
                    if (slashedAt < 0 || evalChainlength < 0) {
                        continue;
                    }
                    if (evalChainlength - slashedAt > windowChainlength) {
                        continue;
                    }
                    // F6 (2026-12-04 review): the numerator is the branch weight
                    // at the slash position, not this node's current aggregate.
                    slashedWeight = slashedWeight.add(historicalOrSeedWeight(s, anchor,
                            evalChainlength, store));
                }
                // The validator being slashed right now is not in the ledger
                // yet (the penalty is derived before recordSlashAt).
                if (slashChainlengthOnAncestry(stake.getPubkey(), anchor, evalChainlength, store) < 0) {
                    slashedWeight = slashedWeight.add(historicalOrSeedWeight(stake, anchor,
                            evalChainlength, store));
                }
            } else {
                for (StakeRecord s : store.getAllStakeDeposits()) {
                    if (!s.isSlashed() || s.isRefundLock()) {
                        continue; // the refund-lock rows are not validator stake
                    }
                    if (currentEpoch - slashingEpochOf(s, currentEpoch)
                            > correlationPenaltyWindowEpochs(networkParameters.getSlotsPerEpoch())) {
                        continue;
                    }
                    slashedWeight = slashedWeight.add(effectiveWeight(s));
                }
                // The validator being slashed right now is still ACTIVE, so it is
                // already in the denominator; it must be added to the numerator.
                slashedWeight = slashedWeight.add(effectiveWeight(stake));
            }
            BigInteger correlated = slashedWeight
                    .multiply(BigInteger.valueOf(CORRELATION_PENALTY_MULTIPLIER))
                    .multiply(bond)
                    .divide(totalEffective);
            return correlated.min(bond).max(basePenalty);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e; // H6: retry the slashing application, do not mint a different penalty
        } catch (Exception e) {
            // H-c: returning the floor here minted a different refund than a
            // peer while the chain state was merely unreadable.
            throw new net.bigtai.server.data.TransientCheckException(
                    "correlation penalty is not derivable for " + block.getHashAsString(), e);
        }
    }

    private long chainEpochOrZero(Block block, BlockStoreInterface store) {
        try {
            return chainEpochOf(block, store);
        } catch (Exception e) {
            return 0L;
        }
    }

    private static BigInteger effectiveWeight(StakeRecord stake) {
        if (stake == null || stake.getAmount() == null) {
            return BigInteger.ZERO;
        }
        return stake.getAmount().min(MAX_EFFECTIVE_BALANCE);
    }

    /**
     * F6: the validator's effective weight at {@code chainlength}. Bond-backed
     * validators use the branch/historical weight; a genesis seed (no bond and
     * no STAKE block) has no bond history and falls back to its configured
     * amount, which is a genesis fact identical on every node.
     */
    private static BigInteger historicalOrSeedWeight(StakeRecord stake, Sha256Hash anchorHash, long chainlength,
            BlockStoreInterface store) {
        if (stake == null || stake.getPubkey() == null) {
            return BigInteger.ZERO;
        }
        BigInteger weight = historicalBondWeight(stake.getPubkey(), anchorHash, chainlength, store);
        if (weight.signum() > 0) {
            return weight;
        }
        if (stake.getBlockHash() == null) {
            return effectiveWeight(stake);
        }
        return BigInteger.ZERO;
    }

    /** Chain epoch at which a slashed validator was slashed (-1 means unknown). */
    private long slashingEpochOf(StakeRecord stake, long currentEpoch) {
        long withdrawable = stake.getWithdrawableEpoch();
        long delay = withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch());
        if (withdrawable >= 0 && withdrawable >= delay) {
            return withdrawable - delay;
        }
        return currentEpoch;
    }

    /**
     * Graded-slash refund: mints the slashed validator's remaining SEIZED bond
     * (seized - penalty, see {@link #slashingPenalty}) back to them as a
     * STORE-LEVEL UTXO keyed to the slashing block. A plain transaction output
     * on the SLASHING block would break value conservation (the block is not a
     * minting block), so the mint is a store-level reorg-aware write: created
     * (idempotently) when the slashing block is applied, confirmed with the
     * block by {@link #applySlashingConfirmed}, and cancelled by
     * {@link #revertSlashingBlock} on unconfirm.
     *
     * <p>
     * M2: the refund is computed from the value the ledger ACTUALLY seized, not
     * from the aggregate {@code stake_deposits.amount}. The aggregate can carry
     * value no bond output describes (a genesis base, or a bond set that a sync
     * re-derived later), so {@code amount - penalty} could mint more than the
     * confiscation removed.
     *
     * <p>
     * FORCED EXIT: the refund is not spendable on mint. It is registered as a
     * refund-lock record (see {@link #registerRefundLock}) so the bonded-output
     * spend guard rejects it until the withdrawal delay elapses and
     * {@link #processWithdrawals} releases it. Without the lock a slashed
     * validator keeps 15/16 of its bond liquid at the slashing block and can
     * re-stake under a fresh key immediately — the exit would be nominal.
     */
    private void mintSlashingRefund(Block block, byte[] pubkey, StakeRecord stake, BigInteger seized,
            BigInteger penalty, BlockStoreInterface store) throws Exception {
        BigInteger refund = seized.subtract(penalty);
        if (refund.signum() <= 0) {
            clearSlashingMint(block, SLASHING_REFUND_OUTPUT_INDEX, store);
            deleteRefundLock(block, store);
            return;
        }
        String[] bonded = bondedOutputScript(stake, store);
        if (bonded == null) {
            clearSlashingMint(block, SLASHING_REFUND_OUTPUT_INDEX, store);
            deleteRefundLock(block, store);
            return;
        }
        UTXO utxo = buildSlashingMintUtxo(block, SLASHING_REFUND_OUTPUT_INDEX, refund,
                Utils.HEX.decode(bonded[0]), bonded[1], store);
        if (utxo == null) {
            clearSlashingMint(block, SLASHING_REFUND_OUTPUT_INDEX, store);
            deleteRefundLock(block, store);
            return;
        }
        {
            store.addUnspentTransactionOutput(List.of(utxo));
            // 2026-12-23 review item 6: a re-apply after a reorg computes a
            // different penalty; the insert above skips the existing row, so
            // refresh its consensus-visible value.
            store.updateTransactionOutputValue(utxo.getBlockHash(), utxo.getTxHash(), utxo.getIndex(),
                    utxo.getValue().getValue());
            // The refund lock is part of the forced-exit schedule, so it is
            // gated with it: a slashing block PRECEDATING the activation epoch
            // must reproduce the legacy behaviour byte-for-byte (refund minted,
            // spendable), otherwise replaying history on an upgraded node would
            // freeze refunds that the chain already made spendable.
            if (isCorrelationSlashingActive(chainEpochOrZero(block, store))) {
                registerRefundLock(block, stake, refund, store);
            }
            log.info("Slashing refund of {} minted to slashed pubkey={} (block {})",
                    refund, Utils.HEX.encode(pubkey), block.getHashAsString());
        }
    }

    private void clearSlashingMint(Block block, long index, BlockStoreInterface store) throws Exception {
        Sha256Hash mintHash = slashingMintTxHash(block, store);
        store.deleteTransactionOutput(block.getHash(), mintHash, index);
    }

    /**
     * A branch that consumes an applying container as a deterministic no-op
     * (or whose slashing container is unwound away) must hold no synthetic
     * refund/reporter rows or refund lock, exactly like a fresh node replaying
     * the winning branch.
     */
    private void clearSlashingMintOutputs(Block block, BlockStoreInterface store) throws Exception {
        try {
            clearSlashingMint(block, SLASHING_REFUND_OUTPUT_INDEX, store);
            clearSlashingMint(block, SLASHING_REPORTER_OUTPUT_INDEX, store);
            clearSlashingMint(block, SLASHING_SINK_OUTPUT_INDEX, store);
        } catch (UnsupportedOperationException nonOutputStore) {
            // Minimal in-memory fixtures without an output table have no rows.
        }
        deleteRefundLock(block, store);
    }

    /**
     * Locks a slashed validator's refund until the withdrawal delay elapses.
     *
     * <p>
     * The refund mint cannot use the validator's own stake record: that record
     * tracks the CONFISCATED bonded output, and repointing it would destroy the
     * original bond amount needed by {@link #revertSlashingBlock}. So the lock
     * is a separate record keyed by the synthetic mint tx hash (a 32-byte key no
     * real validator key can collide with), slashed=TRUE and activated_epoch=-1
     * so it is never counted as active stake and never included in the
     * correlation denominator, while {@code getStakeDepositByOutput} still
     * resolves it for the bonded-output spend guard.
     *
     * <p>
     * The withdrawable epoch is set at CONFIRMATION (see
     * {@link #applySlashingConfirmed}) from the confirming beacon's chain epoch,
     * exactly like the validator's own slash withdrawable epoch. Until then the
     * refund is unspendable; {@link #processWithdrawals} deletes the record at
     * that epoch, which is what finally frees the UTXO.
     */
    private void registerRefundLock(Block block, StakeRecord stake, BigInteger refund,
            BlockStoreInterface store) throws Exception {
        Sha256Hash mintHash = slashingMintTxHash(block, store);
        StakeRecord existing = store.getStakeDeposit(mintHash.getBytes());
        if (existing != null) {
            // Re-apply after a reorg recomputed the penalty: refresh the lock
            // amount and owner so the surviving branch matches a fresh node
            // exactly. Competing containers for one evidence share this key but
            // only one container can own the lock on the selected branch.
            boolean sameOwner = block.getHash() != null
                    && block.getHash().equals(existing.getBlockHash());
            if (!sameOwner || existing.getAmount() == null
                    || existing.getAmount().compareTo(refund) != 0) {
                store.updateStakeDepositAmount(mintHash.getBytes(), refund.longValue(),
                        block.getHash(), mintHash, existing.getActivatedEpoch());
            }
            return;
        }
        StakeRecord lock = new StakeRecord(mintHash.getBytes(), refund, stake.getWithdrawalCredentials());
        lock.setBlockHash(block.getHash());
        lock.setTxHash(mintHash);
        lock.setActivatedEpoch(-1);
        lock.setSlashed(true);
        lock.setRefundLock(true);
        lock.setWithdrawableEpoch(-1);
        store.saveStakeDeposit(lock);
    }

    /**
     * Confirmation-time: gives the refund lock its authoritative withdrawable
     * epoch, derived from the CONFIRMING beacon's chain epoch (never the
     * submitter's choice), mirroring the validator's own slash withdrawable
     * epoch. Always overwrites so a stale value from an unconfirmed beacon can
     * never be frozen.
     */
    private void releaseRefundLockAt(Block block, long withdrawableEpoch, BlockStoreInterface store)
            throws Exception {
        StakeRecord lock = store.getStakeDeposit(slashingMintTxHash(block, store).getBytes());
        if (lock == null || block.getHash() == null || !block.getHash().equals(lock.getBlockHash())) {
            return;
        }
        store.updateStakeSlashing(lock.getPubkey(), withdrawableEpoch);
        log.info("Slashing refund unlocked at confirmation: pubkey={}, withdrawable at epoch={}",
                Utils.HEX.encode(lock.getPubkey()), withdrawableEpoch);
    }

    /**
     * Drops the refund lock on reorg so a reverted slash cannot strand a lock
     * row. Competing/duplicate SLASHING containers for the same evidence share
     * the evidence-derived mint key, but only the container that applied owns
     * the lock ({@link StakeRecord#getBlockHash()} is its block hash). A no-op
     * or abandoned duplicate must never delete the lock owned by a surviving
     * applied container.
     */
    private void deleteRefundLock(Block block, BlockStoreInterface store) throws Exception {
        byte[] key = slashingMintTxHash(block, store).getBytes();
        StakeRecord lock = store.getStakeDeposit(key);
        if (lock != null && block.getHash() != null && block.getHash().equals(lock.getBlockHash())) {
            store.deleteStakeDeposit(key);
        }
    }

    /**
     * Whistleblower reward: mints 1/32 of the slashed penalty (the reporter's
     * share) to the reporter identity embedded in the slashing proof. The
     * reporter is whoever proposed the proof (finders-keepers); no protocol
     * value is created or destroyed — the reward is carved out of the penalty,
     * and nodes are indifferent to who receives it.
     */
    private BigInteger mintWhistleblowerReward(Block block, Map<String, Object> data,
            BigInteger penalty, BlockStoreInterface store) throws Exception {
        Object reporterObj = data.get("reporter");
        if (!(reporterObj instanceof String)) {
            clearSlashingMint(block, SLASHING_REPORTER_OUTPUT_INDEX, store);
            return BigInteger.ZERO;
        }
        byte[] reporterPubkey;
        try {
            reporterPubkey = Utils.HEX.decode((String) reporterObj);
        } catch (Exception e) {
            clearSlashingMint(block, SLASHING_REPORTER_OUTPUT_INDEX, store);
            return BigInteger.ZERO;
        }
        BigInteger reward = penalty.divide(BigInteger.valueOf(WHISTLEBLOWER_REWARD_DIVISOR));
        if (reward.signum() <= 0) {
            clearSlashingMint(block, SLASHING_REPORTER_OUTPUT_INDEX, store);
            return BigInteger.ZERO;
        }
        Script reporterScript;
        try {
            reporterScript = ScriptBuilder.createOutputScript(PQKey.fromPublicOnly(reporterPubkey));
        } catch (Exception e) {
            log.warn("Could not build reporter script for slashing block {}: {}",
                    block.getHashAsString(), e.getMessage());
            clearSlashingMint(block, SLASHING_REPORTER_OUTPUT_INDEX, store);
            return BigInteger.ZERO;
        }
        NetworkParameters params = penaltySinkParams(store);
        if (params == null) {
            clearSlashingMint(block, SLASHING_REPORTER_OUTPUT_INDEX, store);
            return BigInteger.ZERO;
        }
        String reporterAddress = Address
                .fromHash160(params, Utils.sha256hash160(reporterPubkey)).toBase58();
        UTXO utxo = buildSlashingMintUtxo(block, SLASHING_REPORTER_OUTPUT_INDEX, reward,
                reporterScript.getProgram(), reporterAddress, store);
        if (utxo == null) {
            clearSlashingMint(block, SLASHING_REPORTER_OUTPUT_INDEX, store);
            return BigInteger.ZERO;
        }
        {
            store.addUnspentTransactionOutput(List.of(utxo));
            store.updateTransactionOutputValue(utxo.getBlockHash(), utxo.getTxHash(), utxo.getIndex(),
                    utxo.getValue().getValue());
            log.info("Whistleblower reward of {} minted to reporter (block {})",
                    reward, block.getHashAsString());
        }
        return reward;
    }

    /**
     * Transfers the penalty remainder to the deterministic protocol reserve
     * instead of burning it. The confiscated bond output is consumed and this
     * synthetic output carries the same remaining value, so total outstanding
     * supply is unchanged (100B fixed-supply invariant).
     */
    private void mintPenaltySink(Block block, BigInteger amount, BlockStoreInterface store) throws Exception {
        if (block == null) {
            return;
        }
        if (amount == null || amount.signum() <= 0) {
            clearSlashingMint(block, SLASHING_SINK_OUTPUT_INDEX, store);
            return;
        }
        NetworkParameters params = penaltySinkParams(store);
        if (params == null) {
            clearSlashingMint(block, SLASHING_SINK_OUTPUT_INDEX, store);
            return;
        }
        Script sinkScript = PenaltySink.script(params);
        String sinkAddress = PenaltySink.addressBase58(params);
        UTXO utxo = buildSlashingMintUtxo(block, SLASHING_SINK_OUTPUT_INDEX, amount,
                sinkScript.getProgram(), sinkAddress, store);
        if (utxo == null) {
            clearSlashingMint(block, SLASHING_SINK_OUTPUT_INDEX, store);
            return;
        }
        store.addUnspentTransactionOutput(List.of(utxo));
        store.updateTransactionOutputValue(utxo.getBlockHash(), utxo.getTxHash(), utxo.getIndex(),
                utxo.getValue().getValue());
        log.info("Penalty sink of {} minted to protocol reserve {} (block {})",
                amount, sinkAddress, block.getHashAsString());
    }

    private NetworkParameters penaltySinkParams(BlockStoreInterface store) {
        if (networkParameters != null) {
            return networkParameters;
        }
        try {
            return store.getParams();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Builds a store-level mint UTXO keyed to the slashing block (proof-tx hash
     * + output index), so the row is idempotent (re-apply of the same slashing
     * block is a no-op) and reorg-revert is a stable key.
     */
    private UTXO buildSlashingMintUtxo(Block block, long index, BigInteger value,
            byte[] scriptProgram, String address, BlockStoreInterface store) throws Exception {
        if (scriptProgram == null) {
            return null;
        }
        UTXO utxo = new UTXO();
        utxo.setHash(slashingMintTxHash(block, store));
        utxo.setIndex(index);
        utxo.setValue(new Coin(value, NetworkParameters.BIGT_AI_TOKENID));
        utxo.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        utxo.setScript(new Script(scriptProgram));
        utxo.setAddress(address);
        utxo.setCoinbase(true);
        utxo.setBlockHash(block.getHash());
        utxo.setConfirmed(isBlockConfirmed(block, store));
        utxo.setSpent(false);
        return utxo;
    }

    /**
     * Deterministic synthetic tx hash for the store-level slashing mints.
     *
     * <p>
     * C5 (gated): keyed by the EVIDENCE identity, not by the container block, so
     * two competing SLASHING blocks for the same offence mint under the SAME tx
     * hash on every node and the second container cannot mint a second payout.
     * The refund/reporter rows are distinguished by their output index.
     *
     * <p>
     * Legacy (pre-activation): the proof transaction's hash, which is what the
     * chain already used; keeping it for historical blocks keeps their replay
     * byte-identical.
     */
    /**
     * Deterministic tx hash of the synthetic refund/reporter mint for
     * {@code block}. Branch-independent: it is derived from the evidence hash,
     * not from the block's own tx list, so every node mints the same row.
     */
    public Sha256Hash slashingMintTxHash(Block block, BlockStoreInterface store) {
        if (stateTransitionActive(block, store)) {
            Sha256Hash evidence = evidenceHashOfBlock(block, store);
            if (evidence != null) {
                return Sha256Hash.of(concat(
                        "slash-mint".getBytes(java.nio.charset.StandardCharsets.UTF_8), evidence.getBytes()));
            }
        }
        return block.getTransactions().get(0).getHash();
    }

    /** Whether the block is currently confirmed, from its block evaluation. */
    private boolean isBlockConfirmed(Block block, BlockStoreInterface store) throws Exception {
        return CanonicalConfirmation.isBlockConfirmedOnCanonicalBranch(block.getHash(), store);
    }

    /**
     * The script program (hex) and address that must receive the validator's
     * slashing refund, or null.
     *
     * <p>
     * M3: the payee is the chain-recorded owner, derived from the STAKE
     * deposit's withdrawal credentials — never output 0 of the STAKE
     * transaction. The bonded output is the first BIG output, which can be at
     * any index, and output 0 may belong to somebody else (an unrelated token,
     * or an output an attacker controls). Paying "output 0" let that party
     * receive the refund.
     *
     * <p>
     * When the record carries no credentials (an old row), the bonded output is
     * resolved at the bond set's recorded output index — never assumed to be
     * zero — and only then from the depositor's own key hash.
     */
    private String[] bondedOutputScript(StakeRecord stake, BlockStoreInterface store) throws Exception {
        if (stake.getBlockHash() == null) {
            return null;
        }
        byte[] credentials = stake.getWithdrawalCredentials();
        if (credentials != null && credentials.length > 0) {
            // A 20-byte credential is the owner hash itself; a longer value is
            // the owner's public key (the legacy default), whose P2PKH hash is
            // the recorded beneficiary.
            byte[] ownerHash = credentials.length == 20 ? credentials : Utils.sha256hash160(credentials);
            Address owner = Address.fromHash160(networkParameters, ownerHash);
            return new String[] {
                    Utils.HEX.encode(ScriptBuilder.createOutputScript(owner).getProgram()),
                    owner.toBase58() };
        }
        Sha256Hash txHash = stake.getTxHash();
        if (txHash == null) {
            Block block = store.get(stake.getBlockHash());
            if (block != null && !block.getTransactions().isEmpty()) {
                txHash = block.getTransactions().get(0).getHash();
            }
        }
        if (txHash == null) {
            return null;
        }
        // No credentials: use the output the bond set actually recorded, or the
        // STAKE transaction's first BIG output. Never "index 0".
        long bondIndex = recordedBondIndex(stake, txHash, store);
        UTXO bonded = bondIndex >= 0
                ? store.getTransactionOutput(stake.getBlockHash(), txHash, bondIndex)
                : null;
        if (bonded != null && bonded.getScript() != null) {
            return new String[] { Utils.HEX.encode(bonded.getScript().getProgram()), bonded.getAddress() };
        }
        if (stake.getPubkey() != null) {
            Address owner = Address.fromHash160(networkParameters, Utils.sha256hash160(stake.getPubkey()));
            return new String[] {
                    Utils.HEX.encode(ScriptBuilder.createOutputScript(owner).getProgram()),
                    owner.toBase58() };
        }
        return null;
    }

    /** The output index of the validator's bonded DEPOSIT output, or -1. */
    private long recordedBondIndex(StakeRecord stake, Sha256Hash txHash, BlockStoreInterface store)
            throws Exception {
        if (stake.getPubkey() != null) {
            for (net.bigtai.core.StakeBond bond : store.getStakeBonds(stake.getPubkey())) {
                if (txHash.equals(bond.getTxHash())
                        && stake.getBlockHash().equals(bond.getBlockHash())) {
                    return bond.getOutputIndex();
                }
            }
        }
        Block block = store.get(stake.getBlockHash());
        if (block != null && !block.getTransactions().isEmpty()) {
            Transaction tx = block.getTransactions().get(0);
            for (int i = 0; i < tx.getOutputs().size(); i++) {
                if (tx.getOutput(i).getValue().isBIG()) {
                    return i;
                }
            }
        }
        return -1L;
    }

    /**
     * Confirmation-time restore: the slashing block confirmed, so its refund
     * and reporter mints ride the normal confirm lifecycle. Idempotent. Only
     * flips a mint back to unspent when it was CANCELLED by a prior revert
     * (spent by ZERO_HASH) — a genuinely spent refund is left alone.
     */
    private void confirmSlashingMints(Block block, BlockStoreInterface store) throws Exception {
        for (long idx : new long[] { SLASHING_REFUND_OUTPUT_INDEX, SLASHING_REPORTER_OUTPUT_INDEX,
                SLASHING_SINK_OUTPUT_INDEX }) {
            Sha256Hash mintHash = slashingMintTxHash(block, store);
            UTXO minted = store.getTransactionOutput(block.getHash(), mintHash, idx);
            if (minted != null && minted.getSpenderBlockHash() != null
                    && !minted.getSpenderBlockHash().equals(Sha256Hash.ZERO_HASH)) {
                continue; // genuinely spent — do not resurrect
            }
            store.updateTransactionOutputSpent(block.getHash(), mintHash, idx, false, null);
        }
    }

    /**
     * Reorg revert: the slashing block unconfirmed, so its refund and reporter
     * mints are cancelled (unconfirmed + marked spent so they can never be
     * claimed). A later re-confirmation re-mints via applySlashingConfirmed.
     */
    private void cancelSlashingMints(Block block, BlockStoreInterface store) throws Exception {
        for (long idx : new long[] { SLASHING_REFUND_OUTPUT_INDEX, SLASHING_REPORTER_OUTPUT_INDEX,
                SLASHING_SINK_OUTPUT_INDEX }) {
            store.updateTransactionOutputSpent(block.getHash(), slashingMintTxHash(block, store), idx, true,
                    Sha256Hash.ZERO_HASH);
        }
    }

    public BigInteger getTotalActiveStake(BlockStoreInterface store) throws Exception {
        // Active as of the CURRENT CHAIN epoch: validators that activated within
        // the delay window (activatedEpoch > currentChainEpoch) are excluded.
        return store.getActiveStakeDeposits(
                SlotService.currentChainEpoch(store, networkParameters.getSlotsPerEpoch())).stream()
                .map(StakeService::effectiveBalance)
                .reduce(BigInteger.ZERO, BigInteger::add);
    }

    /**
     * Voluntary exit as a consensus BLOCKTYPE_EXIT block: the validator signs an
     * exit request (proving key ownership) which travels in the block. Every
     * node validates and applies it, so the validator set never diverges via an
     * HTTP-triggered DB write. Exiting validators stay active (and slashable)
     * until the bond is released after the withdrawal delay.
     */
    public void submitExit(byte[] pubkey, byte[] signature, BlockStoreInterface store) throws Exception {
        if (pubkey == null || signature == null || signature.length == 0) {
            throw new IllegalArgumentException("Exit request is missing pubkey or signature");
        }
        // Authenticate the exit request: the signature covers sha256(pubkey ||
        // nonce) with the nonce bound to the CHAIN position (the max confirmed
        // reward chainlength), so it is consensus-verifiable, not wall-clock.
        TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
        long nonce = maxConfirmedReward != null ? maxConfirmedReward.getChainLength() : 0;
        PQKey signer = PQKey.fromPublicOnly(pubkey);
        Sha256Hash msg = Sha256Hash.of(buildExitMessage(pubkey, nonce, networkParameters));
        if (!PQScriptUtils.verifyPQ(signer.getPublicKeyBytes(), signature, msg)) {
            throw new IllegalArgumentException("Exit request signature is invalid");
        }
        StakeRecord stake = store.getStakeDeposit(pubkey);
        if (stake == null) {
            throw new IllegalArgumentException("No stake deposit for pubkey");
        }
        if (stake.isSlashed()) {
            throw new IllegalStateException("Slashed validators cannot request exit");
        }

        Block head = store.get(maxConfirmedReward.getBlockHash());
        Block b = Block.createBlock(networkParameters, head, head);
        b.setBlockType(BlockType.BLOCKTYPE_EXIT);

        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(EXIT_DATA_CLASS);
        Map<String, Object> data = new HashMap<>();
        data.put("pubkey", Utils.HEX.encode(pubkey));
        data.put("signature", Utils.HEX.encode(signature));
        data.put("nonce", nonce);
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        b.addTransaction(tx);

        blockSaveService.saveBlock(b, store);
        log.info("Exit block proposed for pubkey={}: {}", Utils.HEX.encode(pubkey), b.getHashAsString());
    }

    /**
     * F4 (2026-12-04 review): the exit pre-image is DOMAIN-SEPARATED and
     * chain-bound. Without this a signed exit could be replayed on another
     * chain (L0 ↔ ORDER) that happens to use the same validator key.
     */
    public static byte[] buildExitMessage(byte[] pubkey, long nonce, NetworkParameters params) {
        byte[] domain = "bigtai/exit/v1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String chain = params != null && params.getChainId() != null ? params.getChainId() : "L0";
        byte[] chainBytes = chain.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(
                domain.length + 4 + chainBytes.length + pubkey.length + 8);
        buf.put(domain);
        buf.putInt(chainBytes.length);
        buf.put(chainBytes);
        buf.put(pubkey);
        buf.putLong(nonce);
        return buf.array();
    }

    /** @deprecated chain-unbound; always pass the chain's parameters. */
    @Deprecated
    public static byte[] buildExitMessage(byte[] pubkey, long nonce) {
        return buildExitMessage(pubkey, nonce, null);
    }

    /**
     * Chain EPOCH of a block: the parent beacon's reward chainlength converted
     * to an epoch (chainlength / SLOTS_PER_EPOCH), or 0 for genesis. Used for
     * consensus state transitions (withdrawable epoch) so every node that
     * applies the block derives the SAME value — never the local wall-clock
     * time. THROWS when the position cannot be determined: a state transition
     * that cannot derive its own chain position must not write a value (and
     * would otherwise default to epoch 0, making the bond withdrawable
     * immediately on a mature chain).
     */
    private long chainEpochOf(Block block, BlockStoreInterface store) throws Exception {
        Block parent = store.get(block.getPrevBlockHash());
        if (parent == null) {
            throw new IllegalStateException("Cannot derive chain epoch: parent block is missing");
        }
        if (parent.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                    .parseChecked(parent.getTransactions().get(0).getData());
            if (ri == null) {
                throw new IllegalStateException("Cannot derive chain epoch: parent reward info is unparseable");
            }
            return ri.getChainlength() / networkParameters.getSlotsPerEpoch();
        }
        if (parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
            return 0;
        }
        throw new IllegalStateException("Cannot derive chain epoch: parent is not a beacon or genesis");
    }

    /** H-6: pre-image of a STAKE/EXIT lifecycle container, keyed by block hash. */
    public static final String STAKE_PREIMAGE_SERVICE = "pospreimg";

    /** Record the validator's lifecycle BEFORE this container changes it. */
    private static void recordLifecyclePreimage(Block block, StakeRecord stake, BlockStoreInterface store) {
        if (block == null || stake == null || stake.getPubkey() == null) {
            return;
        }
        String key;
        try {
            key = Utils.HEX.encode(block.getHash().getBytes());
        } catch (Exception unhashable) {
            // A bare test/legacy container may not have a header hash yet; the
            // live path always has a persisted block. Never fail the transition
            // for an unhashable fixture, but a real store failure below aborts.
            return;
        }
        try {
            if (store.getPosState(STAKE_PREIMAGE_SERVICE, key) != null) {
                return; // first application owns the pre-image
            }
            String value = stake.isSlashed() + "|" + stake.isExiting() + "|" + stake.getWithdrawableEpoch();
            store.savePosState(STAKE_PREIMAGE_SERVICE, key,
                    value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // F2: the pre-image is the only exact undo of the lifecycle change.
            // Swallowing a failed write let the transition commit and the
            // unwind later operate from a missing/corrupted pre-image.
            throw new net.bigtai.server.data.TransientCheckException(
                    "Could not record stake pre-image", e);
        }
    }

    /**
     * Restore the lifecycle recorded by {@code block}, if any. Returns false when
     * this block has no pre-image (legacy row / already reverted).
     */
    private static boolean restoreLifecyclePreimage(Block block, byte[] pubkey, BlockStoreInterface store) {
        if (block == null || pubkey == null) {
            return false;
        }
        String key;
        try {
            key = Utils.HEX.encode(block.getHash().getBytes());
        } catch (Exception unhashable) {
            return false;
        }
        try {
            byte[] raw = store.getPosState(STAKE_PREIMAGE_SERVICE, key);
            if (raw == null) {
                return false;
            }
            String[] parts = new String(raw, java.nio.charset.StandardCharsets.UTF_8).split("\\|", -1);
            if (parts.length != 3) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "malformed stake pre-image");
            }
            store.setStakeLifecycleState(pubkey, Boolean.parseBoolean(parts[0]),
                    Boolean.parseBoolean(parts[1]), Long.parseLong(parts[2]));
            store.deletePosState(STAKE_PREIMAGE_SERVICE, key);
            return true;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // F2: a failed read/restore would otherwise fall back to clearing
            // the whole lifecycle, committing a partial revert.
            throw new net.bigtai.server.data.TransientCheckException(
                    "Could not restore stake pre-image", e);
        }
    }

    /**
     * Consensus application of a BLOCKTYPE_EXIT block: marks the validator as
     * voluntarily exiting with a withdrawable epoch. It is NOT slashed — it
     * keeps its stake (and remains slashable) until the bond is released.
     */
    public void applyExitBlock(Block block, BlockStoreInterface store) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_EXIT || block.getTransactions().isEmpty()) {
            return;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!EXIT_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
        String pubkeyHex = (String) data.get("pubkey");
        if (pubkeyHex == null) {
            return;
        }
        byte[] pubkey = Utils.HEX.decode(pubkeyHex);
        StakeRecord stake = store.getStakeDeposit(pubkey);
        if (stake == null || stake.isSlashed()) {
            return;
        }
        recordLifecyclePreimage(block, stake, store);
        store.updateStakeExit(pubkey, -1L);
        // Record the chain position, never the node-local flag, so the
        // ancestry-derived election set can answer "exited as of the anchor".
        recordExitAt(pubkey, chainPositionOf(block, store), store);
        Long nonce = parseExitNonce(data);
        if (nonce != null) {
            store.savePosState(EXIT_NONCE_SERVICE, pubkeyHex + ":" + nonce, block.getHash().getBytes());
        }
        log.info("Validator exit applied via consensus block {}: pubkey={} (withdrawable set at confirmation)",
                block.getHashAsString(), pubkeyHex);
    }

    /**
     * Confirm-time variant: sets the withdrawable epoch from the CONFIRMING
     * beacon's chain epoch (passed in), which is fixed once confirmed, current,
     * and not chosen by the submitter. Always overwrites (see
     * applySlashingConfirmed).
     */
    public void applyExitConfirmed(Block block, long chainEpoch, BlockStoreInterface store) throws Exception {
        applyExitConfirmed(block, chainEpoch, null, -1L, store);
    }

    /**
     * STK-N15: confirm-time exit with the confirming beacon's PARENT position.
     * The withdrawn epoch is derived from that position's epoch, and the branch
     * and legacy ledgers record the same position (never the container's own).
     */
    public void applyExitConfirmed(Block block, long chainEpoch, Block confirmingBeacon, long confirmingPosition,
            BlockStoreInterface store) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_EXIT || block.getTransactions().isEmpty()) {
            return;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!EXIT_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
        String pubkeyHex = (String) data.get("pubkey");
        if (pubkeyHex == null) {
            return;
        }
        byte[] pubkey = Utils.HEX.decode(pubkeyHex);
        StakeRecord stake = store.getStakeDeposit(pubkey);
        recordLifecyclePreimage(block, stake, store);
        // Always (re)derived from the confirming beacon (see
        // applySlashingConfirmed): a stale epoch from an unconfirmed beacon must
        // be overwritten on the next confirmation, never frozen.
        if (confirmingBeacon != null && confirmingPosition >= 0) {
            // F4: the branch record/generation is a chain fact. It is written
            // even when this node has no local stake row (a validator that
            // staked on another branch must still be excluded identically on
            // every node), and it never reads the local row's generation.
            recordExitConfirmedAt(pubkey, confirmingPosition, confirmingBeacon.getHash(),
                    branchGenerationForExit(pubkey, confirmingBeacon.getHash(), store), store);
        }
        long slotsForExit = networkParameters.getSlotsPerEpoch();
        // C5: the withdrawable epoch follows the branch-effective exit position
        // (the churn-deferred apply-epoch boundary for a queued EXIT), not the
        // original confirming beacon epoch. The no-beacon legacy overload passes
        // confirmingPosition = -1 and keeps its explicit chainEpoch argument.
        long effectiveExitEpoch = confirmingPosition >= 0 && slotsForExit > 0
                ? confirmingPosition / slotsForExit : chainEpoch;
        long withdrawableEpoch = effectiveExitEpoch + withdrawalDelayEpochs(slotsForExit);
        store.updateStakeExit(pubkey, withdrawableEpoch);
        log.info("Exit withdrawable set at confirmation: pubkey={}, withdrawable at epoch={}",
                pubkeyHex, withdrawableEpoch);
    }

    /** Reverts an EXIT block on reorg: the validator is no longer exiting. */
    public void revertExitBlock(Block block, BlockStoreInterface store) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_EXIT || block.getTransactions().isEmpty()) {
            return;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!EXIT_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
        String pubkeyHex = (String) data.get("pubkey");
        if (pubkeyHex == null) {
            return;
        }
        byte[] pubkey = Utils.HEX.decode(pubkeyHex);
        StakeRecord stake = store.getStakeDeposit(pubkey);
        if (stake != null) {
            // H-6: restore the state from BEFORE this EXIT (a duplicate EXIT
            // must not wipe the earlier one's exiting/withdrawable values).
            // Fall back to the legacy clear only when no pre-image exists.
            if (!restoreLifecyclePreimage(block, pubkey, store)) {
                store.clearStakeExit(pubkey);
            }
        }
        // Drop the chain-position row too: otherwise the ancestry view would keep
        // excluding a validator whose EXIT the chain no longer contains.
        clearExitAt(pubkey, store);
        // 2026-12-21 item 33: release the nonce so a reorged-out exit can be
        // replayed on the winning branch.
        try {
            Long nonce = parseExitNonce(data);
            if (nonce != null) {
                byte[] row = store.getPosState(EXIT_NONCE_SERVICE, pubkeyHex + ":" + nonce);
                if (row != null && block.getHash().equals(Sha256Hash.wrap(row))) {
                    store.deletePosState(EXIT_NONCE_SERVICE, pubkeyHex + ":" + nonce);
                }
            }
        } catch (Exception ignore) {
            // best effort: a stale row only makes a replay Invalid
        }
        log.info("Reorg: reverted exit for pubkey={} (block {})", pubkeyHex, block.getHashAsString());
    }

    /**
     * Clears the withdrawable epoch of the validator identified by a SLASHING or
     * EXIT block. Used when the block's referencing beacon is unconfirmed: the
     * epoch must become pending again so it is re-derived on re-confirmation
     * (and never stuck from a stale beacon).
     */
    public void clearWithdrawableForBlock(Block block, BlockStoreInterface store) throws Exception {
        byte[] pubkey = null;
        if (block.getBlockType() == BlockType.BLOCKTYPE_SLASHING && !block.getTransactions().isEmpty()) {
            Transaction tx = block.getTransactions().get(0);
            if (SLASHING_DATA_CLASS.equals(tx.getDataClassName()) && tx.getData() != null) {
                @SuppressWarnings("unchecked")
                Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
                pubkey = slashingEvidencePubkey(data, block, store);
            }
        } else if (block.getBlockType() == BlockType.BLOCKTYPE_EXIT && !block.getTransactions().isEmpty()) {
            Transaction tx = block.getTransactions().get(0);
            if (EXIT_DATA_CLASS.equals(tx.getDataClassName()) && tx.getData() != null) {
                @SuppressWarnings("unchecked")
                Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
                String pubkeyHex = (String) data.get("pubkey");
                if (pubkeyHex != null) {
                    pubkey = Utils.HEX.decode(pubkeyHex);
                }
            }
        }
        if (pubkey != null) {
            store.clearStakeWithdrawable(pubkey);
            log.info("Withdrawable reset to pending for pubkey={} (beacon unconfirmed)",
                    Utils.HEX.encode(pubkey));
        }
    }

    /**
     * Branch-aware withdrawal release. The confirming beacon is mandatory: the
     * candidate set and its release schedule come solely from that branch's
     * immutable fold facts, never from local stake rows or a tip marker.
     */
    public void processWithdrawalsForConfirmingBeacon(long currentEpoch, Block confirmingBeacon,
            BlockStoreInterface store) throws Exception {
        if (confirmingBeacon == null || confirmingBeacon.getHash() == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "withdrawal release requires a confirming beacon branch context");
        }
        if (currentEpoch < 0) {
            processWithdrawals(currentEpoch, confirmingBeacon, store);
            return;
        }
        processWithdrawalsUpTo(currentEpoch, confirmingBeacon, store);
    }

    /**
     * Catch up every scheduled tranche between the earliest still-pending
     * release epoch and {@code safeEpoch} in order. Each epoch keeps its own
     * churn-capped branch marker, so a skipped/finality-jumped node never
     * releases several epochs' tranches in one epoch while still converging
     * with a node that advanced every epoch.
     *
     * <p>The branch fold is computed ONCE per call and epochs with no pending
     * candidates are skipped. The previous implementation walked every epoch
     * from 0 and rebuilt the full ancestry fold per epoch on every beacon,
     * which made confirmation O(epochs × ancestry) — minutes per block once a
     * chain reached a few hundred epochs, while also writing empty per-beacon
     * markers for every epoch. Skipping an empty epoch is consensus-neutral:
     * its deterministic release set is empty and recomputes to empty on replay.
     */
    private void processWithdrawalsUpTo(long safeEpoch, Block confirmingBeacon,
            BlockStoreInterface store) throws Exception {
        if (safeEpoch < 0) {
            return;
        }
        AncestryFold fold = branchFold(confirmingBeacon, store);
        AncestryFold.Derived derived = fold.derive(store);
        List<StakeRecord> pending = foldWithdrawalCandidates(fold, derived, confirmingBeacon, safeEpoch, store);
        if (pending == null || pending.isEmpty()) {
            ensureEmptyWithdrawalEpochMarker(safeEpoch, confirmingBeacon, store);
            return;
        }
        long start = safeEpoch;
        for (StakeRecord candidate : pending) {
            if (candidate != null && candidate.getWithdrawableEpoch() >= 0) {
                start = Math.min(start, candidate.getWithdrawableEpoch());
            }
        }
        long remaining = pending.size();
        for (long epoch = Math.max(0L, start); epoch <= safeEpoch && remaining > 0; epoch++) {
            remaining -= processWithdrawals(epoch, confirmingBeacon, store, fold, derived);
        }
        ensureEmptyWithdrawalEpochMarker(safeEpoch, confirmingBeacon, store);
    }

    /** Record the epoch's deterministic empty release set if no tranche ran there. */
    private static void ensureEmptyWithdrawalEpochMarker(long epoch, Block confirmingBeacon,
            BlockStoreInterface store) throws Exception {
        String key = "relb_" + confirmingBeacon.getHash() + "_" + epoch;
        if (store.getPosState(WITHDRAW_SERVICE, key) == null) {
            store.savePosState(WITHDRAW_SERVICE, key, new byte[0]);
        }
    }

    private void processWithdrawals(long currentEpoch, Block confirmingBeacon,
            BlockStoreInterface store) throws Exception {
        if (confirmingBeacon == null || confirmingBeacon.getHash() == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "withdrawal release requires a confirming beacon branch context");
        }
        AncestryFold fold = branchFold(confirmingBeacon, store);
        processWithdrawals(currentEpoch, confirmingBeacon, store, fold, fold.derive(store));
    }

    private int processWithdrawals(long currentEpoch, Block confirmingBeacon,
            BlockStoreInterface store, AncestryFold fold, AncestryFold.Derived derived) throws Exception {
        if (confirmingBeacon == null || confirmingBeacon.getHash() == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "withdrawal release requires a confirming beacon branch context");
        }
        // Exit queue: at most churnLimit validators withdraw per epoch (bounds
        // validator-set churn). Withdrawable deposits are processed in a
        // deterministic order (withdrawable epoch, then pubkey).
        //
        // Item 13 (2026-12-19 review): the cap is derived from the ACTIVE set on
        // the selected branch, not this node's stake table. The table holds
        // rows a node has applied (including ones no branch confirmed) and is
        // missing rows it never replayed, so two nodes could release different
        // tranches for the same epoch.
        List<StakeRecord> releaseCandidates = foldWithdrawalCandidates(fold, derived, confirmingBeacon,
                currentEpoch, store);
        if (releaseCandidates.isEmpty()) {
            return 0;
        }
        long churn = churnLimit(withdrawalActiveCount(confirmingBeacon, currentEpoch, store,
                networkParameters.getSlotsPerEpoch()));
        String branchKey = confirmingBeacon.getHash().toString();
        List<StakeRecord> withdrawable = recordedWithdrawalSet(currentEpoch, releaseCandidates, churn, store,
                branchKey);
        // Both the deterministic set and a replay of a previously recorded
        // branch marker are bounded by the branch's churn limit for this epoch.
        // The marker stays authoritative inside that bound; a legacy marker
        // that over-recorded entries can never release more than churn.
        long cap = churn;
        int released = 0;
        for (StakeRecord stake : withdrawable) {
            if (released >= cap) {
                break;
            }
            // H2/STK-N20: record the TRANCHE epoch at which every bonded outpoint
            // is actually released BEFORE deleting the row. The spend guard must
            // be able to answer "was the recorded tranche reached at the
            // spending block's height?" after the row is gone. A churn-deferred
            // withdrawal is released in a later tranche; recording the nominal
            // withdrawable epoch made the bond spendable before the queue
            // reached it.
            List<net.bigtai.core.StakeBond> liveBonds = store.getStakeBonds(stake.getPubkey());
            // Record the branch-scoped release outcome (identity + minimal legacy
            // row facts), never a pre-release snapshot. Recomputation on reorg
            // comes from the selected branch fold.
            recordWithdrawalReleaseOutcome(confirmingBeacon, currentEpoch, stake, branchKey, store);
            recordBondRelease(stake, currentEpoch, store);
            recordBranchRelease(stake, currentEpoch, confirmingBeacon.getHash(), store);
            // The bonded output is freed: deleting the record makes it
            // spendable again (the bond spend check no longer sees it).
            ValidatorPubkeyStore.remember(stake.getPubkey(), store);
            store.deleteStakeDeposit(stake.getPubkey());
            // C6/C2: the bond set goes with the record. A re-deposit by the same
            // key must start a fresh set, not inherit withdrawn outputs. Mark
            // the rows burned instead of deleting them so an anchor BEFORE the
            // withdrawal can still reconstruct the validator's weight.
            long releaseAt = stake.getWithdrawableEpoch() >= 0 && networkParameters != null
                    ? stake.getWithdrawableEpoch() * networkParameters.getSlotsPerEpoch()
                    : -1L;
            if (liveBonds != null) {
                for (net.bigtai.core.StakeBond bond : liveBonds) {
                    // STK-N30: record the withdrawal's global, final burn identity.
                    // ZERO_HASH means "final, no branch" and is never owned by a
                    // later slash.
                    store.markStakeBondBurned(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex(),
                            releaseAt, Sha256Hash.ZERO_HASH);
                }
            }
            released++;
            log.info("Stake withdrawal processed: pubkey={}, amount={}",
                    Utils.HEX.encode(stake.getPubkey()), stake.getAmount());
        }
        return released;
    }

    /**
     * Active validator count on the confirming beacon's branch at the release
     * epoch. The churn cap is a function of chain state, never of this node's
     * local stake rows; an unreadable active set defers the release.
     */
    private static long withdrawalActiveCount(Block confirmingBeacon, long currentEpoch,
            BlockStoreInterface store, long slotsPerEpoch) {
        try {
            List<StakeRecord> active = SlotService.seatValidatorsForEpoch(currentEpoch,
                    confirmingBeacon.getHash(), store, slotsPerEpoch);
            return active == null ? 0L : active.size();
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "withdrawal active set is not readable for " + confirmingBeacon.getHashAsString(), e);
        }
    }

    /**
     * H2: persist the release epoch of every bonded outpoint of {@code stake}.
     * Idempotent (the epoch is the deterministic tranche), and written before
     * any delete, so a crash leaves the marker (delayed deletes only).
     */
    private static void recordBondRelease(StakeRecord stake, long epoch, BlockStoreInterface store) {
        if (stake == null || stake.getPubkey() == null) {
            return;
        }
        byte[] value = Long.toString(epoch).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try {
            List<net.bigtai.core.StakeBond> bonds = store.getStakeBonds(stake.getPubkey());
            if (bonds != null) {
                for (net.bigtai.core.StakeBond bond : bonds) {
                    if (bond == null || bond.getBlockHash() == null || bond.getTxHash() == null) {
                        continue;
                    }
                    store.savePosState(WITHDRAW_SERVICE,
                            bondReleaseKey(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex()),
                            value);
                }
            }
            // Legacy/genesis rows have no bond set: the guard resolves their
            // deposit at output 0 of the identity block.
            if (stake.getBlockHash() != null && stake.getTxHash() != null) {
                store.savePosState(WITHDRAW_SERVICE,
                        bondReleaseKey(stake.getBlockHash(), stake.getTxHash(), 0), value);
            }
        } catch (Exception e) {
            // The marker is the release fact the spend guard reads. Written
            // BEFORE the row delete, so a failure must abort the release and
            // retry: deleting without it would make the bond spendable early.
            throw new net.bigtai.server.data.TransientCheckException(
                    "bond release marker could not be recorded for pubkey="
                            + Utils.HEX.encode(stake.getPubkey()), e);
        }
    }

    /**
     * Drives the per-epoch release queue on the LIVE confirm path.
     *
     * <p>The release epoch must not be the node's local finality height: two
     * nodes confirming the same blocks at different finality positions would
     * record different {@code rel_<epoch>} markers, and a node that jumped from
     * finality {@code L} to {@code L+2} would never process {@code L+1} at all
     * (second-review K2 residual). Every epoch between the recorded cursor and
     * the caller's safe epoch is therefore processed in order. Each tranche is
     * still a pure function of {@code (epoch, stake table)}, so a node that
     * catches up in one call and one that advanced every epoch release the same
     * set.
     *
     * <p>The cursor is written only AFTER the epoch's tranche (whose
     * {@code rel_<epoch>} marker is written before its deletes), so a crash
     * mid-epoch replays that epoch idempotently instead of skipping it.
     *
     * @param safeEpoch the highest epoch this node may release (the minimum of
     *                  the confirming beacon's chain epoch and the finality
     *                  derived from that beacon's own ancestry — H2)
     */
    /**
     * Releases every epoch up to {@code safeEpoch} from the confirming beacon's
     * branch facts. The beacon is mandatory; a branch-confirming call never
     * inherits another sibling branch's cursor and re-evaluates each epoch's
     * branch-keyed release set idempotently.
     */
    public void processWithdrawalsThrough(long safeEpoch, CasperService casperService,
            Block confirmingBeacon, BlockStoreInterface store) throws Exception {
        if (safeEpoch < 0) {
            return;
        }
        if (confirmingBeacon == null || confirmingBeacon.getHash() == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "withdrawal release requires a confirming beacon branch context");
        }
        processWithdrawalsUpTo(safeEpoch, confirmingBeacon, store);
    }

    private static String withdrawalEpochKey(Sha256Hash beaconHash, long epoch) {
        return WITHDRAW_EPOCH_PREFIX + Utils.HEX.encode(beaconHash.getBytes()) + "_" + epoch;
    }

    private static String bondReleaseKeyFor(net.bigtai.core.StakeBond bond) {
        return bondReleaseKey(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex());
    }

    /**
     * Records the branch-scoped release outcome for one confirming beacon. It
     * carries the released pubkey's identity and minimal legacy row facts (for
     * bondless/genesis rows with no fold generation), never a full pre-release
     * snapshot and never a bond-outpoint undo list.
     */
    private static void recordWithdrawalReleaseOutcome(Block confirmingBeacon, long epoch, StakeRecord stake,
            String branchKey, BlockStoreInterface store) {
        if (confirmingBeacon == null || stake == null || stake.getPubkey() == null) {
            return;
        }
        String key = withdrawalReleaseKey(confirmingBeacon, stake.getPubkey());
        try {
            if (store.getPosState(WITHDRAW_SERVICE, key) != null) {
                return;
            }
            // An immutable branch-position outcome for this confirming
            // beacon: which generation it released and the branch facts of the
            // release. Block-backed rows are replayed from the surviving fold;
            // bondless/genesis/refund-lock rows have no fold generation and use
            // these recorded outcome facts.
            StringBuilder sb = new StringBuilder("v2");
            sb.append('|').append(epoch);
            sb.append('|').append(branchKey == null ? "-" : branchKey);
            sb.append('|').append(generationOf(stake));
            sb.append('|').append(Utils.HEX.encode(stake.getPubkey()));
            sb.append('|').append(stake.getAmount() == null ? "0" : stake.getAmount().toString());
            sb.append('|').append(stake.getWithdrawalCredentials() == null ? "-"
                    : Utils.HEX.encode(stake.getWithdrawalCredentials()));
            sb.append('|').append(stake.getActivatedEpoch());
            sb.append('|').append(stake.getWithdrawableEpoch());
            sb.append('|').append(stake.isExiting());
            sb.append('|').append(stake.isSlashed());
            sb.append('|').append(stake.isRefundLock());
            sb.append('|').append(stake.getBlockHash() == null ? "-"
                    : Utils.HEX.encode(stake.getBlockHash().getBytes()));
            sb.append('|').append(stake.getTxHash() == null ? "-"
                    : Utils.HEX.encode(stake.getTxHash().getBytes()));
            store.savePosState(WITHDRAW_SERVICE, key,
                    sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "withdrawal release outcome could not be recorded for pubkey="
                            + Utils.HEX.encode(stake.getPubkey()), e);
        }
    }

    private List<StakeRecord> foldWithdrawalCandidates(Block confirmingBeacon, long currentEpoch,
            BlockStoreInterface store) throws Exception {
        AncestryFold fold = branchFold(confirmingBeacon, store);
        return foldWithdrawalCandidates(fold, fold.derive(store), confirmingBeacon, currentEpoch, store);
    }

    private List<StakeRecord> foldWithdrawalCandidates(AncestryFold fold, AncestryFold.Derived derived,
            Block confirmingBeacon, long currentEpoch, BlockStoreInterface store) throws Exception {
        List<AncestryFold.Beacon> branchBeacons = fold.beacons();
        Map<String, AncestryFold.BranchGeneration> latest = new java.util.LinkedHashMap<>();
        for (AncestryFold.BranchGeneration g : derived.generations()) {
            latest.put(g.pubkeyHex(), g);
        }
        List<StakeRecord> out = new java.util.ArrayList<>();
        for (AncestryFold.BranchGeneration g : latest.values()) {
            if (g.releaseEpoch() < 0 || g.releaseEpoch() > currentEpoch) {
                continue;
            }
            StakeRecord r = stakeRecordFromGeneration(g, store);
            if (r == null) {
                continue;
            }
            r.setWithdrawableEpoch(g.releaseEpoch());
            r.setExiting(g.exitPosition() >= 0 && g.slashPosition() < 0);
            r.setSlashed(g.slashPosition() >= 0);
            if (branchReleaseRecorded(r, branchBeacons, store, confirmingBeacon.getHash(), currentEpoch)) {
                continue; // already released on this branch
            }
            out.add(r);
        }
        // Slashing refund locks are branch facts too: derive them from the
        // applied branch-scoped SLASHING outcomes on this ancestry, never from
        // whichever local refund-lock rows happen to exist.
        for (StakeRecord lock : branchRefundLocks(fold, store)) {
            if (lock.getWithdrawableEpoch() < 0 || lock.getWithdrawableEpoch() > currentEpoch) {
                continue;
            }
            if (branchReleaseRecorded(lock, branchBeacons, store, confirmingBeacon.getHash(), currentEpoch)) {
                continue;
            }
            out.add(lock);
        }
        return out;
    }

    private static boolean branchReleaseRecorded(StakeRecord candidate, List<AncestryFold.Beacon> beacons,
            BlockStoreInterface store) {
        return branchReleaseRecorded(candidate, beacons, store, null, -1L);
    }

    /**
     * True when this candidate generation already has a release fact on a
     * beacon of the selected branch. When the current confirming beacon itself
     * carries the fact in THIS same epoch, the outcome is still re-applied (a
     * re-confirmed beacon must re-release a row restored by unwind); once the
     * same beacon has a fact from an earlier epoch, the candidate is done.
     */
    private static boolean branchReleaseRecorded(StakeRecord candidate, List<AncestryFold.Beacon> beacons,
            BlockStoreInterface store, Sha256Hash currentAnchor, long currentEpoch) {
        if (candidate == null || candidate.getPubkey() == null || store == null || beacons == null) {
            return false;
        }
        Sha256Hash generation = generationOf(candidate);
        if (generation == null) {
            return false;
        }
        String prefix = BRANCH_RELEASE_PREFIX + Utils.HEX.encode(candidate.getPubkey()) + ":"
                + generation + ":";
        try {
            Map<String, byte[]> rows = store.getPosStateByServicePrefix(WITHDRAW_SERVICE, prefix);
            if (rows == null || rows.isEmpty()) {
                return false;
            }
            for (AncestryFold.Beacon beacon : beacons) {
                if (beacon == null || beacon.hash() == null) {
                    continue;
                }
                byte[] value = rows.get(prefix + beacon.hash());
                if (value == null) {
                    continue;
                }
                long recordedEpoch = -1L;
                try {
                    recordedEpoch = Long.parseLong(
                            new String(value, java.nio.charset.StandardCharsets.UTF_8).trim());
                } catch (Exception ignore) {
                    recordedEpoch = -1L;
                }
                if (currentAnchor != null && currentAnchor.equals(beacon.hash())
                        && recordedEpoch == currentEpoch) {
                    continue; // same epoch being (re)applied on this beacon
                }
                return true;
            }
            for (String key : rows.keySet()) {
                if (key == null || !key.startsWith(prefix)) {
                    continue;
                }
                Sha256Hash anchor;
                try {
                    anchor = Sha256Hash.wrap(key.substring(prefix.length()));
                } catch (Exception ignore) {
                    continue;
                }
                if (ancestryFactContains(beacons, anchor)) {
                    return true;
                }
            }
        } catch (UnsupportedOperationException ignore) {
            return false;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch release facts are not readable", e);
        }
        return false;
    }

    private static boolean ancestryFactContains(List<AncestryFold.Beacon> beacons, Sha256Hash hash) {
        for (AncestryFold.Beacon b : beacons) {
            if (b != null && hash.equals(b.hash())) {
                return true;
            }
        }
        return false;
    }

    private static List<StakeRecord> branchRefundLocks(AncestryFold fold, BlockStoreInterface store) {
        List<StakeRecord> out = new java.util.ArrayList<>();
        java.util.Set<String> seenLocks = new java.util.HashSet<>();
        for (AncestryFold.Beacon beacon : fold.beacons()) {
            if (beacon == null || beacon.hash() == null) {
                continue;
            }
            String prefix = Utils.HEX.encode(beacon.hash().getBytes()) + "|";
            try {
                Map<String, byte[]> rows = store.getPosStateByServicePrefix(SLASH_OUTCOME_SERVICE, prefix);
                if (rows == null) {
                    continue;
                }
                for (Map.Entry<String, byte[]> row : rows.entrySet()) {
                    if (row.getValue() == null) {
                        continue;
                    }
                    SlashOutcomeRecord rec = parseSlashOutcome(
                            new String(row.getValue(), java.nio.charset.StandardCharsets.UTF_8));
                    if (rec == null || !"applied".equals(rec.status()) || !rec.rich()
                            || rec.stake() == null || rec.mintTxHash() == null
                            || rec.seized() == null || rec.penalty() == null) {
                        continue;
                    }
                    BigInteger refund = rec.seized().subtract(rec.penalty());
                    if (refund.signum() <= 0) {
                        continue;
                    }
                    String lockKey = Utils.HEX.encode(rec.mintTxHash().getBytes());
                    if (!seenLocks.add(lockKey)) {
                        continue;
                    }
                    StakeRecord lock = new StakeRecord(rec.mintTxHash().getBytes(), refund,
                            rec.stake().getWithdrawalCredentials());
                    lock.setBlockHash(rec.slashBlockHash());
                    lock.setTxHash(rec.mintTxHash());
                    lock.setActivatedEpoch(-1L);
                    lock.setSlashed(true);
                    lock.setRefundLock(true);
                    lock.setWithdrawableEpoch(rec.withdrawableEpoch());
                    out.add(lock);
                }
            } catch (UnsupportedOperationException ignore) {
                // minimal fixture store
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "branch slash refund lock facts are not readable", e);
            }
        }
        return out;
    }

    /**
     * Replays the selected branch's stake lifecycle/release state for every
     * validator touched by an unwound block. This is NOT an undo of individual
     * row mutations: the surviving branch fold and its immutable block facts
     * decide the resulting row, lifecycle, bond and release-marker state.
     */
    public void reconcileUnwoundBranchStakeState(java.util.Collection<Block> unconfirmedBlocks,
            BlockStoreInterface store) throws Exception {
        if (unconfirmedBlocks == null || unconfirmedBlocks.isEmpty() || store == null) {
            return;
        }
        java.util.Set<Sha256Hash> unconfirmedHashes = new java.util.HashSet<>();
        java.util.Set<Sha256Hash> removedBeacons = new java.util.HashSet<>();
        Map<String, byte[]> pubkeys = new java.util.LinkedHashMap<>();
        Map<String, StakeRecord> fallbackRecords = new java.util.LinkedHashMap<>();
        List<Block> slashBlocks = new ArrayList<>();
        for (Block block : unconfirmedBlocks) {
            if (block == null || block.getHash() == null) {
                continue;
            }
            unconfirmedHashes.add(block.getHash());
            if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                removedBeacons.add(block.getHash());
                String beaconHex = Utils.HEX.encode(block.getHash().getBytes());
                String prefix = WITHDRAW_RELEASE_PREFIX + beaconHex + "_";
                try {
                    Map<String, byte[]> effects = store.getPosStateByServicePrefix(WITHDRAW_SERVICE, prefix);
                    if (effects != null) {
                        for (String key : effects.keySet()) {
                            if (key == null || !key.startsWith(prefix)) {
                                continue;
                            }
                            String pubHex = key.substring(prefix.length());
                            try {
                                pubkeys.putIfAbsent(pubHex, Utils.HEX.decode(pubHex));
                                byte[] raw = effects.get(key);
                                if (raw != null) {
                                    StakeRecord fallback = parseWithdrawalReleaseEffect(
                                            new String(raw, java.nio.charset.StandardCharsets.UTF_8));
                                    if (fallback != null && fallback.getPubkey() != null) {
                                        fallbackRecords.putIfAbsent(pubHex, fallback);
                                    }
                                }
                            } catch (Exception ignore) {
                                // malformed effect key
                            }
                        }
                    }
                } catch (UnsupportedOperationException ignore) {
                    // no effect index in a minimal fixture store
                }
            } else if (block.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
                slashBlocks.add(block);
                byte[] pubkey = slashingPubkeyOfBlock(block, store);
                if (pubkey != null) {
                    pubkeys.putIfAbsent(Utils.HEX.encode(pubkey), pubkey);
                }
            }
        }
        Sha256Hash anchorHash = survivingBranchAnchor(removedBeacons, store);
        for (Map.Entry<String, byte[]> e : pubkeys.entrySet()) {
            replayBranchStakeState(e.getValue(), anchorHash, unconfirmedHashes,
                    fallbackRecords.get(e.getKey()), store);
        }
        // A slash that is not on the surviving branch has no mint/refund lock
        // in a fresh replay. Reconstruct the absence from the branch, rather
        // than restoring a lifecycle pre-image or clearing another branch's
        // evidence markers.
        for (Block slash : slashBlocks) {
            if (!blockConfirmedOnSurvivingBranch(slash.getHash(), anchorHash, store)) {
                // The winning branch never confirms this container, so a fresh
                // replay has neither its synthetic mint rows nor its lock.
                clearSlashingMintOutputs(slash, store);
            }
        }
        reconcileRefundLocksFromBranch(slashBlocks, anchorHash, store);
    }

    /**
     * Restores the synthetic refund lock rows for every evidence key touched
     * by an unwound SLASHING container from the surviving branch's immutable
     * applied slash outcomes. Competing containers share the evidence-derived
     * mint key, so clearing an abandoned duplicate must leave (or restore) the
     * lock belonging to the surviving applied container, with exactly the
     * fields a fresh replay of that branch derives.
     */
    private void reconcileRefundLocksFromBranch(List<Block> slashBlocks, Sha256Hash anchorHash,
            BlockStoreInterface store) throws Exception {
        if (slashBlocks == null || slashBlocks.isEmpty() || anchorHash == null) {
            return;
        }
        List<StakeRecord> survivingLocks = List.of();
        try {
            survivingLocks = branchRefundLocks(branchFold(anchorHash, store), store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "surviving branch refund locks are not derivable at " + anchorHash, e);
        }
        Map<String, StakeRecord> byKey = new HashMap<>();
        for (StakeRecord lock : survivingLocks) {
            if (lock != null && lock.getPubkey() != null) {
                byKey.put(Utils.HEX.encode(lock.getPubkey()), lock);
            }
        }
        Set<String> keys = new java.util.LinkedHashSet<>();
        for (Block slash : slashBlocks) {
            if (slash == null || slash.getHash() == null) {
                continue;
            }
            try {
                Sha256Hash mint = slashingMintTxHash(slash, store);
                if (mint != null) {
                    keys.add(Utils.HEX.encode(mint.getBytes()));
                }
            } catch (UnsupportedOperationException ignore) {
                // minimal fixture store
            } catch (net.bigtai.server.data.TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "refund lock key is not derivable for " + slash.getHashAsString(), e);
            }
        }
        if (keys.isEmpty()) {
            return;
        }
        List<AncestryFold.Beacon> survivingBeacons = null;
        for (String key : keys) {
            byte[] rawKey = Utils.HEX.decode(key);
            StakeRecord current;
            try {
                current = store.getStakeDeposit(rawKey);
            } catch (UnsupportedOperationException ignore) {
                continue;
            }
            StakeRecord branchLock = byKey.get(key);
            boolean released = false;
            if (branchLock != null) {
                if (survivingBeacons == null) {
                    survivingBeacons = branchFold(anchorHash, store).beacons();
                }
                released = branchReleaseRecorded(branchLock, survivingBeacons, store);
            }
            if (branchLock == null || released) {
                if (current != null && current.isRefundLock()) {
                    store.deleteStakeDeposit(rawKey);
                }
                continue;
            }
            // Replace any branch-local/abandoned owner or stale field with the
            // exact lock fact the surviving branch derives.
            if (current != null) {
                store.deleteStakeDeposit(rawKey);
            }
            store.saveStakeDeposit(branchLock);
        }
    }

    private byte[] slashingPubkeyOfBlock(Block block, BlockStoreInterface store) {
        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return null;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return null;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
            return slashingEvidencePubkey(data, block, store);
        } catch (Exception ignore) {
            return null;
        }
    }

    private static boolean blockConfirmedOnSurvivingBranch(Sha256Hash blockHash, Sha256Hash anchorHash,
            BlockStoreInterface store) {
        if (blockHash == null || anchorHash == null || store == null) {
            return false;
        }
        if (blockHash.equals(anchorHash)) {
            return true;
        }
        try {
            return net.bigtai.server.service.base.SettlementReferences.confirmedOnAncestry(
                    blockHash, anchorHash, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "surviving branch confirmation is not readable for " + blockHash, e);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "surviving branch confirmation is not readable for " + blockHash, e);
        }
    }

    /** Highest confirmed reward block left after ignoring the unwound beacons. */
    private static Sha256Hash survivingBranchAnchor(Set<Sha256Hash> removedBeacons,
            BlockStoreInterface store) throws Exception {
        TXReward tip;
        try {
            tip = store.getMaxConfirmedReward();
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirmed reward tip is not readable during unwind", e);
        }
        Sha256Hash cursor = tip == null ? null : tip.getBlockHash();
        java.util.Set<Sha256Hash> seen = new java.util.HashSet<>();
        while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor) && seen.add(cursor)) {
            Block block = store.get(cursor);
            if (!removedBeacons.contains(cursor)) {
                if (block == null || block.getBlockType() == BlockType.BLOCKTYPE_INITIAL
                        || block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                    return cursor;
                }
            }
            Sha256Hash next = null;
            if (block != null) {
                if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    return cursor;
                }
                try {
                    net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                            .parseChecked(block.getTransactions().get(0).getData());
                    next = ri == null ? null : ri.getPrevRewardHash();
                } catch (Exception ignore) {
                    next = null;
                }
            }
            if (next == null) {
                try {
                    next = store.getRewardPrevBlockHash(cursor);
                } catch (Exception ignore) {
                    next = null;
                }
            }
            if (next == null || Sha256Hash.ZERO_HASH.equals(next)) {
                break;
            }
            cursor = next;
        }
        return null;
    }

    private void replayBranchStakeState(byte[] pubkey, Sha256Hash anchorHash,
            Set<Sha256Hash> unconfirmedHashes, StakeRecord fallbackRecord,
            BlockStoreInterface store) throws Exception {
        if (pubkey == null) {
            return;
        }
        AncestryFold fold = null;
        AncestryFold.Derived derived = null;
        AncestryFold.BranchGeneration latest = null;
        if (anchorHash != null) {
            // The surviving anchor may be physically pruned; branch facts alone
            // rebuild the same fold, so pruning cannot change an unwind verdict.
            fold = branchFold(anchorHash, store);
            derived = fold.derive(store);
            String pubHex = Utils.HEX.encode(pubkey);
            for (AncestryFold.BranchGeneration g : derived.generations()) {
                if (pubHex.equals(g.pubkeyHex())) {
                    latest = g;
                }
            }
        }
        StakeRecord current = store.getStakeDeposit(pubkey);
        String pubHex = Utils.HEX.encode(pubkey);
        // A slashing-refund lock has no STAKE generation. It is a branch fact
        // from the applied SLASHING outcomes; reconcile it directly from those
        // facts instead of keeping whichever local lock row exists.
        if ((current != null && current.isRefundLock())
                || (fallbackRecord != null && fallbackRecord.isRefundLock())) {
            StakeRecord branchLock = null;
            if (fold != null) {
                for (StakeRecord lock : branchRefundLocks(fold, store)) {
                    if (lock != null && lock.getPubkey() != null
                            && pubHex.equals(Utils.HEX.encode(lock.getPubkey()))) {
                        branchLock = lock;
                        break;
                    }
                }
            }
            if (branchLock == null || (fold != null && branchReleaseRecorded(branchLock, fold.beacons(), store))) {
                if (current != null) {
                    store.deleteStakeDeposit(pubkey);
                }
            } else if (current == null) {
                store.saveStakeDeposit(branchLock);
            }
            return;
        }
        if (latest == null) {
            if (current == null && fallbackRecord != null) {
                // Bondless/genesis/refund-lock row: no STAKE generation exists
                // to replay from the fold. The confirming beacon's immutable
                // release outcome carries the row facts.
                store.saveStakeDeposit(fallbackRecord);
                if (fallbackRecord.getBlockHash() != null && fallbackRecord.getTxHash() != null) {
                    deleteBondReleaseMarker(fallbackRecord.getBlockHash(), fallbackRecord.getTxHash(),
                            0, store);
                }
            } else if (current != null && !isGenesisSeed(current)) {
                List<net.bigtai.core.StakeBond> orphanBonds = store.getStakeBondsIncludingBurned(pubkey);
                store.deleteStakeDeposit(pubkey);
                if (orphanBonds != null) {
                    for (net.bigtai.core.StakeBond bond : orphanBonds) {
                        if (bond == null || bond.getBlockHash() == null || bond.getTxHash() == null) {
                            continue;
                        }
                        deleteBondReleaseMarker(bond.getBlockHash(), bond.getTxHash(),
                                bond.getOutputIndex(), store);
                    }
                }
                try {
                    store.deleteStakeBondsByPubkey(pubkey);
                } catch (UnsupportedOperationException ignore) {
                    // minimal fixture store
                }
            }
            return;
        }
        StakeRecord releasedCandidate = stakeRecordFromGeneration(latest, store);
        boolean released = anchorHash != null && latest.releaseEpoch() >= 0
                && releasedCandidate != null
                && branchReleaseRecorded(releasedCandidate, fold != null ? fold.beacons() : List.of(), store);
        long slots = networkParameters != null ? Math.max(1L, networkParameters.getSlotsPerEpoch()) : 0L;
        StakeRecord record = stakeRecordFromGeneration(latest, store);
        if (record != null) {
            boolean slashed = latest.slashPosition() >= 0;
            boolean exiting = latest.exitPosition() >= 0 && !slashed;
            long withdrawable = latest.withdrawableEpoch();
            if (withdrawable < 0 && slots > 0 && (slashed || exiting)) {
                long pos = slashed ? latest.slashPosition() : latest.exitPosition();
                withdrawable = pos / slots + withdrawalDelayEpochs(slots);
            }
            record.setSlashed(slashed);
            record.setExiting(exiting);
            record.setWithdrawableEpoch(withdrawable);
        } else if (current != null) {
            record = current;
        }
        ensureGenerationBonds(pubkey, derived, latest, store);
        List<net.bigtai.core.StakeBond> bonds = store.getStakeBondsIncludingBurned(pubkey);
        if (released) {
            if (current != null) {
                store.deleteStakeDeposit(pubkey);
            }
            long releaseAt = slots > 0 && latest.releaseEpoch() >= 0
                    ? latest.releaseEpoch() * slots : -1L;
            if (bonds != null) {
                for (net.bigtai.core.StakeBond bond : bonds) {
                    if (bond == null || bond.getBlockHash() == null || bond.getTxHash() == null) {
                        continue;
                    }
                    clearAllBurnMarkers(bond, store);
                    store.markStakeBondBurned(bond.getBlockHash(), bond.getTxHash(),
                            bond.getOutputIndex(), releaseAt, Sha256Hash.ZERO_HASH);
                    saveBondReleaseMarker(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex(),
                            latest.releaseEpoch(), store);
                }
            }
            if (record != null && record.getBlockHash() != null && record.getTxHash() != null) {
                saveBondReleaseMarker(record.getBlockHash(), record.getTxHash(), 0,
                        latest.releaseEpoch(), store);
            }
        } else {
            if (record != null) {
                store.deleteStakeDeposit(pubkey);
                store.saveStakeDeposit(record);
                store.setStakeLifecycleState(pubkey, record.isSlashed(), record.isExiting(),
                        record.getWithdrawableEpoch());
            }
            if (bonds != null) {
                for (net.bigtai.core.StakeBond bond : bonds) {
                    if (bond == null || bond.getBlockHash() == null || bond.getTxHash() == null) {
                        continue;
                    }
                    clearWithdrawalBurn(bond, store);
                    clearOffBranchBurns(bond, anchorHash, store);
                    deleteBondReleaseMarker(bond.getBlockHash(), bond.getTxHash(),
                            bond.getOutputIndex(), store);
                }
            }
            if (record != null && record.getBlockHash() != null && record.getTxHash() != null) {
                deleteBondReleaseMarker(record.getBlockHash(), record.getTxHash(), 0, store);
            }
        }
        // Re-derive the legacy per-pubkey slash ledger from this branch. The
        // branch-keyed ledger rows of the unwound beacon were already removed by
        // clearBranchLedgersForBeacon; the surviving fold is authoritative.
        if (record != null && latest.slashPosition() >= 0) {
            forceLedgerPosition(SLASH_LEDGER_SERVICE, pubkey, latest.slashPosition(),
                    generationOf(record), store);
        } else {
            store.deletePosState(SLASH_LEDGER_SERVICE, Utils.HEX.encode(pubkey));
        }
    }

    private void ensureGenerationBonds(byte[] pubkey, AncestryFold.Derived derived,
            AncestryFold.BranchGeneration latest, BlockStoreInterface store) throws Exception {
        if (pubkey == null || derived == null || latest == null) {
            return;
        }
        for (Sha256Hash stakeHash : derived.acceptedStakeBlocks()) {
            if (stakeHash == null) {
                continue;
            }
            Block stakeBlock = store.get(stakeHash);
            Sha256Hash txHash = null;
            BigInteger bondAmount = null;
            long outputIndex = -1L;
            if (stakeBlock != null && stakeBlock.getBlockType() == BlockType.BLOCKTYPE_STAKE
                    && stakeBlock.getTransactions() != null && !stakeBlock.getTransactions().isEmpty()) {
                Transaction tx = stakeBlock.getTransactions().get(0);
                if (!STAKE_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
                    continue;
                }
                byte[][] parts;
                try {
                    parts = parseStakeDepositData(tx.getData());
                } catch (IOException e) {
                    continue;
                }
                if (parts.length == 0 || !Arrays.equals(parts[0], pubkey)) {
                    continue;
                }
                Coin amount = null;
                for (int i = 0; i < tx.getOutputs().size(); i++) {
                    TransactionOutput out = tx.getOutput(i);
                    if (out.getValue().isBIG() && out.getValue().getValue().compareTo(MIN_STAKE) >= 0) {
                        amount = out.getValue();
                        outputIndex = i;
                        break;
                    }
                }
                if (amount == null) {
                    continue;
                }
                txHash = tx.getHash();
                bondAmount = amount.getValue();
            } else {
                BranchFacts.ActionFact af = BranchFacts.readAction(stakeHash, store);
                if (af == null || af.kind() != 'S' || af.pubkey() == null
                        || !Arrays.equals(af.pubkey(), pubkey) || af.amount() == null) {
                    continue;
                }
                txHash = af.txHash();
                bondAmount = af.amount();
                outputIndex = af.bondOutputIndex() >= 0 ? af.bondOutputIndex() : 0L;
            }
            if (txHash == null || bondAmount == null
                    || store.getStakeBondByOutput(stakeHash, txHash, outputIndex) != null) {
                continue;
            }
            long activation = stakeHash.equals(latest.originStakeBlock()) ? latest.activationEpoch() : 0L;
            store.saveStakeBond(new net.bigtai.core.StakeBond(stakeHash, txHash, outputIndex,
                    pubkey, bondAmount, activation));
        }
    }

    private static void clearAllBurnMarkers(net.bigtai.core.StakeBond bond, BlockStoreInterface store)
            throws Exception {
        java.util.Set<Sha256Hash> burns = new java.util.LinkedHashSet<>();
        if (bond.getBurnedBy() != null) {
            burns.add(bond.getBurnedBy());
        }
        List<Sha256Hash> rows = store.getStakeBondBurns(bond.getBlockHash(), bond.getTxHash(),
                bond.getOutputIndex());
        if (rows != null) {
            burns.addAll(rows);
        }
        for (Sha256Hash burner : burns) {
            store.clearStakeBondBurnedBy(bond.getBlockHash(), bond.getTxHash(),
                    bond.getOutputIndex(), burner);
        }
    }

    private static void clearWithdrawalBurn(net.bigtai.core.StakeBond bond, BlockStoreInterface store)
            throws Exception {
        if (bond.getBurnedBy() != null && Sha256Hash.ZERO_HASH.equals(bond.getBurnedBy())) {
            store.clearStakeBondBurnedBy(bond.getBlockHash(), bond.getTxHash(),
                    bond.getOutputIndex(), Sha256Hash.ZERO_HASH);
        }
    }

    private static void clearOffBranchBurns(net.bigtai.core.StakeBond bond, Sha256Hash anchorHash,
            BlockStoreInterface store) throws Exception {
        java.util.Set<Sha256Hash> burners = new java.util.LinkedHashSet<>();
        if (bond.getBurnedBy() != null) {
            burners.add(bond.getBurnedBy());
        }
        List<Sha256Hash> rows = store.getStakeBondBurns(bond.getBlockHash(), bond.getTxHash(),
                bond.getOutputIndex());
        if (rows != null) {
            burners.addAll(rows);
        }
        for (Sha256Hash burner : burners) {
            if (burner == null || Sha256Hash.ZERO_HASH.equals(burner)) {
                continue;
            }
            if (!blockConfirmedOnSurvivingBranch(burner, anchorHash, store)) {
                store.clearStakeBondBurnedBy(bond.getBlockHash(), bond.getTxHash(),
                        bond.getOutputIndex(), burner);
            }
        }
    }

    private static void saveBondReleaseMarker(Sha256Hash blockHash, Sha256Hash txHash, long index,
            long epoch, BlockStoreInterface store) {
        try {
            store.savePosState(WITHDRAW_SERVICE, bondReleaseKey(blockHash, txHash, index),
                    Long.toString(epoch).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "bond release marker could not be recorded for " + blockHash + ":" + txHash, e);
        }
    }

    private static void deleteBondReleaseMarker(Sha256Hash blockHash, Sha256Hash txHash, long index,
            BlockStoreInterface store) {
        try {
            store.deletePosState(WITHDRAW_SERVICE, bondReleaseKey(blockHash, txHash, index));
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "bond release marker could not be removed for " + blockHash + ":" + txHash, e);
        }
    }

    private static StakeRecord parseWithdrawalReleaseEffect(String text) {
        if (text == null) {
            return null;
        }
        String[] p = text.split("\\|", -1);
        // v2|epoch|branchKey|generation|pubkey|amount|creds|activated|withdrawable|exiting|slashed|refund|block|tx
        if (p.length < 14 || !"v2".equals(p[0])) {
            return null;
        }
        try {
            byte[] pubkey = Utils.HEX.decode(p[4]);
            StakeRecord r = new StakeRecord(pubkey, new java.math.BigInteger(p[5]),
                    "-".equals(p[6]) ? null : Utils.HEX.decode(p[6]));
            r.setActivatedEpoch(Long.parseLong(p[7]));
            r.setWithdrawableEpoch(Long.parseLong(p[8]));
            r.setExiting(Boolean.parseBoolean(p[9]));
            r.setSlashed(Boolean.parseBoolean(p[10]));
            r.setRefundLock(Boolean.parseBoolean(p[11]));
            r.setBlockHash("-".equals(p[12]) ? null : Sha256Hash.wrap(p[12]));
            r.setTxHash("-".equals(p[13]) ? null : Sha256Hash.wrap(p[13]));
            return r;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The last chain epoch whose tranche was processed, or {@code -1} when this
     * store has never released. A store upgraded from the first fix has only
     * {@code rel_<epoch>} rows: the highest marker is the cursor, so an upgrade
     * does not replay (and re-release) history.
     */
    private long withdrawalCursor(BlockStoreInterface store) throws Exception {
        byte[] raw = store.getPosState(WITHDRAW_SERVICE, WITHDRAW_CURSOR_KEY);
        if (raw != null) {
            try {
                return Long.parseLong(new String(raw, java.nio.charset.StandardCharsets.UTF_8).trim());
            } catch (NumberFormatException e) {
                return -1L;
            }
        }
        long highest = -1L;
        for (String key : store.getPosStateKeysByServicePrefix(WITHDRAW_SERVICE, "rel_")) {
            try {
                highest = Math.max(highest, Long.parseLong(key.substring("rel_".length())));
            } catch (NumberFormatException ignored) {
                // not a release marker
            }
        }
        return highest;
    }

    /**
     * Per-epoch release set (review F-02).
     *
     * <p>
     * On the first call for chain epoch {@code epoch} the deterministic set is
     * recorded under {@code withdraw/rel_<epoch>} BEFORE any row is deleted;
     * every later call replays exactly that set instead of computing a fresh
     * churn tranche. Without this, one bulk confirmation released one tranche
     * while N single confirmations at the same epoch released up to N — a
     * replay-convergence split between nodes.
     *
     * <p>
     * Replay matches a recorded row by pubkey, amount, the deposit BLOCK and
     * its still-current withdrawable epoch. A record already deleted contributes
     * nothing (so a second call releases 0). A re-deposit with the same key and
     * the same amount must NOT be removed by a stale marker: its
     * {@code withdrawableEpoch} is in the future (or its deposit block differs),
     * so it is skipped. The pre-block-hash marker format written by an earlier
     * build is still accepted, with the same epoch/amount guard. A crash after
     * recording can only delay the deletes, never over-release.
     */
    private List<StakeRecord> recordedWithdrawalSet(long epoch, List<StakeRecord> allDeposits, long churn,
            BlockStoreInterface store, String branchKey) throws Exception {
        if (branchKey == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "withdrawal release requires a branch key");
        }
        String key = "relb_" + branchKey + "_" + epoch;
        Map<String, StakeRecord> current = new HashMap<>();
        for (StakeRecord s : allDeposits) {
            if (s != null && s.getPubkey() != null) {
                current.put(Utils.HEX.encode(s.getPubkey()), s);
            }
        }
        byte[] raw = store.getPosState(WITHDRAW_SERVICE, key);
        if (raw == null) {
            List<StakeRecord> chosen = deterministicWithdrawalSet(allDeposits, epoch, churn);
            StringBuilder sb = new StringBuilder();
            for (StakeRecord s : chosen) {
                if (sb.length() > 0) {
                    sb.append(';');
                }
                sb.append(Utils.HEX.encode(s.getPubkey())).append(':').append(s.getAmount())
                        .append(':')
                        .append(s.getBlockHash() != null ? Utils.HEX.encode(s.getBlockHash().getBytes()) : "-");
            }
            byte[] encoded = sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            store.savePosState(WITHDRAW_SERVICE, key, encoded);
            return chosen;
        }
        List<StakeRecord> replay = new java.util.ArrayList<>();
        String text = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        if (!text.isEmpty()) {
            for (String part : text.split(";")) {
                String[] fields = part.split(":", -1);
                if (fields.length < 2 || fields[0].isEmpty()) {
                    continue;
                }
                StakeRecord row = current.get(fields[0]);
                BigInteger amount;
                try {
                    amount = new BigInteger(fields[1]);
                } catch (NumberFormatException e) {
                    continue;
                }
                if (row == null || !amount.equals(row.getAmount())) {
                    continue;
                }
                // Only rows that are actually withdrawable at THIS epoch may be
                // released. This is the guard that keeps a same-key/same-amount
                // re-deposit (with a future withdrawable epoch) alive.
                if (row.getWithdrawableEpoch() < 0 || row.getWithdrawableEpoch() > epoch) {
                    continue;
                }
                // New markers pin the deposit block as well. A missing third
                // field is an old marker: fall back to pubkey+amount+epoch.
                if (fields.length >= 3 && !"-".equals(fields[2]) && !fields[2].isEmpty()) {
                    if (row.getBlockHash() == null
                            || !fields[2].equals(Utils.HEX.encode(row.getBlockHash().getBytes()))) {
                        continue;
                    }
                }
                if (replay.size() >= churn) {
                    break;
                }
                replay.add(row);
            }
        }
        return replay;
    }
}
