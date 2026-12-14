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
        } catch (Exception e) {
            log.warn("Could not record genesis-seed replacement for {}: {}",
                    stakeBlock.getHashAsString(), e.getMessage());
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
        if (amount == null || amount.signum() <= 0)
            return BigInteger.ZERO;
        return amount.min(MAX_EFFECTIVE_BALANCE);
    }

    /** Capped effective balance of a validator record. */
    public static BigInteger effectiveBalance(StakeRecord stake) {
        return stake == null ? BigInteger.ZERO : effectiveBalance(stake.getAmount());
    }

    /**
     * Serializes {@code pubkey} + {@code withdrawalCredentials} + optional
     * proof-of-possession into the STAKE tx payload.
     */
    public static byte[] buildStakeDepositData(byte[] pubkey, byte[] withdrawalCredentials) {
        return buildStakeDepositData(pubkey, withdrawalCredentials, null);
    }

    public static byte[] buildStakeDepositData(byte[] pubkey, byte[] withdrawalCredentials, byte[] proofOfPossession) {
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
     * {@code {pubkey, withdrawalCredentials, proofOfPossession}}.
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
        byte[] proof = null;
        int popLen = dis.available() >= 4 ? dis.readInt() : 0;
        if (popLen > 0) {
            proof = new byte[popLen];
            dis.readFully(proof);
        }
        return new byte[][] { pubkey, creds, proof };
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
        Coin stakeOutput = utxo.getValue().subtract(Coin.FEE_DEFAULT);
        tx.addOutput(stakeOutput, depositKey);

        // H6: prove possession of the validator key over the credentials AND
        // the funding outpoint before the deposit can bind them.
        byte[] proof = depositKey.sign(stakeProofHash(withdrawalCredentials, utxo.getBlockHash(),
                utxo.getTxHash(), utxo.getIndex())).serialize();
        tx.setData(buildStakeDepositData(depositKey.getPubKey(), withdrawalCredentials, proof));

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
        applyStakeBlock(block, store, -1L);
    }

    /**
     * F9 (2026-12-04 review): applies a STAKE block at an explicit activation
     * epoch. A deposit held back by the per-epoch churn queue is applied in a
     * LATER epoch, and its activation delay must run from that apply epoch —
     * otherwise deferral would be cosmetic and the validator would activate
     * immediately.
     */
    public void applyStakeBlock(Block block, BlockStoreInterface store, long activationEpochOverride)
            throws Exception {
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

        // H6: the FIRST deposit fixes the withdrawal credentials, and a top-up
        // may not silently re-point them. Without this, a deposit made under an
        // attacker-chosen creds could be followed by the victim's own top-up
        // while every leak mint and slash refund still paid the attacker.
        StakeRecord existingForCreds = store.getStakeDeposit(pubkey);
        // H6 (2026-12-09 review): a slashed or exited key is retired. Re-staking
        // it would add a bond that the existing slash/withdrawal state never
        // clears (the bond stays locked), and the old evidence could be replayed
        // against the new bond with a different reporter.
        // R-12 (2026-12-15 review): a slashed/exited seed is retired too. The
        // old seed exemption let it re-stake, activate at epoch 0 and escape the
        // slash state forever.
        if (existingForCreds != null && (existingForCreds.isSlashed() || existingForCreds.isExiting())) {
            log.warn("STAKE for slashed/exited key {} rejected (H6)", Utils.HEX.encode(pubkey));
            return;
        }
        if (existingForCreds != null && !isGenesisSeed(existingForCreds)
                && !sameCredentials(existingForCreds.getWithdrawalCredentials(), creds)) {
            log.warn("STAKE top-up for pubkey={} changes withdrawal credentials; rejecting the top-up",
                    Utils.HEX.encode(pubkey));
            return;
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
            return;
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
        StakeRecord existing = store.getStakeDeposit(pubkey);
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
                applyBondToAggregate(pubkey, creds, amount.getValue(), block, tx, seedActivation, existing, store);
            }
        } else if (existing != null && existing.getBlockHash() != null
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
                log.info("Genesis validator seed replaced by its first STAKE block: pubkey={} amount={}",
                        Utils.HEX.encode(pubkey), amount);
                lockBondedOutput(block, tx, outputIndex, store);
                recordStakeActivation(block, pubkey, store);
                return;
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

        lockBondedOutput(block, tx, outputIndex, store);
        recordStakeActivation(block, pubkey, store);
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

    private void applyBondToAggregate(byte[] pubkey, byte[] creds, BigInteger bondAmount, Block block,
            Transaction tx, long activatedEpoch, StakeRecord existing, BlockStoreInterface store)
            throws Exception {
        // INCREMENTAL, not sum(bonds): a pre-activation aggregate may carry value
        // no bond row describes (a genesis base whose identity a legacy top-up
        // already overwrote). Recomputing from the set would silently drop it.
        // Idempotency comes from the caller's newBond guard, not from the sum.
        if (existing == null) {
            StakeRecord stake = new StakeRecord(pubkey, bondAmount, creds);
            stake.setBlockHash(block.getHash());
            stake.setTxHash(tx.getHash());
            stake.setActivatedEpoch(activatedEpoch);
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
            String key = confirmingBeacon == null
                    ? stakeBlock.getHash().toString()
                    : stakeBlock.getHash().toString() + ":" + confirmingBeacon.getHash().toString();
            byte[] existing = store.getPosState(STAKE_CONFIRMATION_SERVICE, key);
            if (existing != null) {
                long prev = Long.parseLong(new String(existing, java.nio.charset.StandardCharsets.UTF_8).trim());
                if (prev <= confirmingChainlength) {
                    return;
                }
            }
            store.savePosState(STAKE_CONFIRMATION_SERVICE, key,
                    Long.toString(confirmingChainlength).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            // S1 (2026-12-17 review): a confirmed deposit must carry the SAME
            // chain-derived, churn-adjusted activation on every node — including
            // a fold-only node that never applied the transition locally. Derive
            // it from the confirming beacon's folded chain, not from a base
            // delay (which would bypass the per-epoch churn queue).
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
                    long activation = AncestryFold.activationFromWindow(stakeBlock.getHash(),
                            confirmingBeacon, store, store.getParams());
                    if (activation >= 0) {
                        store.savePosState(STAKE_ACTIVATION_SERVICE, stakeBlock.getHash().toString(),
                                Long.toString(activation)
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                } catch (net.bigtai.server.data.TransientCheckException e) {
                    throw e;
                } catch (UnsupportedOperationException e) {
                    // A deliberately partial test/proxy store: no chain view, so
                    // there is nothing to derive. Production stores never throw
                    // this.
                    log.debug("stake activation window unsupported for {}: {}",
                            stakeBlock.getHashAsString(), e.getMessage());
                } catch (Exception e) {
                    // 2026-12-21 review item 19: a failed chain read is missing
                    // state, not "no fact". A silent fallback made this node use
                    // apply's activation while peers used the confirmation fact.
                    throw new net.bigtai.server.data.TransientCheckException(
                            "stake activation window failed for " + stakeBlock.getHashAsString(), e);
                }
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

    /** Drop every STAKE-confirmation branch record written by {@code beaconHash}. */
    public static void clearStakeConfirmationsForBeacon(Sha256Hash beaconHash, BlockStoreInterface store) {
        if (beaconHash == null || store == null) {
            return;
        }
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
        net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(blockHash);
        if (evaluation != null && evaluation.isConfirmed()) {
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
        } catch (Exception e) {
            log.debug("slash ledger write failed for {}: {}", Utils.HEX.encode(pubkey), e.getMessage());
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
        } catch (Exception e) {
            log.debug("exit ledger write failed for {}: {}", Utils.HEX.encode(pubkey), e.getMessage());
        }
    }

    /** Remove a withdrawn exit position (the EXIT block was reorged away). */
    public static void clearExitAt(byte[] pubkey, BlockStoreInterface store) {
        if (pubkey == null) {
            return;
        }
        try {
            store.deletePosState(EXIT_LEDGER_SERVICE, Utils.HEX.encode(pubkey));
        } catch (Exception e) {
            log.debug("exit ledger delete failed for {}: {}", Utils.HEX.encode(pubkey), e.getMessage());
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
        Sha256Hash generation = currentGeneration(pubkey, store);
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
        Sha256Hash generation = currentGeneration(pubkey, store);
        if (generation == null) {
            return;
        }
        recordBranchPosition(EXIT_LEDGER_SERVICE, pubkey, chainlength, confirmingBeaconHash, generation, store);
        forceLedgerPosition(EXIT_LEDGER_SERVICE, pubkey, chainlength, generation, store);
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
                recordExitConfirmedAt(Utils.HEX.decode(pubkeyHex), position, confirmingBeacon, store);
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
            if (sawBranchRecord) {
                return false;
            }
            return legacy.getAsBoolean();
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash/exit ancestry ledger is not derivable", e);
        }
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
                return null;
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
        if (anchor != null) {
            try {
                Sha256Hash boundary = net.bigtai.server.service.RandaoService
                        .boundaryHashForSnapshot(anchor, slot, slotsPerEpoch, store);
                if (boundary != null && SlotService.chainDomainBoundary(boundary, store, slotsPerEpoch)) {
                    List<StakeRecord> keyed = SlotService.getValidatorSnapshot(epoch - 2, boundary, store,
                            slotsPerEpoch);
                    // N3 (2026-11-30 review): an empty/absent boundary set is a
                    // chain fact, not a reason to read the shared
                    // `validators_<epoch>` row. The shared row is node-local and
                    // can hold a losing branch's set.
                    return keyed != null ? keyed : new java.util.ArrayList<>();
                }
            } catch (net.bigtai.server.data.TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                if (e instanceof net.bigtai.exception.BlockStoreException) {
                    // VAL-5 (review 2026-12-05): an unreadable boundary must
                    // defer, not fall back to the node-local shared row.
                    throw new net.bigtai.server.data.TransientCheckException(
                            "evidence boundary snapshot is not readable", e);
                }
                // Fall through to the shared row only when no chain boundary
                // could be resolved at all (cold bootstrap).
            }
        }
        return SlotService.getValidatorSnapshot(epoch - 2, store);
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
            byte[] container = store.getPosState(SLASH_EVIDENCE_SERVICE,
                    EVIDENCE_APPLIED_PREFIX + Utils.HEX.encode(evidence.getBytes()));
            if (container == null || container.length == 0) {
                return false;
            }
            // S2 (2026-12-17 review): the marker names the container that
            // applied it. Trust it only while that container is STILL CONFIRMED;
            // a reorg that unconfirms it (or a revert that failed and left a
            // stale marker) must not block re-proposal on the winning branch.
            net.bigtai.core.BlockEvaluation evaluation = store
                    .getBlockEvaluationsByhashs(Sha256Hash.wrap(container));
            return evaluation != null && evaluation.isConfirmed();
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
            byte[] appliedBytes = store.getPosState(SLASH_EVIDENCE_SERVICE, EVIDENCE_APPLIED_PREFIX + evidenceHex);
            if (appliedBytes != null && betterContainer(block, appliedBytes, store)) {
                // The applied container is WORSE by the decision's ordering
                // (chainlength, then blockHash). A node that received the worse
                // one first would otherwise keep a different winner than a node
                // that received the better one first — "first received" leaking
                // back in. Take over: undo the worse container's effects (its
                // candidate entry stays, so it can be re-promoted) and let this
                // one apply below.
                Block previous = store.get(Sha256Hash.wrap(appliedBytes));
                if (previous != null) {
                    log.info("Better SLASHING container {} takes over {} for evidence {}",
                            block.getHashAsString(), previous.getHashAsString(), evidenceHex);
                    undoAppliedContainer(previous, store, false);
                }
                appliedBytes = null;
            }
            if (appliedBytes != null) {
                net.bigtai.server.service.base.ConsensusFixMetrics.noteDuplicateSlashSkipped();
                log.info("SLASHING block {} carries evidence {} already applied — deterministic no-op",
                        block.getHashAsString(), evidenceHex);
                return;
            }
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
            StakeRecord stake = store.getStakeDeposit(proposer);
            // STK-N31 (2026-12-16 review): a proposal slot is wall-clock, while
            // the deposit position is a chain position. Use the evidence
            // beacons' own reward chainlength.
            long offencePosition = Math.min(evidenceChainlength(b1), evidenceChainlength(b2));
            if (offencePredatesGeneration(block, stake, offencePosition, store)) {
                return; // N6(a): old evidence cannot seize a new generation
            }
            SlashProgress progress = readSlashProgress(block, store);
            // H-10: the penalty is bounded by the value actually seized. A
            // genesis/config seed has no bonded UTXO, so nothing is taken and
            // no penalty/refund/reporter value may be minted.
            finishSlash(block, proposer, stake, progress, data, evidence, burnPosition,
                    confirmingAnchor, deferMints, store);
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
        StakeRecord stake = store.getStakeDeposit(pubkey);
        if (stake == null) {
            // 2026-12-22 review item 1: a validator that exited and withdrew
            // after the offence has no row, but the bond generation is already
            // released on the confirming ancestry. The slash is then a
            // deterministic no-op WITH an applied marker; throwing here halted
            // every node forever. Keep the transient only when no release can be
            // derived.
            long anchorChainlength = -1L;
            if (confirmingAnchor != null) {
                try {
                    anchorChainlength = store.getRewardChainLength(confirmingAnchor);
                } catch (Exception e) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "slashing anchor position is not readable", e);
                }
            }
            boolean released = confirmingAnchor != null
                    && isExitedOnAncestry(pubkey, confirmingAnchor, anchorChainlength, store);
            if (released) {
                if (evidence != null) {
                    store.savePosState(SLASH_EVIDENCE_SERVICE,
                            EVIDENCE_APPLIED_PREFIX + Utils.HEX.encode(evidence.getBytes()),
                            block.getHash().getBytes());
                }
                log.info("SLASHING evidence for already-withdrawn validator {} is a no-op",
                        Utils.HEX.encode(pubkey));
                return;
            }
            throw new net.bigtai.server.data.TransientCheckException(
                    "stake row for slashing evidence is not available: " + Utils.HEX.encode(pubkey));
        }
        long slotsPerEpoch = Math.max(1L, networkParameters.getSlotsPerEpoch());
        long offenceEpoch = Math.min(networkParameters.getEpochForSlot(att1.getSlot()),
                networkParameters.getEpochForSlot(att2.getSlot()));
        if (offencePredatesGeneration(block, stake, offenceEpoch * slotsPerEpoch, store)) {
            return; // N6(a): old evidence cannot seize a new generation
        }
        SlashProgress progress = readSlashProgress(block, store);
        finishSlash(block, pubkey, stake, progress, data, evidence, burnPosition,
                confirmingAnchor, deferMints, store);
        log.info("Validator slashed via consensus block {}: pubkey={} (withdrawable set at confirmation)",
                block.getHashAsString(), Utils.HEX.encode(pubkey));
    }

    /**
     * Creates or resumes the slash. At SAVE time the production path defers the
     * penalty and the refund/reporter mint; the first CONFIRMATION (a non-null
     * {@code confirmingAnchor}) computes the penalty at that position and mints.
     * A direct caller with {@code deferMints=false} keeps the legacy immediate
     * mint.
     */
    private void finishSlash(Block block, byte[] pubkey, StakeRecord stake, SlashProgress progress,
            Map<String, Object> data, Sha256Hash evidence, long burnPosition,
            Sha256Hash confirmingAnchor, boolean deferMints, BlockStoreInterface store)
            throws Exception {
        if (progress == null) {
            if (stake == null || stake.isSlashed()) {
                return;
            }
            BigInteger seized = confiscateBond(pubkey, stake, block, burnPosition, store);
            if (deferMints) {
                // STK-N2: the penalty (and therefore the mint value) is only
                // known once the confirming position is known.
                SlashProgress created = saveSlashProgress(block, seized, BigInteger.ZERO, false, store);
                completeSlash(block, pubkey, stake, created, data, evidence, store, false);
                return;
            }
            BigInteger penalty = seized.signum() <= 0 ? BigInteger.ZERO
                    : (confirmingAnchor != null
                            ? slashingPenaltyAt(stake, block, store, confirmingAnchor, burnPosition)
                            : slashingPenalty(stake, block, store));
            if (penalty.compareTo(seized) > 0) {
                penalty = seized;
            }
            SlashProgress created = saveSlashProgress(block, seized, penalty, true, store);
            completeSlash(block, pubkey, stake, created, data, evidence, store, true);
            return;
        }
        if (!progress.minted() && confirmingAnchor != null) {
            BigInteger penalty = stake == null ? BigInteger.ZERO
                    : slashingPenaltyAt(stake, block, store, confirmingAnchor, burnPosition);
            if (penalty.compareTo(progress.seized()) > 0) {
                penalty = progress.seized();
            }
            SlashProgress finalized = saveSlashProgress(block, progress.seized(), penalty, true, store);
            completeSlash(block, pubkey, stake, finalized, data, evidence, store, true);
            return;
        }
        // Retry / already-minted / still-deferred: re-assert state, never mint twice.
        completeSlash(block, pubkey, stake, progress, data, evidence, store, false);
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

    private static SlashProgress readSlashProgress(Block block, BlockStoreInterface store) {
        try {
            byte[] raw = store.getPosState(SLASH_PROGRESS_SERVICE, block.getHash().toString());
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
        SlashProgress progress = new SlashProgress(
                seized == null ? BigInteger.ZERO : seized,
                penalty == null ? BigInteger.ZERO : penalty,
                minted);
        try {
            store.savePosState(SLASH_PROGRESS_SERVICE, block.getHash().toString(),
                    (progress.seized + "|" + progress.penalty + "|" + progress.minted)
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slash progress could not be persisted for " + block.getHashAsString(), e);
        }
        return progress;
    }

    private void completeSlash(Block block, byte[] pubkey, StakeRecord stake, SlashProgress progress,
            Map<String, Object> data, Sha256Hash evidence, BlockStoreInterface store, boolean mint)
            throws Exception {
        if (stake == null) {
            return;
        }
        recordLifecyclePreimage(block, stake, store);
        store.updateStakeSlashing(pubkey, -1L);
        recordSlashAt(pubkey, slashLedgerPosition(block, store), store);
        if (mint) {
            mintSlashingRefund(block, pubkey, stake, progress.seized(), progress.penalty(), store);
            mintWhistleblowerReward(block, data, progress.penalty(), store);
        }
        markEvidenceApplied(block, evidence, store);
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
     * Undoes everything the applying container did, without promoting anything.
     *
     * <p>
     * Shared by the reorg revert and by C5 takeover (a better container arriving
     * after a worse one applied). Returns false when {@code block} is not the
     * applying container: a duplicate or a second offence changed nothing, so
     * nothing may be undone.
     *
     * @param dropCandidates true on revert (the container leaves the ledger);
     *                       false on takeover (it stays a promotable candidate)
     */
    private boolean undoAppliedContainer(Block block, BlockStoreInterface store, boolean dropCandidates)
            throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_SLASHING || block.getTransactions().isEmpty()) {
            return false;
        }
        Map<String, Object> data = slashingData(block);
        byte[] pubkey = slashingEvidencePubkey(data, block, store);
        if (pubkey == null) {
            return false;
        }
        boolean bondModel = stateTransitionActive(block, store);
        Sha256Hash evidence = bondModel ? evidenceHashOf(data, block.getParams()) : null;
        String evidenceHex = evidence == null ? null : Utils.HEX.encode(evidence.getBytes());
        if (evidence != null) {
            if (dropCandidates) {
                store.deletePosState(SLASH_EVIDENCE_SERVICE,
                        EVIDENCE_CANDIDATE_PREFIX + evidenceHex + "_" + block.getHash().toString());
                store.deletePosState(SLASH_EVIDENCE_SERVICE,
                        EVIDENCE_VALIDATOR_PREFIX + Utils.HEX.encode(pubkey) + "_" + block.getHash().toString());
            }
            byte[] applied = store.getPosState(SLASH_EVIDENCE_SERVICE, EVIDENCE_APPLIED_PREFIX + evidenceHex);
            if (applied == null || !java.util.Arrays.equals(applied, block.getHash().getBytes())) {
                return false;
            }
        }
        // Restore the confiscated bond(s): every bonded output was burned, so
        // every one comes back.
        // STK-N1 (2026-12-11 review): read the bonds REGARDLESS of whether the
        // stake row still exists. A validator that withdrew after the slash has
        // no live stake row, but its burned bond rows are still in the table;
        // gating the restore on getStakeDeposit left those bonds burned on this
        // node (spendable on peers) and forked the chain.
        StakeRecord stake = store.getStakeDeposit(pubkey);
        List<net.bigtai.core.StakeBond> bonds = bondModel
                ? store.getStakeBondsIncludingBurned(pubkey) : List.of();
        if (!bonds.isEmpty()) {
            for (net.bigtai.core.StakeBond bond : bonds) {
                // Only a burn this container owns is undone; a leak or
                // withdrawal burn on another branch must stay. Ownership is
                // read from the branch-keyed burn rows, so a stale
                // burned_by value cannot revert another branch's burn.
                boolean ownedByThisSlash = burnOwnedByContainer(bond, block.getHash(), store);
                if (!ownedByThisSlash) {
                    continue;
                }
                // C-6: only un-spend what the slash itself spent (ZERO_HASH);
                // a genuinely spent output must stay spent. C2: the BURN
                // marker is cleared for every row this container owns even if
                // the output row is already gone — otherwise the bond never
                // returns to the live set and the validator is deactivated.
                net.bigtai.core.UTXO spent = store.getTransactionOutput(bond.getBlockHash(),
                        bond.getTxHash(), bond.getOutputIndex());
                if (spent != null && spent.getSpenderBlockHash() != null
                        && net.bigtai.core.Sha256Hash.ZERO_HASH.equals(spent.getSpenderBlockHash())) {
                    store.updateTransactionOutputSpent(bond.getBlockHash(), bond.getTxHash(),
                            bond.getOutputIndex(), false, null);
                }
                if (bond.getBurnedAt() >= 0) {
                    // C2: remove only THIS container's burn; a burn recorded
                    // for the same bond on another branch must stay visible.
                    store.clearStakeBondBurnedBy(bond.getBlockHash(), bond.getTxHash(),
                            bond.getOutputIndex(), block.getHash());
                }
            }
        } else if (stake != null && stake.getBlockHash() != null) {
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
        store.clearStakeSlashing(pubkey);
        // H-6: restore the pre-container lifecycle (a prior EXIT's exiting /
        // withdrawable state included). A promotion re-applies any other
        // still-confirmed slash immediately after this.
        restoreLifecyclePreimage(block, pubkey, store);
        if (evidence != null) {
            store.deletePosState(SLASH_EVIDENCE_SERVICE, EVIDENCE_APPLIED_PREFIX + evidenceHex);
            // The ledger position goes with the slash, or a later EXIT would be
            // evaluated against a slash that no longer exists on this branch.
            store.deletePosState(SLASH_LEDGER_SERVICE, Utils.HEX.encode(pubkey));
        }
        // The refund/reporter mints are cancelled and the refund lock dropped, so
        // they cannot be claimed for a slash that no longer applies.
        cancelSlashingMints(block, store);
        deleteRefundLock(block, store);
        try {
            store.deletePosState(SLASH_PROGRESS_SERVICE, block.getHash().toString());
        } catch (Exception e) {
            log.debug("Could not clear slash progress for {}: {}", block.getHashAsString(), e.getMessage());
        }
        log.info("Un-applied SLASHING container {} for pubkey={}", block.getHashAsString(),
                Utils.HEX.encode(pubkey));
        return true;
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
        Block applied;
        try {
            applied = store.get(Sha256Hash.wrap(appliedBytes));
        } catch (Exception e) {
            return false;
        }
        if (applied == null || !isBlockConfirmed(applied, store)) {
            return true; // stale marker: let the candidate apply
        }
        long candidatePosition = blockPositionOf(candidate, store);
        long appliedPosition = blockPositionOf(applied, store);
        if (candidatePosition != appliedPosition) {
            return candidatePosition < appliedPosition;
        }
        return candidate.getHash().toString().compareTo(applied.getHash().toString()) < 0;
    }

    private static long blockPositionOf(Block block, BlockStoreInterface store) {
        try {
            net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(block.getHash());
            return evaluation == null ? Long.MAX_VALUE : evaluation.getChainlength();
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    /** True when {@code block} is the container that applied its evidence (C5). */
    private boolean isAppliedContainer(Block block, Map<String, Object> data, BlockStoreInterface store)
            throws Exception {
        Sha256Hash evidence = evidenceHashOf(data, block.getParams());
        if (evidence == null) {
            return true; // no identity: legacy semantics, the container owns its own apply
        }
        byte[] applied = store.getPosState(SLASH_EVIDENCE_SERVICE,
                EVIDENCE_APPLIED_PREFIX + Utils.HEX.encode(evidence.getBytes()));
        return applied != null && java.util.Arrays.equals(applied, block.getHash().getBytes());
    }

    /** Records that {@code evidence} applied in {@code block} (C5 ordering). */
    private static void markEvidenceApplied(Block block, Sha256Hash evidence, BlockStoreInterface store)
            throws Exception {
        if (evidence == null) {
            return;
        }
        store.savePosState(SLASH_EVIDENCE_SERVICE,
                EVIDENCE_APPLIED_PREFIX + Utils.HEX.encode(evidence.getBytes()), block.getHash().getBytes());
    }

    /**
     * C5: after the applied container of an evidence hash is reverted, the next
     * container in {@code (chainlength, blockHash)} order becomes the one that
     * applies. This keeps "first confirmed wins" true across a reorg instead of
     * losing the slash entirely until someone re-broadcasts the evidence.
     */
    private void promoteNextEvidenceContainer(Sha256Hash evidence, Block excluded, BlockStoreInterface store)
            throws Exception {
        if (evidence == null) {
            return;
        }
        String evidenceHex = Utils.HEX.encode(evidence.getBytes());
        Object[] best = bestConfirmedCandidate(
                EVIDENCE_CANDIDATE_PREFIX + evidenceHex + "_", excluded == null ? null : excluded.getHash(), store);
        if (best != null) {
            log.info("Promoting competing SLASHING container {} for evidence {}",
                    ((Block) best[0]).getHashAsString(), evidenceHex);
            applyCandidate((Block) best[0], (Long) best[1], store);
        }
    }

    /**
     * C5: a confirmed container carrying a DIFFERENT offence against the same
     * validator takes over when the applying container is reverted.
     *
     * <p>
     * Without this, reverting the one applied container lost the slash entirely
     * even though another confirmed container had already proven a slashable
     * offence against the same validator — the per-evidence index cannot find
     * those.
     */
    private void promoteNextSlashForValidator(byte[] validator, Block excluded, BlockStoreInterface store)
            throws Exception {
        if (validator == null) {
            return;
        }
        String prefix = EVIDENCE_VALIDATOR_PREFIX + Utils.HEX.encode(validator) + "_";
        while (true) {
            Object[] best = bestConfirmedCandidate(prefix, excluded == null ? null : excluded.getHash(), store);
            if (best == null) {
                return;
            }
            Block candidate = (Block) best[0];
            long chainlength = (Long) best[1];
            applyCandidate(candidate, chainlength, store);
            StakeRecord after = store.getStakeDeposit(validator);
            if (after != null && after.isSlashed()) {
                return; // promoted successfully
            }
            // That container was itself a no-op (its evidence already applied
            // elsewhere, or its proof did not apply). Drop it and try the next.
            store.deletePosState(SLASH_EVIDENCE_SERVICE, prefix + candidate.getHash().toString());
            excluded = candidate;
        }
    }

    /** Lowest {@code (chainlength, blockHash)} CONFIRMED candidate under a prefix, or null. */
    private Object[] bestConfirmedCandidate(String prefix, Sha256Hash excluded, BlockStoreInterface store)
            throws Exception {
        Map<String, byte[]> candidates = store.getPosStateByServicePrefix(SLASH_EVIDENCE_SERVICE, prefix);
        Block best = null;
        long bestChainlength = Long.MAX_VALUE;
        String bestHash = null;
        for (String key : candidates.keySet()) {
            String hashHex = key.substring(prefix.length());
            if (excluded != null && hashHex.equals(excluded.toString())) {
                continue;
            }
            Block candidate;
            try {
                candidate = store.get(Sha256Hash.wrap(hashHex));
            } catch (Exception e) {
                continue;
            }
            if (candidate == null) {
                continue;
            }
            long chainlength;
            try {
                net.bigtai.core.BlockEvaluation be = store.getBlockEvaluationsByhashs(candidate.getHash());
                // Only a CONFIRMED container may take over; one on the branch
                // being unwound must not be promoted.
                if (be == null || !be.isConfirmed() || be.getChainlength() < 0) {
                    continue;
                }
                chainlength = be.getChainlength();
            } catch (Exception e) {
                continue;
            }
            int cmp = Long.compare(chainlength, bestChainlength);
            if (cmp < 0 || (cmp == 0 && (bestHash == null || hashHex.compareTo(bestHash) < 0))) {
                best = candidate;
                bestChainlength = chainlength;
                bestHash = hashHex;
            }
        }
        return best == null ? null : new Object[] { best, bestChainlength };
    }

    /** Applies a promoted container and, if it took effect, its confirm-time half. */
    private void applyCandidate(Block candidate, long chainlength, BlockStoreInterface store) throws Exception {
        // STK-N2 (2026-12-12 review): a promoted container is a per-node timing
        // event (it happens when THIS node unwinds the previous winner), so it
        // must not mint from a penalty computed at the container's own parent.
        // Reuse the production save/confirm lifecycle: create deferred progress,
        // then decide the penalty at the position that CONFIRMED this container.
        // The container is already confirmed at `chainlength`; the reward row at
        // that position is the beacon whose RewardInfo referenced it.
        Block confirmingBeacon = confirmedBeaconAt(chainlength, store);
        if (confirmingBeacon == null) {
            // No local confirmation row yet: this is a missing chain fact, not
            // "mint nothing". Retry the batch rather than leave the refund
            // unminted.
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirming beacon at chainlength " + chainlength + " is not available for "
                            + candidate.getHashAsString());
        }
        // STK-N15/N16: the promoted container takes effect at the confirming
        // beacon's PARENT position, the same rule as the live confirm path —
        // including the burn position written by the save half.
        long parentPosition = chainlength > 0 ? chainlength - 1 : -1L;
        if (parentPosition < 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "confirming beacon parent position is not derivable for "
                            + candidate.getHashAsString());
        }
        applySlashingBlockDeferred(candidate, store, parentPosition);
        if (isAppliedContainer(candidate, slashingData(candidate), store)) {
            applySlashingConfirmed(candidate, parentPosition / networkParameters.getSlotsPerEpoch(), store,
                    confirmingBeacon.getHash(), parentPosition);
        }
    }

    /** The reward-chain beacon at {@code chainlength}, or null when not stored. */
    private Block confirmedBeaconAt(long chainlength, BlockStoreInterface store) throws Exception {
        if (chainlength < 0) {
            return null;
        }
        TXReward reward = store.getRewardConfirmedAtHeight(chainlength);
        if (reward == null || reward.getBlockHash() == null) {
            return null;
        }
        Block beacon = store.get(reward.getBlockHash());
        if (beacon == null || beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
            return null;
        }
        return beacon;
    }

    /**
     * The validator identified by a slashing payload of EITHER kind
     * (attestation pair or proposal equivocation), or null when it cannot be
     * determined.
     */
    private byte[] slashingEvidencePubkey(Map<String, Object> data, Block block, BlockStoreInterface store) {
        try {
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
     * Confirm-time variant: sets the withdrawable epoch from the CONFIRMING
     * beacon's chain epoch (passed in), which is fixed once confirmed, current,
     * and not chosen by the submitter. Called by confirmDo alongside the
     * save-time flag application. Always overwrites so the value mirrors the
     * currently-confirmed referencing beacon; a stale value from an unconfirmed
     * beacon is corrected on the next confirmation instead of becoming permanent.
     */
    public void applySlashingConfirmed(Block block, long chainEpoch, BlockStoreInterface store) throws Exception {
        applySlashingConfirmed(block, chainEpoch, store, null, -1L);
    }

    /**
     * STK-N2 confirm-time half with the confirming beacon's ancestry/position.
     * If the save path deferred the penalty, this is where it is decided and the
     * refund/reporter mints are created at that position.
     */
    public void applySlashingConfirmed(Block block, long chainEpoch, BlockStoreInterface store,
            Sha256Hash confirmingAnchor, long confirmingPosition) throws Exception {
        if (block.getBlockType() != BlockType.BLOCKTYPE_SLASHING || block.getTransactions().isEmpty()) {
            return;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
        byte[] pubkey = slashingEvidencePubkey(data, block, store);
        if (pubkey == null) {
            return;
        }
        // C5: only the container that APPLIED the evidence owns the withdrawal
        // schedule. A later duplicate must not move the slash's or the refund
        // lock's withdrawable epoch to its own (later) beacon.
        if (stateTransitionActive(block, store) && !isAppliedContainer(block, data, store)) {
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
        // STK-N2: the save path may have confiscated the bond but deferred the
        // penalty/mint to this confirmation. Decide it at the confirming
        // position (never the container's parent) and mint once.
        SlashProgress progress = readSlashProgress(block, store);
        if (progress != null && !progress.minted() && confirmingAnchor != null) {
            Sha256Hash evidence = stateTransitionActive(block, store)
                    ? evidenceHashOf(data, block.getParams()) : null;
            BigInteger penalty = slashingPenaltyAt(stake, block, store, confirmingAnchor, confirmingPosition);
            if (penalty.compareTo(progress.seized()) > 0) {
                penalty = progress.seized();
            }
            SlashProgress finalized = saveSlashProgress(block, progress.seized(), penalty, true, store);
            completeSlash(block, pubkey, stake, finalized, data, evidence, store, true);
        }
        recordLifecyclePreimage(block, stake, store);
        // STK-N15: the confirmation path owns the slash position. A container may
        // have named its own parent at save time; overwrite the ledger with the
        // confirming beacon's PARENT position, the same value the penalty used.
        if (confirmingAnchor != null && confirmingPosition >= 0) {
            recordSlashConfirmedAt(pubkey, confirmingPosition, confirmingAnchor, store);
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
        byte[] evidencePubkey = slashingEvidencePubkey(data, block, store);
        if (evidencePubkey == null) {
            return;
        }
        boolean bondModel = stateTransitionActive(block, store);
        Sha256Hash evidence = bondModel ? evidenceHashOf(data, block.getParams()) : null;
        if (!undoAppliedContainer(block, store, true)) {
            return;
        }
        // C5: another confirmed container may still prove an offence against
        // this validator. Same evidence first (the exact container ordering the
        // decision names), then a DIFFERENT offence, both in
        // (chainlength, blockHash) order.
        if (evidence != null) {
            promoteNextEvidenceContainer(evidence, block, store);
            StakeRecord afterSameEvidence = store.getStakeDeposit(evidencePubkey);
            if (afterSameEvidence == null || !afterSameEvidence.isSlashed()) {
                promoteNextSlashForValidator(evidencePubkey, block, store);
            }
        }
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
            for (StakeRecord v : store.getActiveStakeDepositsOnAncestry(currentEpoch, anchor)) {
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
                long windowChainlength = CORRELATION_PENALTY_WINDOW_EPOCHS * networkParameters.getSlotsPerEpoch();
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
                    if (currentEpoch - slashingEpochOf(s, currentEpoch) > CORRELATION_PENALTY_WINDOW_EPOCHS) {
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
        StakeRecord lock = store.getStakeDeposit(slashingMintTxHash(block, store).getBytes());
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
        byte[] key = slashingMintTxHash(block, store).getBytes();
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
            store.updateTransactionOutputValue(utxo.getBlockHash(), utxo.getTxHash(), utxo.getIndex(),
                    utxo.getValue().getValue());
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
        net.bigtai.core.BlockEvaluation be = store.getBlockEvaluationsByhashs(block.getHash());
        return be != null && be.isConfirmed();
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
        for (long idx : new long[] { SLASHING_REFUND_OUTPUT_INDEX, SLASHING_REPORTER_OUTPUT_INDEX }) {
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
        for (long idx : new long[] { SLASHING_REFUND_OUTPUT_INDEX, SLASHING_REPORTER_OUTPUT_INDEX }) {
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
        try {
            String key = Utils.HEX.encode(block.getHash().getBytes());
            if (store.getPosState(STAKE_PREIMAGE_SERVICE, key) != null) {
                return; // first application owns the pre-image
            }
            String value = stake.isSlashed() + "|" + stake.isExiting() + "|" + stake.getWithdrawableEpoch();
            store.savePosState(STAKE_PREIMAGE_SERVICE, key,
                    value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            // A bare test/legacy container may not be hashable yet; the live
            // path always has a persisted block. Never fail the transition for
            // a missing pre-image.
            log.debug("Could not record stake pre-image: {}", e.getMessage());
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
        try {
            String key = Utils.HEX.encode(block.getHash().getBytes());
            byte[] raw = store.getPosState(STAKE_PREIMAGE_SERVICE, key);
            if (raw == null) {
                return false;
            }
            String[] parts = new String(raw, java.nio.charset.StandardCharsets.UTF_8).split("\\|", -1);
            if (parts.length != 3) {
                return false;
            }
            store.setStakeLifecycleState(pubkey, Boolean.parseBoolean(parts[0]),
                    Boolean.parseBoolean(parts[1]), Long.parseLong(parts[2]));
            store.deletePosState(STAKE_PREIMAGE_SERVICE, key);
            return true;
        } catch (Exception e) {
            log.debug("Could not restore stake pre-image: {}", e.getMessage());
            return false;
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
        if (stake == null) {
            return;
        }
        recordLifecyclePreimage(block, stake, store);
        // Always (re)derived from the confirming beacon (see
        // applySlashingConfirmed): a stale epoch from an unconfirmed beacon must
        // be overwritten on the next confirmation, never frozen.
        if (confirmingBeacon != null && confirmingPosition >= 0) {
            recordExitConfirmedAt(pubkey, confirmingPosition, confirmingBeacon, store);
        }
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

    public void processWithdrawals(long currentEpoch, BlockStoreInterface store) throws Exception {
        processWithdrawals(currentEpoch, null, store);
    }

    /**
     * STK-3 (review 2026-12-05): when {@code anchorHash} names the finalized
     * boundary of {@code currentEpoch}, the release decision is a function of
     * that ancestry: the deposit must be confirmed there, and the withdrawable
     * epoch is re-derived from the branch-keyed SLASHING/EXIT ledgers. The
     * stored row value is only a legacy fallback when no branch record exists at
     * all, so a slash seen only on a losing branch cannot move the release on
     * one node and not another.
     */
    public void processWithdrawals(long currentEpoch, Sha256Hash anchorHash,
            BlockStoreInterface store) throws Exception {
        List<StakeRecord> allDeposits = store.getAllStakeDeposits();
        // Exit queue: at most churnLimit validators withdraw per epoch (bounds
        // validator-set churn). Withdrawable deposits are processed in a
        // deterministic order (withdrawable epoch, then pubkey).
        //
        // Item 13 (2026-12-19 review): the cap is derived from the ACTIVE set on
        // the anchor's ancestry, not this node's stake table. The table holds
        // rows a node has applied (including ones no branch confirmed) and is
        // missing rows it never replayed, so two nodes could release different
        // tranches for the same epoch.
        long churn;
        if (anchorHash != null) {
            churn = churnLimit(store.getActiveStakeDepositsOnAncestry(currentEpoch, anchorHash).size());
        } else {
            churn = churnLimit(allDeposits.size());
        }
        List<StakeRecord> releaseCandidates = anchorHash != null
                ? branchDerivedCandidates(allDeposits, currentEpoch, anchorHash, store)
                : allDeposits;
        List<StakeRecord> withdrawable = recordedWithdrawalSet(currentEpoch, releaseCandidates, churn, store);
        // The recorded set is authoritative: a replay must not be re-capped by a
        // churn value that shrank as rows were deleted (which would leave part
        // of the epoch's set unreleased on one node but not another).
        long cap = Long.MAX_VALUE;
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
            recordBondRelease(stake, currentEpoch, store);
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
            List<net.bigtai.core.StakeBond> liveBonds = store.getStakeBonds(stake.getPubkey());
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
                                // Latest-review finding 1: seed membership is a
                                // genesis fact. An unconfirmed replacement STAKE
                                // must fall back to the configured seed, not
                                // deactivate the only bootstrap proposer.
                                if (restoreSeedReplacement(stakeBlock, stake, store)) {
                                    log.info("Restored genesis validator seed after an unconfirmed STAKE: "
                                            + "pubkey={}, block={}", Utils.HEX.encode(stake.getPubkey()),
                                            stake.getBlockHash());
                                    continue;
                                }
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
    public void processWithdrawalsThrough(long safeEpoch, BlockStoreInterface store) throws Exception {
        processWithdrawalsThrough(safeEpoch, null, null, store);
    }

    /**
     * STK-3: when the confirming beacon is known, each epoch's release set is
     * read from that epoch's finalized boundary on the beacon's ancestry. A
     * boundary that is not derivable yet defers the whole batch instead of
     * falling back to the tip table.
     */
    public void processWithdrawalsThrough(long safeEpoch, CasperService casperService,
            Block confirmingBeacon, BlockStoreInterface store) throws Exception {
        if (safeEpoch < 0) {
            return;
        }
        long cursor = withdrawalCursor(store);
        long from = cursor < 0 ? 0L : cursor + 1;
        if (from > safeEpoch) {
            return;
        }
        for (long epoch = from; epoch <= safeEpoch; epoch++) {
            Sha256Hash anchor = null;
            if (casperService != null && confirmingBeacon != null) {
                anchor = casperService.boundaryOnAncestry(confirmingBeacon, epoch, store);
                if (anchor == null) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "withdrawal boundary is not derivable at epoch " + epoch);
                }
            }
            processWithdrawals(epoch, anchor, store);
            store.savePosState(WITHDRAW_SERVICE, WITHDRAW_CURSOR_KEY,
                    Long.toString(epoch).getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
    /** STK-3: no branch record at all (legacy row, migration fallback). */
    private static final long NO_BRANCH_RECORD = Long.MIN_VALUE;

    /**
     * STK-3: release candidates as of the finalized anchor. Membership must be
     * confirmed on that ancestry, and the withdrawable epoch comes from the
     * branch-keyed EXIT/SLASH ledgers (the confirming beacon's epoch), not this
     * node's applied row.
     */
    private List<StakeRecord> branchDerivedCandidates(List<StakeRecord> allDeposits, long epoch,
            Sha256Hash anchorHash, BlockStoreInterface store) throws Exception {
        Block anchor = store.get(anchorHash);
        if (anchor == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "withdrawal anchor is not stored: " + anchorHash);
        }
        long anchorChainlength = store.getRewardChainLength(anchorHash);
        if (anchorChainlength < 0) {
            net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                    .parseChecked(anchor.getTransactions().get(0).getData());
            anchorChainlength = ri != null ? ri.getChainlength() : -1L;
        }
        if (anchorChainlength < 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "withdrawal anchor position is not derivable: " + anchorHash);
        }
        long slots = networkParameters.getSlotsPerEpoch();
        long delay = withdrawalDelayEpochs(slots);
        List<StakeRecord> out = new java.util.ArrayList<>();
        for (StakeRecord row : allDeposits) {
            if (row == null || row.getPubkey() == null) {
                continue;
            }
            if (row.isRefundLock()) {
                // Review of d843bc856: a slashing-refund lock is not a
                // validator deposit, and its withdrawable epoch was fixed at
                // the slashing container's confirmation. Skipping it left the
                // lock row (and the mempool's refund-spend refusal) forever.
                out.add(copyOf(row));
                continue;
            }
            if (row.getBlockHash() != null && !stakeConfirmedOnAncestry(row.getBlockHash(), anchorHash,
                    anchorChainlength, store)) {
                continue; // deposit is not on this finalized branch
            }
            // Review of d843bc856: branch exit/slash records survive a completed
            // withdrawal. A same-key re-deposit must not inherit them, so only
            // events positioned at/after this deposit's confirmation count.
            long depositPosition = row.getBlockHash() != null
                    ? earliestStakeConfirmationPosition(row.getBlockHash(), store) : -1L;
            Sha256Hash generation = generationOf(row);
            long exitEpoch = ledgerConfirmationEpochOnAncestry(EXIT_LEDGER_SERVICE, row.getPubkey(),
                    generation, anchorHash, depositPosition, slots, store);
            long slashEpoch = ledgerConfirmationEpochOnAncestry(SLASH_LEDGER_SERVICE, row.getPubkey(),
                    generation, anchorHash, depositPosition, slots, store);
            StakeRecord copy = copyOf(row);
            if (exitEpoch == NO_BRANCH_RECORD && slashEpoch == NO_BRANCH_RECORD) {
                // Legacy/migration row: no branch ledger exists yet. Keep the
                // stored epoch rather than blocking every old withdrawal.
            } else {
                long eventEpoch = Math.max(exitEpoch == NO_BRANCH_RECORD ? -1L : exitEpoch,
                        slashEpoch == NO_BRANCH_RECORD ? -1L : slashEpoch);
                copy.setWithdrawableEpoch(eventEpoch >= 0 ? eventEpoch + delay : -1L);
            }
            out.add(copy);
        }
        return out;
    }

    /**
     * The latest epoch at which {@code service}'s branch ledger confirms an
     * event for {@code pubkey} on the anchor's ancestry, or -1 when records
     * exist but none is on this branch, or {@link #NO_BRANCH_RECORD} when the
     * ledger has no record at all.
     */
    private static long ledgerConfirmationEpochOnAncestry(String service, byte[] pubkey,
            Sha256Hash generation, Sha256Hash anchorHash, long notBeforePosition, long slotsPerEpoch,
            BlockStoreInterface store) throws Exception {
        String prefix = Utils.HEX.encode(pubkey) + ":";
        Map<String, byte[]> rows = store.getPosStateByServicePrefix(service, prefix);
        if (rows == null || rows.isEmpty()) {
            return NO_BRANCH_RECORD;
        }
        // Earliest event on this branch: a later duplicate SLASHING container
        // (a no-op for the stake) must not keep pushing the release back.
        long best = -1L;
        for (Map.Entry<String, byte[]> row : rows.entrySet()) {
            if (!generationMatches(row.getValue(), generation)) {
                continue; // STK-N16: an offence/exit against a retired generation
            }
            String key = row.getKey();
            String beaconHex = key.substring(prefix.length());
            if (beaconHex.isEmpty()) {
                continue;
            }
            long position = parsePosition(row.getValue());
            if (notBeforePosition >= 0 && position >= 0 && position < notBeforePosition) {
                continue; // an earlier generation's exit/slash
            }
            Sha256Hash beacon;
            try {
                beacon = Sha256Hash.wrap(beaconHex);
            } catch (Exception ignore) {
                continue;
            }
            // Bounded: the confirming beacon sits at or above the event's own
            // position, so the walk stops there instead of at genesis.
            if (!net.bigtai.server.service.base.SettlementReferences.confirmedOnAncestry(beacon, anchorHash,
                    position, store)) {
                continue;
            }
            long chainlength = store.getRewardChainLength(beacon);
            if (chainlength < 0) {
                Block b = store.get(beacon);
                if (b == null || b.getTransactions() == null || b.getTransactions().isEmpty()) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "withdrawal confirming beacon is not readable: " + beacon);
                }
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                chainlength = ri != null ? ri.getChainlength() : -1L;
            }
            if (chainlength < 0 || slotsPerEpoch <= 0) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "withdrawal confirming beacon position is not derivable: " + beacon);
            }
            // STK-N15/N17: the recorded position is L-1 (the confirming
            // beacon's parent); derive the event epoch the same way the row does.
            long effective = chainlength > 0 ? chainlength - 1 : 0;
            long epoch = effective / slotsPerEpoch;
            best = best < 0 ? epoch : Math.min(best, epoch);
        }
        return best;
    }

    private static StakeRecord copyOf(StakeRecord row) {
        StakeRecord copy = new StakeRecord(row.getPubkey(), row.getAmount(), row.getWithdrawalCredentials());
        copy.setActivatedEpoch(row.getActivatedEpoch());
        copy.setSlashed(row.isSlashed());
        copy.setExiting(row.isExiting());
        copy.setWithdrawableEpoch(row.getWithdrawableEpoch());
        copy.setRefundLock(row.isRefundLock());
        copy.setBlockHash(row.getBlockHash());
        copy.setTxHash(row.getTxHash());
        return copy;
    }

    private List<StakeRecord> recordedWithdrawalSet(long epoch, List<StakeRecord> allDeposits, long churn,
            BlockStoreInterface store) throws Exception {
        String key = "rel_" + epoch;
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
            store.savePosState(WITHDRAW_SERVICE, key,
                    sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
                replay.add(row);
            }
        }
        return replay;
    }
}
