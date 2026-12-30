package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import net.bigtai.core.StakeRecord;
import net.bigtai.core.StakeWeights;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.StateCodec.MalformedEncodingException;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.state.ValidatorModule;
import net.bigtai.store.BlockStoreInterface;

/**
 * Production builder for the A.5/R16 {@code validator} module leaves at
 * checkpoint {@code C}.
 *
 * <p>The active set is read from the canonical ancestry-bound consensus active
 * set (R18: owner/activation/exit/slash transitions on {@code ancestry(C)} at
 * or below {@code C.cl}) via {@link SlotService#seatValidatorsForEpoch}, not
 * from raw tip rows. Entries are sorted by raw pubkey bytes, validated
 * (non-empty, at most 1024, 2592-byte published keys, positive effective
 * weight, no duplicates), and encoded with {@link ValidatorModule}: 0-based
 * {@code activationIndex} in sorted pubkey order, domain tag
 * {@code validator-module}, SMT namespace {@code validator}.</p>
 *
 * <p>Missing or unreadable stake state defers with
 * {@link TransientCheckException}; malformed sets fail closed with
 * {@link MalformedEncodingException} (R5/R16).</p>
 */
public final class ValidatorModuleBuilder {

    public static final String MODULE_NAME = "validator";
    public static final int MODULE_VERSION = 1;

    private ValidatorModuleBuilder() {
    }

    /** Built validator module leaves plus the sorted entries and diagnostics. */
    public record Result(List<ValidatorModule.Entry> entries,
            List<ValidatorModule.IndexedEntry> indexedEntries,
            List<StateTree.Leaf> validatorLeaves,
            byte[] validatorRoot,
            List<String> diagnostics) {
        public Result {
            entries = entries == null ? List.of() : List.copyOf(entries);
            indexedEntries = indexedEntries == null ? List.of() : List.copyOf(indexedEntries);
            validatorLeaves = validatorLeaves == null ? List.of() : List.copyOf(validatorLeaves);
            validatorRoot = validatorRoot == null ? new byte[32] : validatorRoot.clone();
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }

        /** Adds this validator module to a snapshot builder (module version 1). */
        public void addTo(StateSnapshotBuilder builder) {
            if (builder == null) {
                throw new IllegalArgumentException("snapshot builder is required");
            }
            builder.addModule(MODULE_NAME, MODULE_VERSION, validatorLeaves);
        }
    }

    /** Static helper overload for callers that prefer a functional form. */
    public static void addTo(StateSnapshotBuilder builder, Result result) {
        if (result == null) {
            throw new IllegalArgumentException("validator result is required");
        }
        result.addTo(builder);
    }

    public static Result build(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, long checkpointChainlength) {
        return build(store, params, checkpoint, checkpointChainlength, -1L, null);
    }

    /**
     * Same build with the canonical checkpoint logical epoch selected for the
     * checkpoint. A negative value derives {@code chainlength / slotsPerEpoch}
     * (historical callers). A non-negative value must be the derived epoch or
     * the bounded missed-slot boundary epoch ({@code derivedEpoch + 1} with a
     * non-exact chainlength); the active set is seated for that logical epoch
     * so it matches the lookback entries and the floor's checkpoint epoch.
     */
    public static Result build(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, long checkpointChainlength, long logicalCheckpointEpoch) {
        return build(store, params, checkpoint, checkpointChainlength, logicalCheckpointEpoch,
                null);
    }

    /**
     * Same build with the reward-ancestry {@code witness} that proves a
     * missed-slot logical checkpoint epoch boundary. A claim that the
     * checkpoint belongs to {@code derivedEpoch + 1} is refused unless the
     * witness is authenticated against chain state via
     * {@link CasperService#witnessedEpochBoundaryHash} and its canonical
     * boundary walk lands on the checkpoint.
     */
    public static Result build(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, long checkpointChainlength, long logicalCheckpointEpoch,
            net.bigtai.state.SnapshotSelector.Witness witness) {
        if (store == null || checkpoint == null) {
            throw new MalformedEncodingException(
                    "validator build requires store and checkpoint");
        }
        if (checkpointChainlength < 0) {
            throw new MalformedEncodingException(
                    "checkpoint chainlength must be >= 0: " + checkpointChainlength);
        }
        long slotsPerEpoch = params != null ? params.getSlotsPerEpoch() : 0L;
        if (slotsPerEpoch <= 0) {
            throw new MalformedEncodingException("slotsPerEpoch must be positive");
        }
        // Chain epoch at C (AncestryFold.Beacon.epoch = chainlength / slots).
        // The store's active-set read clamps its position bound to min(C.cl,
        // epoch end), which is C.cl for this epoch, so no transition above C.cl
        // can enter the set. At a missed-slot epoch boundary the canonical
        // logical epoch is one above the chainlength-derived epoch; the seat
        // read must use that same epoch (R16/R18) or the module would describe
        // a different epoch's active set than the lookback and floor.
        long chainEpoch = checkpointChainlength / slotsPerEpoch;
        if (logicalCheckpointEpoch >= 0) {
            if (logicalCheckpointEpoch < chainEpoch
                    || logicalCheckpointEpoch > chainEpoch + 1L) {
                throw new MalformedEncodingException("logical checkpoint epoch "
                        + logicalCheckpointEpoch + " disagrees with chainlength epoch "
                        + chainEpoch + " for " + checkpoint);
            }
            if (logicalCheckpointEpoch == chainEpoch + 1L
                    && checkpointChainlength == chainEpoch * slotsPerEpoch) {
                throw new MalformedEncodingException("logical checkpoint epoch "
                        + logicalCheckpointEpoch + " is not a missed-slot boundary for "
                        + "chainlength " + checkpointChainlength + " at " + checkpoint);
            }
            if (logicalCheckpointEpoch == chainEpoch + 1L) {
                if (witness == null) {
                    throw new TransientCheckException("logical checkpoint epoch "
                            + logicalCheckpointEpoch + " claims a missed-slot boundary for "
                            + "chainlength " + checkpointChainlength + " at " + checkpoint
                            + " without a reward-ancestry witness");
                }
                Sha256Hash canonical;
                try {
                    canonical = CasperService.witnessedEpochBoundaryHash(
                            logicalCheckpointEpoch, witness, slotsPerEpoch, store);
                } catch (TransientCheckException e) {
                    throw e;
                } catch (RuntimeException e) {
                    throw new TransientCheckException("canonical epoch boundary of logical epoch "
                            + logicalCheckpointEpoch + " is unavailable for " + checkpoint, e);
                }
                if (canonical == null || !checkpoint.equals(canonical)) {
                    throw new TransientCheckException("checkpoint " + checkpoint
                            + " is not the canonical boundary of logical epoch "
                            + logicalCheckpointEpoch + " on the authenticated witness ancestry");
                }
            }
            chainEpoch = logicalCheckpointEpoch;
        }
        List<StakeRecord> active;
        try {
            active = SlotService.seatValidatorsForEpoch(chainEpoch, checkpoint, store,
                    slotsPerEpoch);
        } catch (TransientCheckException e) {
            throw e;
        } catch (BlockStoreException e) {
            throw new TransientCheckException(
                    "active validator set is unreadable at " + checkpoint
                            + " (chainlength " + checkpointChainlength + ")", e);
        } catch (RuntimeException e) {
            if (e instanceof MalformedEncodingException) {
                throw e;
            }
            throw new TransientCheckException(
                    "active validator set is unavailable at " + checkpoint
                            + " (chainlength " + checkpointChainlength + ")", e);
        }
        if (active == null) {
            throw new TransientCheckException(
                    "active validator set is unavailable at " + checkpoint
                            + " (chainlength " + checkpointChainlength + ")");
        }
        List<String> diagnostics = new ArrayList<>();
        diagnostics.add("validator active records=" + active.size());
        diagnostics.add("validator chainEpoch=" + chainEpoch);
        return fromStakeRecords(active, diagnostics);
    }

