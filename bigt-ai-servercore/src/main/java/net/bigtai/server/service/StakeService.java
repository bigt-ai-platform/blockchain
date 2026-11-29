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
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class StakeService {

    private static final Logger log = LoggerFactory.getLogger(StakeService.class);

    public static final BigInteger MIN_STAKE = BigInteger.valueOf(32_000_000_000L);
    /**
     * Cap on the EFFECTIVE balance used for proposer selection, attestation
     * weight, rewards and the justification denominator. Bonds the influence of
     * any single validator (Ethereum's MAX_EFFECTIVE_BALANCE = 32 ETH analog;
     * here 32_000 BIG for a 100 B BIG supply, the same share of supply as
     * 32 ETH / ~120 M ETH). The full bonded amount stays on-chain; only its
     * effective weight is capped.
     */
    public static final BigInteger MAX_EFFECTIVE_BALANCE = MIN_STAKE;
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
     * summed for the correlation penalty. Must be identical on every node; this
     * is a consensus constant, not a tunable.
     */
    public static final long CORRELATION_PENALTY_WINDOW_EPOCHS = 64;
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
    public static final String STAKE_DATA_CLASS = "StakeDeposit";
    public static final String SLASHING_DATA_CLASS = "SlashingProof";
    public static final String EXIT_DATA_CLASS = "ExitRequest";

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
    private long depositActivationEpoch(Block block, BlockStoreInterface store) {
        long depositEpoch;
        try {
            depositEpoch = chainEpochOf(block, store);
        } catch (Exception e) {
            // Parent not a beacon/genesis (e.g. during early sync before the
            // parent chain is available). Fall back to the current confirmed
            // chain epoch; the block's own position is re-derived on
            // confirmation.
            log.debug("Deposit block {} has no beacon parent, using current chain epoch: {}",
                    block.getHashAsString(), e.getMessage());
            depositEpoch = SlotService.currentChainEpoch(store, networkParameters.getSlotsPerEpoch());
        }
        if (depositEpoch <= 0) {
            return 0L; // genesis bootstrap window — activate immediately
        }
        return depositEpoch + MAX_SEED_LOOKAHEAD + 1;
    }

    /** Capped effective balance for a stake amount (bounded influence). */
    public static BigInteger effectiveBalance(BigInteger amount) {
        if (amount == null || amount.signum() <= 0)
            return BigInteger.ZERO;
        return amount.min(MAX_EFFECTIVE_BALANCE);
    }

    /** Capped effective balance of a validator record. */
    public static BigInteger effectiveBalance(StakeRecord stake) {
        return stake == null ? BigInteger.ZERO : effectiveBalance(stake.getAmount());
    }

    /**
     * Serializes {@code pubkey} + {@code withdrawalCredentials} into the STAKE tx
     * payload.
     */
    public static byte[] buildStakeDepositData(byte[] pubkey, byte[] withdrawalCredentials) {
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
            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Parses {@link #buildStakeDepositData}; returns
     * {@code {pubkey, withdrawalCredentials}}.
     */
    public static byte[][] parseStakeDepositData(byte[] data) throws IOException {
        DataInputStream dis = new DataInputStream(new ByteArrayInputStream(data));
        int plen = dis.readInt();
        byte[] pubkey = new byte[plen];
        dis.readFully(pubkey);
        int clen = dis.readInt();
        byte[] creds = null;
        if (clen > 0) {
            creds = new byte[clen];
            dis.readFully(creds);
        }
        return new byte[][] { pubkey, creds };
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
        tx.setData(buildStakeDepositData(depositKey.getPubKey(), withdrawalCredentials));

        Script script = utxo.getScript();
        if (script == null) {
            script = new Script(new byte[0]);
        }
        TransactionInput input = tx.addInput(utxo.getBlockHash(), utxo.getTxHash(), utxo.getIndex(), script);
        Coin stakeOutput = utxo.getValue().subtract(Coin.FEE_DEFAULT);
        tx.addOutput(stakeOutput, depositKey);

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
     * Chain-derived validator-set application: derives a deposit from a
     * (validated) STAKE block and records it in the stake table, then locks the
     * bonded output so the funds are not freely spendable. Supports top-ups:
     * a new STAKE block for an already-deposited pubkey ACCUMULATES its amount.
     * Idempotent (re-save of the same block is a no-op).
     */
    public void applyStakeBlock(Block block, BlockStoreInterface store) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_STAKE || block.getTransactions().isEmpty()) {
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
            log.debug("STAKE block {} has malformed deposit data, skipping: {}",
                    block.getHashAsString(), e.getMessage());
            return;
        }
        byte[] pubkey = parts[0];
        byte[] creds = parts[1];

        ValidatorPubkeyStore.remember(pubkey, store);

        Coin amount = null;
        for (TransactionOutput out : tx.getOutputs()) {
            if (out.getValue().isBIG()) {
                amount = out.getValue();
                break;
            }
        }
        if (amount == null || amount.getValue().compareTo(MIN_STAKE) < 0) {
            return;
        }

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
        long activatedEpoch = depositActivationEpoch(block, store);
        StakeRecord existing = store.getStakeDeposit(pubkey);
        if (existing != null && existing.getBlockHash() != null
                && existing.getBlockHash().equals(block.getHash())) {
            if (existing.getActivatedEpoch() >= 0) {
                return; // this exact block already applied
            }
            // Re-apply after a reorg reverted this block: restore its amount.
            store.updateStakeDepositAmount(pubkey, amount.getValue().longValue(),
                    block.getHash(), tx.getHash(), activatedEpoch);
            log.info("Re-applied stake deposit for pubkey={} amount={} block={}",
                    Utils.HEX.encode(pubkey), amount, block.getHashAsString());
        } else if (existing != null) {
            // Top-up: accumulate onto the existing deposit. The activation epoch
            // is fixed by the FIRST deposit (validator joins then); recomputing
            // it from the top-up block's own chain position would push it into
            // the FUTURE (a late top-up sits at a high chainlength) and
            // deactivate an already-active validator, stalling beacon
            // production. Keep the existing activation.
            long keepActivation = existing.getActivatedEpoch();
            store.updateStakeDepositAmount(pubkey, existing.getAmount().add(amount.getValue()).longValue(),
                    block.getHash(), tx.getHash(), keepActivation);
            log.info("Stake top-up for pubkey={}: now {} (block {})",
                    Utils.HEX.encode(pubkey), existing.getAmount().add(amount.getValue()), block.getHashAsString());
        } else {
            StakeRecord stake = new StakeRecord(pubkey, amount.getValue(), creds);
            stake.setBlockHash(block.getHash());
            stake.setTxHash(tx.getHash());
            stake.setActivatedEpoch(activatedEpoch);
            store.saveStakeDeposit(stake);
            log.info("Applied chain-derived stake deposit for pubkey={} amount={} block={}",
                    Utils.HEX.encode(pubkey), amount, block.getHashAsString());
        }

        lockBondedOutput(block, tx, store);
    }

    /**
     * Marks the deposit output spend-pending so the depositor's wallet treats it as
     * locked.
     */
    private void lockBondedOutput(Block block, Transaction tx, BlockStoreInterface store) throws Exception {
        if (tx.getOutputs().isEmpty()) {
            return;
        }
        TransactionOutput out = tx.getOutput(0);
        if (!out.getValue().isBIG()) {
            return;
        }
        UTXO utxo = new UTXO();
        utxo.setBlockHash(block.getHash());
        utxo.setHash(tx.getHash());
        utxo.setIndex(0);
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
        try {
            Sha256Hash prev = new net.bigtai.core.RewardInfo()
                    .parseChecked(block.getTransactions().get(0).getData()).getPrevRewardHash();
            return store.getRewardChainLength(prev);
        } catch (Exception e) {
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
                long prev = Long.parseLong(new String(existing, java.nio.charset.StandardCharsets.UTF_8).trim());
                if (prev <= chainlength) {
                    return;
                }
            }
            store.savePosState(SLASH_LEDGER_SERVICE, key,
                    Long.toString(chainlength).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.debug("slash ledger write failed for {}: {}", Utils.HEX.encode(pubkey), e.getMessage());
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
            return Long.parseLong(new String(v, java.nio.charset.StandardCharsets.UTF_8).trim()) <= chainlength;
        } catch (Exception e) {
            return false;
        }
    }

    public static byte[] expectedProposerPubkey(long slot, BlockStoreInterface store, long slotsPerEpoch)
            throws Exception {
        List<StakeRecord> validators = SlotService.selectionValidators(slot, store, slotsPerEpoch);
        if (validators.isEmpty()) {
            return null;
        }
        byte[] mix;
        if (net.bigtai.server.service.base.L0ConsensusFixGate.activeEpoch(
                slotsPerEpoch > 0 ? slot / slotsPerEpoch : -1)) {
            // C2: slashing evidence must name the proposer the SAME election
            // names. The boundary epoch of `slot` is in the past, so walking back
            // from the current confirmed tip reaches the same boundary every node
            // holds — unlike the legacy randao/fseed row, which is node-local.
            mix = net.bigtai.server.service.RandaoService.seedForAncestry(confirmedTipBlock(store), slot,
                    slotsPerEpoch, store);
        } else {
            mix = net.bigtai.server.service.RandaoService.selectionMixForSlot(slot, slotsPerEpoch, store);
        }
        long idx = SlotService.selectProposerForSlot(slot, validators, mix);
        if (idx < 0 || idx >= validators.size()) {
            return null;
        }
        return validators.get((int) idx).getPubkey();
    }

    private static byte[] sha256(byte[] in) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(in);
        } catch (Exception e) {
            throw new RuntimeException(e);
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
     * DIFFERENT signed SlotDatas for the SAME slot, both authentic under the
     * elected proposer's key. The signature covers every SlotData field, so the
     * evidence is self-authenticating and cannot be framed onto an honest key.
     */
    public static boolean isProposalEquivocation(net.bigtai.core.SlotData sd1,
            net.bigtai.core.SlotData sd2, byte[] proposerPubkey) {
        if (sd1 == null || sd2 == null || proposerPubkey == null) {
            return false;
        }
        if (sd1.getSlot() != sd2.getSlot()) {
            return false;
        }
        if (sd1.getProposerSignature() == null || sd2.getProposerSignature() == null) {
            return false;
        }
        if (sd1.getMessageHash().equals(sd2.getMessageHash())) {
            return false; // identical content — not an equivocation
        }
        return PQScriptUtils.verifyPQ(proposerPubkey, sd1.getProposerSignature(), sd1.getMessageHash())
                && PQScriptUtils.verifyPQ(proposerPubkey, sd2.getProposerSignature(), sd2.getMessageHash());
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
                    || !PQScriptUtils.verifyPQ(proposer, sd.getProposerSignature(), sd.getMessageHash())) {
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
                    submitProposalSlashing(priorSd, sd, store);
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
     * block carrying the two conflicting signed SlotDatas. Verified locally first
     * (no evidence spam), then validated/applied by every node (see
     * applySlashingBlock).
     */
    public void submitProposalSlashing(net.bigtai.core.SlotData sd1, net.bigtai.core.SlotData sd2,
            BlockStoreInterface store) throws Exception {
        if (sd1 == null || sd2 == null || sd1.getSlot() != sd2.getSlot()) {
            return;
        }
        byte[] proposer = expectedProposerPubkey(sd1.getSlot(), store, networkParameters.getSlotsPerEpoch());
        if (proposer == null || !isProposalEquivocation(sd1, sd2, proposer)) {
            return;
        }
        StakeRecord stake = store.getStakeDeposit(proposer);
        if (stake == null || stake.isSlashed()) {
            return; // nothing to slash / already slashed
        }
        TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
        Block head = store.get(maxConfirmedReward.getBlockHash());
        Block b = Block.createBlock(networkParameters, head, head);
        b.setBlockType(BlockType.BLOCKTYPE_SLASHING);

        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(SLASHING_DATA_CLASS);
        Map<String, Object> data = new HashMap<>();
        data.put("proposal", Boolean.TRUE);
        data.put("slotData1", sd1);
        data.put("slotData2", sd2);
        byte[] reporter = localReporterPubkey();
        if (reporter != null) {
            data.put("reporter", Utils.HEX.encode(reporter));
        }
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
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
        TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
        Block head = store.get(maxConfirmedReward.getBlockHash());
        Block b = Block.createBlock(networkParameters, head, head);
        b.setBlockType(BlockType.BLOCKTYPE_SLASHING);

        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(SLASHING_DATA_CLASS);
        tx.setData(buildSlashingData(att1, att2));
        b.addTransaction(tx);

        blockSaveService.saveBlock(b, store);
        log.info("Slashing block proposed for pubkey={}: {}",
                Utils.HEX.encode(att1.getValidatorPubkey()), b.getHashAsString());
    }

    private byte[] buildSlashingData(AttestationData att1, AttestationData att2) throws Exception {
        Map<String, Object> data = new HashMap<>();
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
        if (block.getBlockType() != BlockType.BLOCKTYPE_SLASHING || block.getTransactions().isEmpty()) {
            return;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
        if (Boolean.TRUE.equals(data.get("proposal"))) {
            // Proposal equivocation: two different signed SlotDatas, same slot,
            // by the elected proposer — verified here by every node.
            net.bigtai.core.SlotData sd1 = Json.jsonmapper().convertValue(data.get("slotData1"),
                    net.bigtai.core.SlotData.class);
            net.bigtai.core.SlotData sd2 = Json.jsonmapper().convertValue(data.get("slotData2"),
                    net.bigtai.core.SlotData.class);
            if (sd1 == null || sd2 == null) {
                return;
            }
            byte[] proposer = expectedProposerPubkey(sd1.getSlot(), store, networkParameters.getSlotsPerEpoch());
            if (proposer == null || !isProposalEquivocation(sd1, sd2, proposer)) {
                return; // forged / unauthenticated proposal proof — ignore
            }
            StakeRecord stake = store.getStakeDeposit(proposer);
            if (stake == null || stake.isSlashed()) {
                return;
            }
            BigInteger penalty = slashingPenalty(stake, block, store);
            store.updateStakeSlashing(proposer, -1L);
            recordSlashAt(proposer, evaluationChainlength(block, store), store);
            confiscateBond(proposer, stake, store);
            mintSlashingRefund(block, proposer, stake, penalty, store);
            mintWhistleblowerReward(block, data, penalty, store);
            log.info("Validator slashed for proposal equivocation via consensus block {}: slot={}",
                    block.getHashAsString(), sd1.getSlot());
            return;
        }
        AttestationData att1 = Json.jsonmapper().convertValue(data.get("attestation1"), AttestationData.class);
        AttestationData att2 = Json.jsonmapper().convertValue(data.get("attestation2"), AttestationData.class);
        if (att1 == null || att2 == null
                || !Arrays.equals(att1.getValidatorPubkey(), att2.getValidatorPubkey())
                || !att1.authentic(networkParameters) || !att2.authentic(networkParameters)) {
            return; // forged / unauthenticated slashing proof — ignore
        }
        boolean doubleVote = SlashingService.isDoubleVote(att1, att2);
        boolean surround = SlashingService.isSurroundVote(att1, att2);
        if (!doubleVote && !surround) {
            return;
        }

        byte[] pubkey = att1.getValidatorPubkey();
        StakeRecord stake = store.getStakeDeposit(pubkey);
        if (stake == null || stake.isSlashed()) {
            return;
        }
        BigInteger penalty = slashingPenalty(stake, block, store);
        store.updateStakeSlashing(pubkey, -1L);
        recordSlashAt(pubkey, evaluationChainlength(block, store), store);
        confiscateBond(pubkey, stake, store);
        mintSlashingRefund(block, pubkey, stake, penalty, store);
        mintWhistleblowerReward(block, data, penalty, store);
        log.info("Validator slashed via consensus block {}: pubkey={} (withdrawable set at confirmation)",
                block.getHashAsString(), Utils.HEX.encode(pubkey));
    }

    /**
     * The validator identified by a slashing payload of EITHER kind
     * (attestation pair or proposal equivocation), or null when it cannot be
     * determined.
     */
    private byte[] slashingEvidencePubkey(Map<String, Object> data, BlockStoreInterface store) {
        try {
            if (data.get("attestation1") != null) {
                AttestationData att1 = Json.jsonmapper().convertValue(data.get("attestation1"),
                        AttestationData.class);
                return att1 != null ? att1.getValidatorPubkey() : null;
            }
            if (data.get("slotData1") != null) {
                net.bigtai.core.SlotData sd1 = Json.jsonmapper().convertValue(data.get("slotData1"),
                        net.bigtai.core.SlotData.class);
                return sd1 != null ? expectedProposerPubkey(sd1.getSlot(), store,
                        networkParameters.getSlotsPerEpoch()) : null;
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    /**
     * Confirm-time variant: sets the withdrawable epoch from the CONFIRMING
     * beacon's chain epoch (passed in), which is fixed once confirmed, current,
     * and not chosen by the submitter. Called by confirmDo alongside the
     * save-time flag application. Always overwrites so the value mirrors the
     * currently-confirmed referencing beacon; a stale value from an unconfirmed
     * beacon is corrected on the next confirmation instead of becoming permanent.
     */
    public void applySlashingConfirmed(Block block, long chainEpoch, BlockStoreInterface store) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_SLASHING || block.getTransactions().isEmpty()) {
            return;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
        byte[] pubkey = slashingEvidencePubkey(data, store);
        if (pubkey == null) {
            return;
        }
        StakeRecord stake = store.getStakeDeposit(pubkey);
        // The record is ALREADY slashed (set at save time). The withdrawable
        // epoch is ALWAYS (re)derived from the confirming beacon: a value left
        // by an unconfirmed beacon must be overwritten on the next confirmation,
        // never frozen by a keep-first guard. Idempotency is the beacon-derived
        // value, not a stored flag.
        if (stake == null) {
            return;
        }
        store.updateStakeSlashing(pubkey, chainEpoch + withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()));
        // The slashing block confirmed: its refund/reporter mints ride the
        // normal confirm lifecycle (restored even after a prior revert), and
        // the refund lock now gets its authoritative withdrawable epoch.
        releaseRefundLockAt(block, chainEpoch, store);
        confirmSlashingMints(block, store);
        log.info("Slash withdrawable set at confirmation: pubkey={}, withdrawable at epoch={}",
                Utils.HEX.encode(pubkey), chainEpoch + withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()));
    }

    /**
     * Reverts a STAKE block on reorg: deactivates the deposit(s) it created so
     * a reorged-out deposit no longer counts as active stake.
     */
    public void revertStakeBlock(Block block, BlockStoreInterface store) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_STAKE) {
            return;
        }
        List<StakeRecord> affected = store.getStakeDepositsByBlockHash(block.getHash());
        for (StakeRecord stake : affected) {
            store.releaseStakeDeposit(stake.getPubkey());
            log.info("Reorg: deactivated stake deposit for pubkey={} (block {})",
                    Utils.HEX.encode(stake.getPubkey()), block.getHashAsString());
        }
    }

    /**
     * Reverts a SLASHING block on reorg: clears the slashed flag so a
     * reorged-out slash does not permanently disable the validator.
     */
    public void revertSlashingBlock(Block block, BlockStoreInterface store) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_SLASHING || block.getTransactions().isEmpty()) {
            return;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
        byte[] evidencePubkey = slashingEvidencePubkey(data, store);
        if (evidencePubkey == null) {
            return;
        }
        // Restore the confiscated bond so a reorged-out slash does not leave
        // the validator permanently penalised.
        StakeRecord stake = store.getStakeDeposit(evidencePubkey);
        if (stake != null && stake.getBlockHash() != null) {
            Sha256Hash txHash = stake.getTxHash();
            if (txHash == null) {
                Block stakeBlock = store.get(stake.getBlockHash());
                if (stakeBlock != null && !stakeBlock.getTransactions().isEmpty()) {
                    txHash = stakeBlock.getTransactions().get(0).getHash();
                }
            }
            if (txHash != null) {
                store.updateTransactionOutputSpent(stake.getBlockHash(), txHash, 0, false, null);
            }
        }
        store.clearStakeSlashing(evidencePubkey);
        // Cancel the refund/reporter mints the slashing block created so they
        // cannot be claimed after the slash is reverted, and drop the refund
        // lock that gated the refund UTXO.
        cancelSlashingMints(block, store);
        deleteRefundLock(block, store);
        log.info("Reorg: un-slashed validator for pubkey={} (block {})",
                Utils.HEX.encode(evidencePubkey), block.getHashAsString());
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
     */
    public void confiscateBond(byte[] pubkey, StakeRecord stake, BlockStoreInterface store) throws Exception {
        if (stake.getBlockHash() == null) {
            return; // legacy locally-seeded deposit without a chain block
        }
        Sha256Hash txHash = stake.getTxHash();
        if (txHash == null) {
            Block block = store.get(stake.getBlockHash());
            if (block != null && !block.getTransactions().isEmpty()) {
                txHash = block.getTransactions().get(0).getHash();
            } else {
                return;
            }
        }
        try {
            store.updateTransactionOutputSpent(stake.getBlockHash(), txHash, 0, true, Sha256Hash.ZERO_HASH);
            log.info("Confiscated bonded stake output for pubkey={}", Utils.HEX.encode(pubkey));
        } catch (Exception e) {
            log.warn("Could not confiscate bonded output for pubkey={}: {}",
                    Utils.HEX.encode(pubkey), e.getMessage());
        }
    }

    /**
     * Whether the correlation-penalty schedule applies at {@code epoch}. Gated
     * by {@code pos.correlationSlashingActivationEpoch} so an already-running L0
     * never re-scores historical slashings: a live chain must set the activation
     * epoch above its current tip before upgrading.
     */
    public boolean isCorrelationSlashingActive(long epoch) {
        long activation = serverConfiguration == null ? 0L
                : serverConfiguration.getCorrelationSlashingActivationEpoch();
        return epoch >= activation;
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
        if (stake == null || stake.getAmount() == null || stake.getAmount().signum() <= 0) {
            return BigInteger.ZERO;
        }
        BigInteger bond = stake.getAmount();
        BigInteger basePenalty = bond.divide(BigInteger.valueOf(SLASH_PENALTY_DIVISOR));
        if (!isCorrelationSlashingActive(chainEpochOrZero(block, store))) {
            return basePenalty;
        }
        try {
            long currentEpoch = chainEpochOf(block, store);
            BigInteger totalEffective = BigInteger.ZERO;
            for (StakeRecord v : store.getActiveStakeDeposits(currentEpoch)) {
                totalEffective = totalEffective.add(effectiveWeight(v));
            }
            if (totalEffective.signum() <= 0) {
                // Nothing else protects the chain: this slash IS the correlated
                // set, so the whole bond is at risk.
                return bond;
            }
            BigInteger slashedWeight = BigInteger.ZERO;
            for (StakeRecord s : store.getAllStakeDeposits()) {
                if (!s.isSlashed() || s.isRefundLock()) {
                    continue; // the refund-lock rows are not validator stake
                }
                if (currentEpoch - slashingEpochOf(s, currentEpoch) > CORRELATION_PENALTY_WINDOW_EPOCHS) {
                    continue;
                }
                slashedWeight = slashedWeight.add(effectiveWeight(s));
            }
            // The validator being slashed right now is still ACTIVE, so it is
            // already in the denominator; it must be added to the numerator.
            slashedWeight = slashedWeight.add(effectiveWeight(stake));
            BigInteger correlated = slashedWeight
                    .multiply(BigInteger.valueOf(CORRELATION_PENALTY_MULTIPLIER))
                    .multiply(bond)
                    .divide(totalEffective);
            return correlated.min(bond).max(basePenalty);
        } catch (Exception e) {
            log.debug("Correlation penalty unavailable at {}: {} (base penalty applied)",
                    block.getHashAsString(), e.getMessage());
            return basePenalty;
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
     * Graded-slash refund: mints the slashed validator's remaining bond
     * (amount - penalty, see {@link #slashingPenalty}) back to them as a
     * STORE-LEVEL UTXO keyed to the slashing block. A plain transaction output
     * on the SLASHING block would break value conservation (the block is not a
     * minting block), so the mint is a store-level reorg-aware write: created
     * (idempotently) when the slashing block is applied, confirmed with the
     * block by {@link #applySlashingConfirmed}, and cancelled by
     * {@link #revertSlashingBlock} on unconfirm.
     *
     * <p>
     * FORCED EXIT: the refund is not spendable on mint. It is registered as a
     * refund-lock record (see {@link #registerRefundLock}) so the bonded-output
     * spend guard rejects it until the withdrawal delay elapses and
     * {@link #processWithdrawals} releases it. Without the lock a slashed
     * validator keeps 15/16 of its bond liquid at the slashing block and can
     * re-stake under a fresh key immediately — the exit would be nominal.
     */
    private void mintSlashingRefund(Block block, byte[] pubkey, StakeRecord stake, BigInteger penalty,
            BlockStoreInterface store) throws Exception {
        BigInteger refund = stake.getAmount().subtract(penalty);
        if (refund.signum() <= 0) {
            return;
        }
        String[] bonded = bondedOutputScript(stake, store);
        if (bonded == null) {
            return;
        }
        UTXO utxo = buildSlashingMintUtxo(block, SLASHING_REFUND_OUTPUT_INDEX, refund,
                Utils.HEX.decode(bonded[0]), bonded[1], store);
        if (utxo != null) {
            store.addUnspentTransactionOutput(List.of(utxo));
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
        Sha256Hash mintHash = slashingMintTxHash(block);
        StakeRecord existing = store.getStakeDeposit(mintHash.getBytes());
        if (existing != null) {
            return; // idempotent: re-apply of the same slashing block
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
    private void releaseRefundLockAt(Block block, long chainEpoch, BlockStoreInterface store) throws Exception {
        StakeRecord lock = store.getStakeDeposit(slashingMintTxHash(block).getBytes());
        if (lock == null) {
            return;
        }
        store.updateStakeSlashing(lock.getPubkey(),
                chainEpoch + withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()));
        log.info("Slashing refund unlocked at confirmation: pubkey={}, withdrawable at epoch={}",
                Utils.HEX.encode(lock.getPubkey()),
                chainEpoch + withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()));
    }

    /** Drops the refund lock on reorg so a reverted slash cannot strand a lock row. */
    private void deleteRefundLock(Block block, BlockStoreInterface store) throws Exception {
        byte[] key = slashingMintTxHash(block).getBytes();
        if (store.getStakeDeposit(key) != null) {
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
    private void mintWhistleblowerReward(Block block, Map<String, Object> data,
            BigInteger penalty, BlockStoreInterface store) throws Exception {
        Object reporterObj = data.get("reporter");
        if (!(reporterObj instanceof String)) {
            return;
        }
        byte[] reporterPubkey;
        try {
            reporterPubkey = Utils.HEX.decode((String) reporterObj);
        } catch (Exception e) {
            return;
        }
        BigInteger reward = penalty.divide(BigInteger.valueOf(WHISTLEBLOWER_REWARD_DIVISOR));
        if (reward.signum() <= 0) {
            return;
        }
        Script reporterScript;
        try {
            reporterScript = ScriptBuilder.createOutputScript(PQKey.fromPublicOnly(reporterPubkey));
        } catch (Exception e) {
            log.warn("Could not build reporter script for slashing block {}: {}",
                    block.getHashAsString(), e.getMessage());
            return;
        }
        String reporterAddress = Address
                .fromHash160(networkParameters, Utils.sha256hash160(reporterPubkey)).toBase58();
        UTXO utxo = buildSlashingMintUtxo(block, SLASHING_REPORTER_OUTPUT_INDEX, reward,
                reporterScript.getProgram(), reporterAddress, store);
        if (utxo != null) {
            store.addUnspentTransactionOutput(List.of(utxo));
            log.info("Whistleblower reward of {} minted to reporter (block {})",
                    reward, block.getHashAsString());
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
        utxo.setHash(slashingMintTxHash(block));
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
     * Deterministic synthetic tx hash for the store-level slashing mints:
     * the slashing PROOF tx hash itself (always available, even on a
     * not-yet-hashed block during tests/sync) so the row is idempotent across
     * re-apply and reorg-revert. The refund/reporter rows are distinguished
     * by their output index.
     */
    private Sha256Hash slashingMintTxHash(Block block) {
        return block.getTransactions().get(0).getHash();
    }

    /** Whether the block is currently confirmed, from its block evaluation. */
    private boolean isBlockConfirmed(Block block, BlockStoreInterface store) throws Exception {
        net.bigtai.core.BlockEvaluation be = store.getBlockEvaluationsByhashs(block.getHash());
        return be != null && be.isConfirmed();
    }

    /**
     * The script program (hex) and address of the bonded deposit output (the
     * validator's P2PKH), or null.
     */
    private String[] bondedOutputScript(StakeRecord stake, BlockStoreInterface store) throws Exception {
        if (stake.getBlockHash() == null) {
            return null;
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
        UTXO bonded = store.getTransactionOutput(stake.getBlockHash(), txHash, 0);
        if (bonded != null && bonded.getScript() != null) {
            return new String[] { Utils.HEX.encode(bonded.getScript().getProgram()), bonded.getAddress() };
        }
        // Fallback: rebuild the P2PKH from the withdrawal credentials.
        if (stake.getWithdrawalCredentials() != null) {
            String addr = Address.fromHash160(networkParameters, stake.getWithdrawalCredentials()).toBase58();
            return new String[] { Utils.HEX.encode(ScriptBuilder
                    .createOutputScript(Address.fromHash160(networkParameters, stake.getWithdrawalCredentials()))
                    .getProgram()), addr };
        }
        return null;
    }

    /**
     * Confirmation-time restore: the slashing block confirmed, so its refund
     * and reporter mints ride the normal confirm lifecycle. Idempotent. Only
     * flips a mint back to unspent when it was CANCELLED by a prior revert
     * (spent by ZERO_HASH) — a genuinely spent refund is left alone.
     */
    private void confirmSlashingMints(Block block, BlockStoreInterface store) throws Exception {
        for (long idx : new long[] { SLASHING_REFUND_OUTPUT_INDEX, SLASHING_REPORTER_OUTPUT_INDEX }) {
            Sha256Hash mintHash = slashingMintTxHash(block);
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
        for (long idx : new long[] { SLASHING_REFUND_OUTPUT_INDEX, SLASHING_REPORTER_OUTPUT_INDEX }) {
            store.updateTransactionOutputSpent(block.getHash(), slashingMintTxHash(block), idx, true,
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
        Sha256Hash msg = Sha256Hash.of(buildExitMessage(pubkey, nonce));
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

    public static byte[] buildExitMessage(byte[] pubkey, long nonce) {
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(pubkey.length + 8);
        buf.put(pubkey);
        buf.putLong(nonce);
        return buf.array();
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
        store.updateStakeExit(pubkey, -1L);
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
        if (stake == null) {
            return;
        }
        // Always (re)derived from the confirming beacon (see
        // applySlashingConfirmed): a stale epoch from an unconfirmed beacon must
        // be overwritten on the next confirmation, never frozen.
        store.updateStakeExit(pubkey, chainEpoch + withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()));
        log.info("Exit withdrawable set at confirmation: pubkey={}, withdrawable at epoch={}",
                pubkeyHex, chainEpoch + withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()));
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
            // Fully clear the exit flag so the record can re-validate its own
            // EXIT block after the unconfirm (updateStakeExit only ever sets it).
            store.clearStakeExit(pubkey);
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
                pubkey = slashingEvidencePubkey(data, store);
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

    public void processWithdrawals(long currentEpoch, BlockStoreInterface store) throws Exception {
        List<StakeRecord> allDeposits = store.getAllStakeDeposits();
        // Exit queue: at most churnLimit validators withdraw per epoch (bounds
        // validator-set churn). Withdrawable deposits are processed in a
        // deterministic order (withdrawable epoch, then pubkey).
        long churn = churnLimit(allDeposits.size());
        List<StakeRecord> withdrawable = allDeposits.stream()
                .filter(s -> s.getWithdrawableEpoch() >= 0 && s.getWithdrawableEpoch() <= currentEpoch)
                .sorted(java.util.Comparator
                        .comparingLong((StakeRecord s) -> s.getWithdrawableEpoch())
                        .thenComparing(s -> Utils.HEX.encode(s.getPubkey())))
                .collect(java.util.stream.Collectors.toList());
        int released = 0;
        for (StakeRecord stake : withdrawable) {
            if (released >= churn) {
                break;
            }
            // The bonded output is freed: deleting the record makes it
            // spendable again (the bond spend check no longer sees it).
            ValidatorPubkeyStore.remember(stake.getPubkey(), store);
            store.deleteStakeDeposit(stake.getPubkey());
            released++;
            log.info("Stake withdrawal processed: pubkey={}, amount={}",
                    Utils.HEX.encode(stake.getPubkey()), stake.getAmount());
        }
        for (StakeRecord stake : allDeposits) {
            if (stake.getWithdrawableEpoch() >= 0 && stake.getWithdrawableEpoch() <= currentEpoch) {
                continue; // already handled above (or deferred by the churn cap)
            }
            // Reconciliation for the save-time application gap: a deposit whose
            // STAKE block was saved but never gained confirmation (orphaned,
            // or its beacon never confirmed) and is stale is deactivated. Both
            // sides are CHAIN positions (the deposit's chain position at the // time its
            // STAKE block was created vs the current position).
            if (stake.getActivatedEpoch() >= 0 && stake.getBlockHash() != null) {
                Block stakeBlock = store.get(stake.getBlockHash());
                if (stakeBlock != null) {
                    try {
                        long depositEpoch = chainEpochOf(stakeBlock, store);
                        if (currentEpoch - depositEpoch > withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch())) {
                            net.bigtai.core.BlockEvaluation be = store
                                    .getBlockEvaluationsByhashs(stake.getBlockHash());
                            if (be == null || !be.isConfirmed()) {
                                store.releaseStakeDeposit(stake.getPubkey());
                                log.info("Deactivated stale unconfirmed stake deposit: pubkey={}, block={}",
                                        Utils.HEX.encode(stake.getPubkey()), stake.getBlockHash());
                            }
                        }
                    } catch (Exception e) {
                        log.debug("Could not verify confirmation for stake block {}: {}",
                                stake.getBlockHash(), e.getMessage());
                    }
                }
            }
        }
    }
}