    /** Builds the validator module from already-read active stake records. */
    public static Result fromStakeRecords(List<StakeRecord> active) {
        return fromStakeRecords(active, new ArrayList<>());
    }

    /**
     * Package-visible builder from stake records; validates and sorts the set.
     * Empty/null input is refused by {@link ValidatorModule#sortAndValidate}.
     */
    static Result fromStakeRecords(List<StakeRecord> active, List<String> diagnostics) {
        if (active == null) {
            throw new MalformedEncodingException("validator set must not be empty");
        }
        List<ValidatorModule.Entry> raw = new ArrayList<>(active.size());
        for (StakeRecord record : active) {
            if (record == null) {
                throw new MalformedEncodingException("null validator stake record");
            }
            byte[] pubkey = record.getPubkey();
            if (pubkey == null || pubkey.length == 0) {
                throw new MalformedEncodingException("validator pubkey must not be empty");
            }
            if (pubkey.length != ValidatorModule.PUBKEY_BYTES) {
                throw new MalformedEncodingException("validator pubkey must be "
                        + ValidatorModule.PUBKEY_BYTES + " bytes, got " + pubkey.length);
            }
            BigInteger weight;
            try {
                weight = StakeWeights.effectiveBalance(record);
            } catch (RuntimeException e) {
                throw new MalformedEncodingException("validator weight is malformed: "
                        + e.getMessage());
            }
            if (weight == null || weight.signum() <= 0) {
                throw new MalformedEncodingException("validator weight must be positive");
            }
            raw.add(new ValidatorModule.Entry(pubkey, weight));
        }
        return fromEntries(raw, diagnostics);
    }

    /** Builds the validator module from raw entries (validating and sorting). */
    public static Result fromEntries(List<ValidatorModule.Entry> input) {
        return fromEntries(input, new ArrayList<>());
    }

    static Result fromEntries(List<ValidatorModule.Entry> input, List<String> diagnostics) {
        if (input == null || input.isEmpty()) {
            throw new MalformedEncodingException("validator set must not be empty");
        }
        if (input.size() > ValidatorModule.MAX_ACTIVE_VALIDATORS) {
            throw new MalformedEncodingException("validator set exceeds "
                    + ValidatorModule.MAX_ACTIVE_VALIDATORS + " entries");
        }
        for (ValidatorModule.Entry e : input) {
            if (e == null) {
                throw new MalformedEncodingException("null validator entry");
            }
            if (e.pubkey() == null || e.pubkey().length == 0) {
                throw new MalformedEncodingException("validator pubkey must not be empty");
            }
        }
        List<ValidatorModule.Entry> sorted = ValidatorModule.sortAndValidate(input);
        List<ValidatorModule.IndexedEntry> indexed = new ArrayList<>(sorted.size());
        List<StateTree.Leaf> leaves = new ArrayList<>(sorted.size());
        for (int i = 0; i < sorted.size(); i++) {
            ValidatorModule.Entry entry = sorted.get(i);
            long activationIndex = i;
            indexed.add(new ValidatorModule.IndexedEntry(entry.pubkey(), entry.weight(),
                    activationIndex));
            leaves.add(new StateTree.Leaf(
                    ValidatorModule.keyMaterial(entry.pubkey()),
                    ValidatorModule.encodeValue(entry.weight(), activationIndex)));
        }
        byte[] root = ValidatorModule.root(sorted);
        if (diagnostics != null) {
            diagnostics.add("validator entries=" + sorted.size());
        }
        return new Result(sorted, indexed, leaves, root, diagnostics);
    }
}
