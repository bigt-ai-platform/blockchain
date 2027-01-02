package net.bigtai.store;

import java.nio.charset.StandardCharsets;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.AncestryFold;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateRows;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.store.SnapshotStateRowSource.Row;
import net.bigtai.store.SnapshotStateRowSource.RowFilter;
import net.bigtai.store.SnapshotStateRowSource.TableSnapshot;

/**
 * Live state-at-C leaf collector for the finalized state snapshot (A.1/A.2/
 * A.4/A.6/A.7/A.8).
 *
 * <p>The collector reads the manifest's Include SQL tables through the
 * {@link SnapshotStateRowSource} capability seam (never on
 * {@link BlockStoreInterface}) and the Include {@code pos_state} services, and
 * returns leaves grouped by A.8 module together with per-table row counts and
 * explicit deferred/missing diagnostics. Every row is filtered by:
 * <ol>
 * <li>the checkpoint context ({@code C.chainlength}, {@code C.slot},
 * {@code C.epoch}) derived from retained chain data (missing => throw
 * {@link TransientCheckException} defer);</li>
 * <li>the deterministic A.6/A.7 state-at-C predicate over
 * {@code ancestry(C)} (or the verified R21 floor baseline for owners at/below
 * the floor); and</li>
 * <li>the A.4 R15 window for the windowed tables/services.</li>
 * </ol>
 *
 * <p>Mutable local columns ({@code confirmed}, {@code solid}, {@code block},
 * {@code chainlengthlastupdate}, {@code inserttime}, {@code spendpending*},
 * serial ids, {@code createdtime}) are never requested from the source and
 * therefore never enter leaf bytes. Stored {@code spent}/spender and
 * {@code claimed}/claim fields are canonicalized to unspent/unclaimed when the
 * referenced consumer/claim block is not on {@code ancestry(C)} at
 * {@code <= C.cl}.</p>
 *
 * <p>Callers MUST treat a non-empty {@link Result#deferred()} as a deferral
 * (do not import/trust the root). The collector records row-level deferrals
 * there rather than silently including uncertain bytes.</p>
 */
public final class SnapshotStateCollector {

    /** Built-in modules that are always present on every chain. */
    public static final Set<String> BUILT_IN_MODULES = Set.of(
            "core", "bridge", "token", "stake", "lookback", "validator");

    private static final Map<String, CoverageEntry> INCLUDE_TABLE_ENTRIES = includeTableEntries();
    private static final Map<String, CoverageEntry> SERVICE_ENTRIES = serviceEntries();
    private static final List<String> TABLE_ORDER = List.of(
            "blocks", "txreward", "outputs", "outputsmulti", "orders", "anchor",
            "contractevent", "contracteventcancel", "contractresult", "evm_receipt",
            "matching", "multisign", "multisignaddress", "ordercancel", "orderresult",
            "paymultisign", "paymultisignaddress", "security_snapshot",
            "security_entitlement", "social_group_ops", "spend_index", "stake_bond_burns",
            "stake_bonds", "stake_deposits", "tokens", "userdata", "vault", "pos_state");

    private final BlockStoreInterface store;
    private final SnapshotStateRowSource rowSource;
    private final NetworkParameters params;
    private final Set<String> selectedModules;
    private final long expectedEraId;

    public SnapshotStateCollector(BlockStoreInterface store, SnapshotStateRowSource rowSource,
            NetworkParameters params) {
        this(store, rowSource, params, defaultSelectedModules());
    }

    public SnapshotStateCollector(BlockStoreInterface store, SnapshotStateRowSource rowSource,
            NetworkParameters params, Set<String> selectedModules) {
        this(store, rowSource, params, selectedModules, 0L);
    }

    public SnapshotStateCollector(BlockStoreInterface store, SnapshotStateRowSource rowSource,
            NetworkParameters params, Set<String> selectedModules, long expectedEraId) {
        if (store == null || rowSource == null || params == null) {
            throw new IllegalArgumentException("store, row source and params are required");
        }
        this.store = store;
        this.rowSource = rowSource;
        this.params = params;
        this.selectedModules = selectedModules == null
                ? defaultSelectedModules()
                : Set.copyOf(selectedModules);
        this.expectedEraId = expectedEraId;
    }

    /** All A.8 modules, so the default collector does not treat any module table as Drop. */
    public static Set<String> defaultSelectedModules() {
        Set<String> out = new TreeSet<>(BUILT_IN_MODULES);
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.namespace().startsWith("module:")) {
                out.add(e.module());
            }
        }
        return Set.copyOf(out);
    }

    /**
     * A.8 modules whose tables are provisioned by a specific {@link
     * BlockStoreInterface.StoreDomain} rather than by the core DDL. A store in
     * another domain does not provision the module even when some of its tables
     * exist (L0 creates {@code orders}/{@code matching}/{@code ordercancel} for
     * the reward pipeline's order-book read, but carries no order module state).
     */
    private static final Map<String, Set<BlockStoreInterface.StoreDomain>> MODULE_DOMAINS =
            Map.of(
                    "orders", Set.of(BlockStoreInterface.StoreDomain.ORDER,
                            BlockStoreInterface.StoreDomain.ALL),
                    "contract", Set.of(BlockStoreInterface.StoreDomain.ORDER,
                            BlockStoreInterface.StoreDomain.CONTRACT,
                            BlockStoreInterface.StoreDomain.ALL),
                    "security", Set.of(BlockStoreInterface.StoreDomain.ORDER,
                            BlockStoreInterface.StoreDomain.CONTRACT,
                            BlockStoreInterface.StoreDomain.ALL));

    /**
     * The modules a concrete chain actually provisions: a module is selected
     * when at least one of its A.8 Include/Mixed tables exists in this store.
     *
     * <p>L0 ({@code layer0-server}) and the L1 chains each install a different
     * subset of module schemas (L0 has no contract/EVM/security/social tables,
     * L1 order has no social table, L1 social has no order/contract table), so
     * collecting with every manifest module selected would fail closed on a
     * table that this chain was never meant to carry. A module that is entirely
     * absent is therefore not selected and its tables are recorded as
     * {@code absent:} diagnostics (never a signed-module Drop).</p>
     *
     * <p>Partial provisioning stays fail closed: if a module has any table in
     * the store it is selected, so a missing sibling table is reported as
     * {@code required Include table X is absent} instead of being silently
     * dropped. {@link #BUILT_IN_MODULES} are always selected for the same
     * reason.</p>
     */
    public static Set<String> provisionedModules(SnapshotStateRowSource rowSource)
            throws BlockStoreException {
        return provisionedModules(rowSource, BlockStoreInterface.StoreDomain.ALL);
    }

    /**
     * Provisioned modules for a concrete store domain. A module listed in
     * {@link #MODULE_DOMAINS} is only selected on a store of that domain, so L0
     * ({@code CORE}) carries no {@code orders}/{@code contract}/{@code security}
     * module even though the core DDL creates the order-book tables the reward
     * pipeline reads.
     */
    public static Set<String> provisionedModules(SnapshotStateRowSource rowSource,
            BlockStoreInterface.StoreDomain domain) throws BlockStoreException {
        if (rowSource == null) {
            throw new IllegalArgumentException("row source is required");
        }
        BlockStoreInterface.StoreDomain effective =
                domain == null ? BlockStoreInterface.StoreDomain.ALL : domain;
        Set<String> out = new TreeSet<>(BUILT_IN_MODULES);
        Map<String, Boolean> present = new TreeMap<>();
        for (CoverageEntry e : INCLUDE_TABLE_ENTRIES.values()) {
            if (BUILT_IN_MODULES.contains(e.module()) || !domainAllowsModule(e.module(), effective)) {
                continue;
            }
            // Probe each module's tables until the first one answers present.
            if (Boolean.TRUE.equals(present.get(e.module()))) {
                continue;
            }
            if (rowSource.tablePresent(e.name())) {
                present.put(e.module(), Boolean.TRUE);
            }
        }
        for (Map.Entry<String, Boolean> entry : present.entrySet()) {
            if (Boolean.TRUE.equals(entry.getValue())) {
                out.add(entry.getKey());
            }
        }
        return Set.copyOf(out);
    }

    /** A module without a domain requirement is provisioned by the core DDL. */
    private static boolean domainAllowsModule(String module,
            BlockStoreInterface.StoreDomain domain) {
        Set<BlockStoreInterface.StoreDomain> allowed = MODULE_DOMAINS.get(module);
        return allowed == null || allowed.contains(domain);
    }

    private static Map<String, CoverageEntry> includeTableEntries() {
        Map<String, CoverageEntry> out = new TreeMap<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_TABLE
                    && (e.classCode() == CoverageEntry.CLASS_INCLUDE
                            || e.classCode() == CoverageEntry.CLASS_MIXED)) {
                out.put(e.name(), e);
            }
        }
        return Map.copyOf(out);
    }

    private static Map<String, CoverageEntry> serviceEntries() {
        Map<String, CoverageEntry> out = new TreeMap<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_SERVICE) {
                out.put(e.name(), e);
            }
        }
        return Map.copyOf(out);
    }

    /** Thrown for an unknown/inconsistent manifest entry or schema: fail closed, never defer. */
    public static final class FailClosedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public FailClosedException(String message) {
            super(message);
        }

        public FailClosedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Checkpoint context derived from retained chain data at C. */
    public record CheckpointContext(Sha256Hash checkpoint, long chainlength, long slot,
            long epoch, long slotsPerEpoch) {
        public CheckpointContext {
            if (checkpoint == null) {
                throw new IllegalArgumentException("checkpoint hash is required");
            }
            if (slotsPerEpoch <= 0) {
                throw new IllegalArgumentException("slotsPerEpoch must be positive");
            }
        }

        /** E_slot(C) = checkpointSlot / slotsPerEpoch (A.4). */
        public long slotEpoch() {
            return slot / slotsPerEpoch;
        }
    }

    /**
     * Collector result: module leaves (A.8 module name -> sorted leaves),
     * per-table included row counts, and explicit deferred/missing diagnostics.
     */
    public record Result(CheckpointContext checkpoint,
            Map<String, List<StateTree.Leaf>> moduleLeaves,
            Map<String, Long> rowCounts,
            List<String> deferred,
            List<String> missing) {
        public Result {
            Map<String, List<StateTree.Leaf>> copy = new TreeMap<>();
            for (Map.Entry<String, List<StateTree.Leaf>> e : moduleLeaves.entrySet()) {
                copy.put(e.getKey(), List.copyOf(e.getValue()));
            }
            moduleLeaves = Map.copyOf(copy);
            rowCounts = Map.copyOf(new TreeMap<>(rowCounts));
            deferred = List.copyOf(deferred);
            missing = List.copyOf(missing);
        }

        public boolean hasDeferred() {
            return !deferred.isEmpty();
        }
    }

    // ------------------------------------------------------------------
    // public collect / buildBody
    // ------------------------------------------------------------------

    /** Collects the Include leaves at checkpoint C. */
    public Result collect(Sha256Hash checkpoint) throws BlockStoreException {
        return collect(checkpoint, -1L);
    }

    /**
     * Collects the Include leaves at checkpoint C with an explicit canonical
     * checkpoint epoch selected from the finalized anchor. A negative value
     * derives the epoch from {@code chainlength / slotsPerEpoch} (historical
     * callers); a non-negative value is verified against the retained chain
     * before use.
     */
    public Result collect(Sha256Hash checkpoint, long logicalEpoch)
            throws BlockStoreException {
        return collect(checkpoint, logicalEpoch, null);
    }

    /**
     * Collects the Include leaves at checkpoint C with an explicit canonical
     * checkpoint epoch and the reward-ancestry {@code witness} that proves it.
     *
     * <p>A negative {@code logicalEpoch} derives the epoch from
     * {@code chainlength / slotsPerEpoch}. A non-negative value must be the
     * canonical boundary epoch of {@code checkpoint}: either the exact
     * chainlength boundary ({@code chainlength == epoch * slots}) or the
     * bounded missed-slot boundary ({@code epoch == derivedEpoch + 1} with the
     * checkpoint below {@code epoch * slots}), which additionally requires a
     * witness tip at or above the epoch boundary whose canonical boundary walk
     * lands on {@code checkpoint}. Without that witness the missed-slot claim
     * is refused, never accepted on a vacuous self-comparison.</p>
     */
    public Result collect(Sha256Hash checkpoint, long logicalEpoch,
            net.bigtai.state.SnapshotSelector.Witness witness) throws BlockStoreException {
        CheckpointContext cp = resolveContext(checkpoint, logicalEpoch, witness);
        long windowStart = SnapshotSelector.confirmedWindowStart(cp.chainlength(),
                cp.slotsPerEpoch());
        FloorView floor = FloorView.load(store, params, cp, windowStart, expectedEraId);
        Context ctx = new Context(cp, windowStart, floor, store, rowSource, selectedModules, params,
                expectedEraId);

        // blocks is read first: its header rows are the retained chainlength /
        // slot / blocktype index used by ancestry and A.4 window positions.
        TableSnapshot blocksSnapshot = readTable(ctx, "blocks", TableFilter.BLOCKS);
        ctx.tables.put("blocks", blocksSnapshot);
        HeaderIndex headers = HeaderIndex.from(ctx, blocksSnapshot);
        ctx.headers = headers;
        ctx.ancestry = AncestryIndex.build(store, params, cp, windowStart, headers, floor,
                expectedEraId);
        Long floorChainlength = floor == null ? null : floor.floor.checkpointChainlength;
        ctx.posRules = new SnapshotCanonicalPosRules(store, params, cp,
                headers::type, headers::chainlength, floorChainlength,
                ctx::resolveFloorBaselineStake, expectedEraId);

        // Establish the module buckets for selected modules with Include entries.
        for (CoverageEntry e : INCLUDE_TABLE_ENTRIES.values()) {
            if (isModuleSelected(e.module())) {
                ctx.modules.computeIfAbsent(e.module(), k -> new ArrayList<>());
            }
        }
        for (CoverageEntry e : SERVICE_ENTRIES.values()) {
            if ((e.classCode() == CoverageEntry.CLASS_INCLUDE
                    || e.classCode() == CoverageEntry.CLASS_MIXED)
                    && isModuleSelected(e.module())) {
                ctx.modules.computeIfAbsent(e.module(), k -> new ArrayList<>());
            }
        }

        Set<String> done = new HashSet<>();
        for (String table : TABLE_ORDER) {
            CoverageEntry entry = INCLUDE_TABLE_ENTRIES.get(table);
            if (entry == null) {
                continue;
            }
            done.add(table);
            if (!isModuleSelected(entry.module())) {
                noteUnselectedModuleTable(ctx, entry);
                continue;
            }
            if (table.equals("pos_state")) {
                processPosState(ctx, entry);
            } else {
                processTable(ctx, entry);
            }
        }
        for (CoverageEntry entry : INCLUDE_TABLE_ENTRIES.values()) {
            if (done.contains(entry.name())) {
                continue;
            }
            if (!isModuleSelected(entry.module())) {
                noteUnselectedModuleTable(ctx, entry);
                continue;
            }
            if (entry.name().equals("pos_state")) {
                processPosState(ctx, entry);
            } else {
                processTable(ctx, entry);
            }
        }
        return ctx.finish();
    }

    /**
     * Wires a collector result into {@link StateSnapshotBuilder}. The builder
     * produces module roots, chunks, manifests, stateRoot and the canonical
     * {@code SnapshotBody}; this helper only supplies the checkpoint/coverage
     * fields and the module leaf sets.
     */
    public StateSnapshotBuilder.Result buildBody(Result result, CoverageManifest coverage,
            long eraId, byte[] genesisHash, byte[] parametersDigest, int ruleVersion) {
        return buildBody(result, coverage, params.getChainId(), eraId, genesisHash,
                parametersDigest, ruleVersion);
    }

    public StateSnapshotBuilder.Result buildBody(Result result, CoverageManifest coverage,
            String chainId, long eraId, byte[] genesisHash, byte[] parametersDigest,
            int ruleVersion) {
        if (result == null || coverage == null) {
            throw new IllegalArgumentException("result and coverage are required");
        }
        CheckpointContext cp = result.checkpoint();
        StateSnapshotBuilder builder = new StateSnapshotBuilder(chainId, eraId, genesisHash,
                cp.checkpoint().getBytes(), cp.chainlength(), cp.slot(), cp.epoch(),
                parametersDigest, ruleVersion, coverage);
        for (Map.Entry<String, List<StateTree.Leaf>> e : result.moduleLeaves().entrySet()) {
            int version = coverage.moduleVersions().getOrDefault(e.getKey(), 1);
            builder.addModule(e.getKey(), version, e.getValue());
        }
        return builder.build();
    }

    private CheckpointContext resolveContext(Sha256Hash checkpoint, long logicalEpoch,
            net.bigtai.state.SnapshotSelector.Witness witness)
            throws BlockStoreException {
        if (checkpoint == null) {
            throw new TransientCheckException("checkpoint hash is missing");
        }
        long slots = params.getSlotsPerEpoch();
        if (slots <= 0) {
            throw new TransientCheckException("slotsPerEpoch is not configured");
        }
        long chainlength = store.getRewardChainLength(checkpoint);
        if (chainlength < 0) {
            throw new TransientCheckException("checkpoint chainlength is missing for " + checkpoint);
        }
        long slot = store.getBlockSlot(checkpoint);
        if (slot < 0) {
            throw new TransientCheckException("checkpoint retained slot is missing for " + checkpoint);
        }
        long epoch = chainlength / slots;
        if (logicalEpoch >= 0) {
            if (logicalEpoch < epoch || logicalEpoch > epoch + 1L) {
                throw new TransientCheckException("logical checkpoint epoch " + logicalEpoch
                        + " disagrees with chainlength epoch " + epoch + " for " + checkpoint);
            }
            long boundaryChainlength;
            try {
                boundaryChainlength = Math.multiplyExact(logicalEpoch, slots);
            } catch (ArithmeticException overflow) {
                throw new TransientCheckException(
                        "checkpoint epoch overflows its chainlength boundary for " + checkpoint,
                        overflow);
            }
            if (chainlength == boundaryChainlength) {
                // Exact chainlength boundary: the reward chain reaches
                // chainlength == logicalEpoch * slots exactly here, so this
                // block is the canonical epoch boundary by construction.
            } else if (logicalEpoch == epoch) {
                // Ordinary mid-epoch checkpoint: the claimed epoch is the
                // chainlength-derived epoch, so nothing is asserted about a
                // boundary above the checkpoint and the epoch's boundary is an
                // ancestor at chainlength == logicalEpoch * slots.
            } else if (logicalEpoch == epoch + 1L && chainlength < boundaryChainlength
                    && chainlength > epoch * slots) {
                // Missed-slot boundary: the checkpoint sits below its logical
                // epoch's chainlength boundary, so it is only canonical when a
                // reward-ancestry witness above the boundary walks back to it.
                // The checkpoint's own hash can never witness itself.
                requireMissedSlotBoundary(checkpoint, logicalEpoch, boundaryChainlength, witness);
            } else {
                throw new TransientCheckException("checkpoint " + checkpoint
                        + " at chainlength " + chainlength
                        + " is not the canonical boundary of logical epoch " + logicalEpoch);
            }
            epoch = logicalEpoch;
        }
        return new CheckpointContext(checkpoint, chainlength, slot, epoch, slots);
    }

    /**
     * Proves a missed-slot logical epoch boundary: the witness tip must lie
     * above the epoch's chainlength boundary and the canonical boundary walk
     * from it ({@link CasperService#epochBoundaryHash}) must land on
     * {@code checkpoint}. Anything else (no witness, a witness that has not
     * crossed the boundary, or a different canonical boundary) defers.
     */
    private void requireMissedSlotBoundary(Sha256Hash checkpoint, long logicalEpoch,
            long boundaryChainlength, net.bigtai.state.SnapshotSelector.Witness witness)
            throws BlockStoreException {
        if (witness == null) {
            throw new TransientCheckException("checkpoint " + checkpoint
                    + " claims missed-slot logical epoch " + logicalEpoch + " at chainlength "
                    + "below " + boundaryChainlength
                    + " but no reward-ancestry witness proves the epoch boundary");
        }
        Sha256Hash boundary;
        try {
            boundary = CasperService.witnessedEpochBoundaryHash(logicalEpoch, witness,
                    params.getSlotsPerEpoch(), store);
        } catch (TransientCheckException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TransientCheckException("canonical epoch boundary of logical epoch "
                    + logicalEpoch + " is unavailable for " + checkpoint, e);
        }
        if (boundary == null || !checkpoint.equals(boundary)) {
            throw new TransientCheckException("checkpoint " + checkpoint
                    + " is not the canonical boundary of logical epoch " + logicalEpoch
                    + " on the authenticated witness ancestry");
        }
    }


    private boolean isModuleSelected(String module) {
        return BUILT_IN_MODULES.contains(module) || selectedModules.contains(module);
    }

    /**
     * Diagnostic for an Include table whose module this chain does not provision:
     * {@code absent:} when the physical table does not exist (the normal case for
     * another chain's module, e.g. {@code social_group_ops} on L1 order) and
     * {@code dropped:} when it does exist but is outside the selected modules.
     * Neither is a signed-module Drop: the table contributes no leaves either way.
     */
    private static void noteUnselectedModuleTable(Context ctx, CoverageEntry entry)
            throws BlockStoreException {
        boolean present;
        try {
            present = ctx.rowSource.tablePresent(entry.name());
        } catch (RuntimeException e) {
            throw new FailClosedException("cannot probe Include table " + entry.name(), e);
        }
        ctx.missing.add((present ? "dropped:" : "absent:") + entry.name()
                + " (module " + entry.module() + " not selected)");
    }

    // ------------------------------------------------------------------
    // table loading and dispatch
    // ------------------------------------------------------------------

    private enum TableFilter {
        NONE, BLOCKS, TXREWARD, SPEND_INDEX;

        RowFilter filter(Context ctx) {
            return switch (this) {
                case BLOCKS -> RowFilter.chainlengthAtLeast("chainlength", ctx.windowStart);
                case TXREWARD -> RowFilter.chainlengthAtLeast("chainlength", ctx.windowStart);
                case SPEND_INDEX -> RowFilter.chainlengthAtLeast("confirmedchainlength",
                        ctx.windowStart);
                case NONE -> RowFilter.none();
            };
        }
    }

    private static TableSnapshot readTable(Context ctx, String table, TableFilter filter)
            throws BlockStoreException {
        return readTableInternal(ctx, table, filter.filter(ctx));
    }

    private static TableSnapshot readTableInternal(Context ctx, String table, RowFilter filter)
            throws BlockStoreException {
        CoverageEntry entry = INCLUDE_TABLE_ENTRIES.get(table);
        if (entry == null) {
            throw new FailClosedException("unknown Include table " + table);
        }
        TableSnapshot cached = ctx.tables.get(table);
        if (cached != null) {
            return cached;
        }
        TableSnapshot snap = ctx.rowSource.readTable(table, filter);
        if (snap == null) {
            throw new FailClosedException("row source returned null for table " + table);
        }
        if (!snap.present) {
            if (!ctx.isModuleSelected(entry.module())) {
                ctx.missing.add("absent:" + table + " (module " + entry.module() + " not selected)");
                snap = TableSnapshot.absent(table);
                ctx.tables.put(table, snap);
                return snap;
            }
            throw new FailClosedException("required Include table " + table + " is absent");
        }
        validateSnapshotColumns(entry, snap);
        ctx.tables.put(table, snap);
        return snap;
    }

    private static void validateSnapshotColumns(CoverageEntry entry, TableSnapshot snap) {
        List<String> expectedKeys = entry.keyColumns();
        List<String> expectedIncluded = entry.includedColumns();
        List<String> actualKeys = new ArrayList<>(snap.keyColumns.size());
        for (StateRows.Column c : snap.keyColumns) {
            actualKeys.add(c.name());
        }
        List<String> actualIncluded = new ArrayList<>(snap.includedColumns.size());
        for (StateRows.Column c : snap.includedColumns) {
            actualIncluded.add(c.name());
        }
        if (!actualKeys.equals(expectedKeys) || !actualIncluded.equals(expectedIncluded)) {
            throw new FailClosedException("row source columns for " + entry.name()
                    + " disagree with the manifest: keys=" + actualKeys + " included="
                    + actualIncluded);
        }
    }

    private static void processTable(Context ctx, CoverageEntry entry) throws BlockStoreException {
        TableFilter filter = switch (entry.name()) {
            case "blocks" -> TableFilter.BLOCKS;
            case "txreward" -> TableFilter.TXREWARD;
            case "spend_index" -> TableFilter.SPEND_INDEX;
            default -> TableFilter.NONE;
        };
        TableSnapshot snap = entry.name().equals("blocks")
                ? ctx.tables.get("blocks")
                : readTable(ctx, entry.name(), filter);
        if (snap == null) {
            snap = ctx.tables.get("blocks");
        }
        if (snap == null || !snap.present) {
            if (entry.name().equals("blocks")) {
                throw new FailClosedException("required Include table blocks is absent");
            }
            return;
        }
        boolean rowHash = entry.keyEncoding().toUpperCase(Locale.ROOT).contains("ROW_HASH");
        for (Row row : snap.rows) {
            RowView rv = new RowView(snap, row);
            ctx.pendingDeferReason = null;
            RowDecision decision;
            String reason = null;
            switch (entry.name()) {
                case "blocks" -> decision = blocksPredicate(ctx, rv);
                case "txreward" -> decision = txrewardPredicate(ctx, rv);
                case "anchor" -> decision = ownerPredicate(ctx, rv.key("blockHash"));
                case "contractevent", "contracteventcancel", "tokens" -> decision =
                        spentTablePredicate(ctx, rv, rv.key("blockhash"), false);
                case "contractresult" -> decision = contractresultPredicate(ctx, rv);
                case "evm_receipt" -> decision = ownerPredicate(ctx, rv.key("blockhash"));
                case "matching" -> decision = matchingPredicate(ctx, rv);
                case "multisign" -> decision = ownerPredicate(ctx, rv.inc("blockhash"));
                case "multisignaddress" -> decision = ownerPredicate(ctx, rv.inc("blockhash"));
                case "ordercancel" -> decision = spentTablePredicate(ctx, rv,
                        rv.key("blockhash"), false);
                case "orderresult" -> decision = orderresultPredicate(ctx, rv);
                case "orders" -> decision = spentTablePredicate(ctx, rv,
                        rv.key("blockhash"), true);
                case "outputs" -> decision = spentTablePredicate(ctx, rv,
                        rv.key("blockhash"), true);
                case "outputsmulti" -> decision = outputsmultiPredicate(ctx, rv);
                case "paymultisign" -> decision = ownerPredicate(ctx, rv.inc("blockhash"));
                case "paymultisignaddress" -> decision = paymultisignaddressPredicate(ctx, rv);
                case "security_snapshot" -> decision = securitySnapshotPredicate(ctx, rv);
                case "security_entitlement" -> decision = securityEntitlementPredicate(ctx, rv);
                case "social_group_ops" -> decision = ownerPredicate(ctx, rv.key("blockhash"));
                case "spend_index" -> decision = spendIndexPredicate(ctx, rv);
                case "stake_bond_burns" -> decision = stakeBondBurnsPredicate(ctx, rv);
                case "stake_bonds" -> decision = stakeBondsPredicate(ctx, rv);
                case "stake_deposits" -> decision = stakeDepositsPredicate(ctx, rv);
                case "userdata" -> decision = ownerPredicate(ctx, rv.inc("blockhash"));
                case "vault" -> decision = vaultPredicate(ctx, rv);
                default -> throw new FailClosedException("no predicate for Include table "
                        + entry.name());
            }
            if (decision == RowDecision.INCLUDE || decision == RowDecision.FLOOR) {
                StateTree.Leaf leaf = rowHash
                        ? StateRows.rowHashLeaf(entry.domainTag(), rv.incColumns, rv.incs)
                        : StateRows.rowLeaf(entry.domainTag(), rv.keyColumns, rv.keys,
                                rv.incColumns, rv.incs);
                if (decision == RowDecision.FLOOR) {
                    FloorCheck fc = ctx.floorCheck(entry.module(), leaf);
                    if (fc == FloorCheck.EXCLUDE) {
                        decision = RowDecision.EXCLUDE;
                    } else if (fc == FloorCheck.DEFER) {
                        ctx.deferRow(entry.name(), "owner-below-floor-value-mismatch");
                        decision = RowDecision.EXCLUDE;
                    } else {
                        decision = RowDecision.INCLUDE;
                    }
                }
                if (decision == RowDecision.INCLUDE) {
                    ctx.addLeaf(entry.module(), leaf);
                    ctx.count(entry.name());
                    trackIncluded(ctx, entry.name(), rv);
                }
            } else if (decision == RowDecision.DEFER) {
                String specific = ctx.takeDeferReason();
                ctx.deferRow(entry.name(), reason != null ? reason
                        : (specific == null ? "state-at-c-deferred" : specific));
            }
        }
    }

    // ------------------------------------------------------------------
    // SQL table predicates (A.6)
    // ------------------------------------------------------------------

    private static RowDecision blocksPredicate(Context ctx, RowView rv) throws BlockStoreException {
        Sha256Hash hash = asHash(rv.key("hash"));
        if (hash == null) {
            throw new FailClosedException("blocks key hash is malformed");
        }
        Long cl = asLong(rv.inc("chainlength"));
        if (cl == null) {
            throw new FailClosedException("blocks.chainlength is null");
        }
        if (cl > ctx.cp.chainlength() || cl < ctx.windowStart) {
            return RowDecision.EXCLUDE;
        }
        String blockType = asString(rv.inc("blocktype"));
        Long slot = asLong(rv.inc("slot"));
        if (blockType != null && blockType.toUpperCase(Locale.ROOT).contains("BEACON")) {
            if (slot == null || slot < 0) {
                throw new TransientCheckException("BEACON block " + hash
                        + " has missing retained slot");
            }
        } else {
            if (slot == null || slot != -1L) {
                throw new TransientCheckException("non-BEACON block " + hash
                        + " has non-canonical slot " + slot);
            }
        }
        return ctx.ancestry.ownerDecisionForRow(hash);
    }

    private static RowDecision txrewardPredicate(Context ctx, RowView rv) {
        Sha256Hash blockHash = asHash(rv.key("blockhash"));
        if (blockHash == null) {
            throw new FailClosedException("txreward.blockhash is malformed");
        }
        Long cl = asLong(rv.inc("chainlength"));
        if (cl == null) {
            throw new FailClosedException("txreward.chainlength is null");
        }
        if (cl > ctx.cp.chainlength() || cl < ctx.windowStart) {
            return RowDecision.EXCLUDE;
        }
        RowDecision owner = ctx.ancestry.ownerDecisionForRow(blockHash);
        if (owner == RowDecision.EXCLUDE || owner == RowDecision.DEFER) {
            return owner;
        }
        Sha256Hash prev = asHash(rv.inc("prevblockhash"));
        if (cl > 0) {
            if (prev == null) {
                throw new FailClosedException("txreward.prevblockhash is malformed");
            }
            OwnerDecision prevDecision = ctx.ancestry.ownerDecision(prev);
            if (prevDecision == OwnerDecision.NOT_ON_ANCESTRY) {
                // prevblockhash is not the previous member of ancestry(C).
                return RowDecision.EXCLUDE;
            }
            if (prevDecision == OwnerDecision.DEFER) {
                return RowDecision.DEFER;
            }
            // A prev at/below a verified floor is FLOOR_BASELINE, but its
            // position is known from the verified floor fold/headers. Accept
            // it when it is the previous ancestry member; defer only when the
            // ancestry position is genuinely unknown.
            Long prevCl = ctx.ancestry.chainlengthOfOnAncestry(prev);
            if (prevCl == null) {
                return RowDecision.DEFER;
            }
            if (prevCl != cl - 1) {
                // The block is known on ancestry, but it is not the previous
                // member: exclude deterministically instead of deferring.
                return RowDecision.EXCLUDE;
            }
        }
        SpentDecision spent = normalizeSpent(ctx, rv, false);
        if (spent.decision() == RowDecision.DEFER
                || spent.decision() == RowDecision.EXCLUDE) {
            return spent.decision();
        }
        if (spent.postFloorTransition()) {
            return RowDecision.INCLUDE;
        }
        if (spent.decision() == RowDecision.FLOOR || owner == RowDecision.FLOOR) {
            return RowDecision.FLOOR;
        }
        return RowDecision.INCLUDE;
    }

    private static RowDecision ownerPredicate(Context ctx, Object ownerValue) {
        Sha256Hash owner = asHash(ownerValue);
        if (owner == null) {
            return RowDecision.EXCLUDE;
        }
        return ctx.ancestry.ownerDecisionForRow(owner);
    }

    private static RowDecision spentTablePredicate(Context ctx, RowView rv, Object ownerValue,
            boolean partialWindow) {
        RowDecision owner = ownerPredicate(ctx, ownerValue);
        if (owner == RowDecision.EXCLUDE || owner == RowDecision.DEFER) {
            return owner;
        }
        SpentDecision spent = normalizeSpent(ctx, rv, partialWindow);
        if (spent.decision() == RowDecision.EXCLUDE
                || spent.decision() == RowDecision.DEFER) {
            return spent.decision();
        }
        if (spent.postFloorTransition()) {
            // Spender on retained ancestry above the floor: a proven
            // post-floor transition, authoritative at C even when the owner is
            // a floor-baseline block.
            return RowDecision.INCLUDE;
        }
        if (spent.decision() == RowDecision.FLOOR || owner == RowDecision.FLOOR) {
            return RowDecision.FLOOR;
        }
        return RowDecision.INCLUDE;
    }

    private static RowDecision contractresultPredicate(Context ctx, RowView rv) {
        Long chainlength = asLong(rv.inc("chainlength"));
        if (chainlength != null && chainlength > ctx.cp.chainlength()) {
            return RowDecision.EXCLUDE;
        }
        return spentTablePredicate(ctx, rv, rv.key("blockhash"), false);
    }

    private static RowDecision orderresultPredicate(Context ctx, RowView rv) {
        Long chainlength = asLong(rv.inc("chainlength"));
        if (chainlength != null && chainlength > ctx.cp.chainlength()) {
            return RowDecision.EXCLUDE;
        }
        return spentTablePredicate(ctx, rv, rv.key("blockhash"), false);
    }

    private static RowDecision matchingPredicate(Context ctx, RowView rv) {
        Object blockhash = rv.inc("blockhash");
        if (blockhash == null) {
            return RowDecision.EXCLUDE; // no owner link => not included (A.6)
        }
        Sha256Hash owner = asHash(blockhash);
        if (owner == null) {
            return RowDecision.EXCLUDE;
        }
        Long cl = asLong(rv.inc("chainlength"));
        if (cl != null && cl > ctx.cp.chainlength()) {
            return RowDecision.EXCLUDE;
        }
        return ctx.ancestry.ownerDecisionForRow(owner);
    }

    private static RowDecision outputsmultiPredicate(Context ctx, RowView rv) {
        String join = objectIdentity(rv.keyColumn("hash"), rv.key("hash")) + ":"
                + objectIdentity(rv.keyColumn("outputindex"), rv.key("outputindex"));
        return ctx.includedOutputs.contains(join) ? RowDecision.INCLUDE : RowDecision.EXCLUDE;
    }

    private static RowDecision paymultisignaddressPredicate(Context ctx, RowView rv) {
        // ROW_HASH table: included columns mirror the key columns.
        String orderId = objectIdentity(rv.incColumn("orderid"), rv.inc("orderid"));
        return ctx.includedPayMultisign.contains(orderId)
                ? RowDecision.INCLUDE : RowDecision.EXCLUDE;
    }

    private static RowDecision securitySnapshotPredicate(Context ctx, RowView rv) {
        Object blockhash = rv.inc("blockhash");
        if (blockhash == null) {
            return RowDecision.EXCLUDE;
        }
        return ownerPredicate(ctx, blockhash);
    }

    private static RowDecision securityEntitlementPredicate(Context ctx, RowView rv) {
        String actionId = objectIdentity(rv.keyColumn("actionid"), rv.key("actionid"));
        if (!ctx.includedSecuritySnapshots.contains(actionId)) {
            return RowDecision.EXCLUDE;
        }
        boolean claimed = Boolean.TRUE.equals(rv.inc("claimed"));
        byte[] claimBlockRaw = asBytes(rv.inc("claimblockhash"));
        if (!claimed) {
            rv.setInc("claimblockhash", null);
            rv.setInc("claimtxhash", null);
            return RowDecision.INCLUDE;
        }
        Sha256Hash claimBlock = asHash(claimBlockRaw);
        if (claimBlock == null) {
            rv.setInc("claimed", false);
            rv.setInc("claimblockhash", null);
            rv.setInc("claimtxhash", null);
            return RowDecision.INCLUDE;
        }
        OwnerDecision d = ctx.ancestry.ownerDecision(claimBlock);
        if (d == OwnerDecision.NOT_ON_ANCESTRY) {
            rv.setInc("claimed", false);
            rv.setInc("claimblockhash", null);
            rv.setInc("claimtxhash", null);
            return RowDecision.INCLUDE;
        }
        if (d == OwnerDecision.DEFER) {
            return RowDecision.DEFER;
        }
        if (d == OwnerDecision.FLOOR_BASELINE) {
            // Claim block at/below the verified floor (or unretained): keep the
            // canonical claimed fields and let floorCheck validate the leaf.
            return RowDecision.FLOOR;
        }
        // Claim block on retained ancestry above the floor: a proven
        // post-floor claim transition.
        return RowDecision.INCLUDE;
    }

    private static RowDecision spendIndexPredicate(Context ctx, RowView rv) {
        Sha256Hash outputBlock = asHash(rv.key("blockhash"));
        Sha256Hash spender = asHash(rv.inc("spenderblockhash"));
        if (outputBlock == null || spender == null) {
            return RowDecision.EXCLUDE;
        }
        OwnerDecision outDecision = ctx.ancestry.ownerDecision(outputBlock);
        if (outDecision == OwnerDecision.NOT_ON_ANCESTRY) {
            return RowDecision.EXCLUDE;
        }
        if (outDecision == OwnerDecision.DEFER) {
            return RowDecision.DEFER;
        }
        OwnerDecision spDecision = ctx.ancestry.ownerDecision(spender);
        if (spDecision == OwnerDecision.NOT_ON_ANCESTRY) {
            return RowDecision.EXCLUDE;
        }
        if (spDecision == OwnerDecision.DEFER) {
            return RowDecision.DEFER;
        }
        Long confirmedCl = asLong(rv.inc("confirmedchainlength"));
        if (confirmedCl == null) {
            throw new FailClosedException("spend_index.confirmedchainlength is null");
        }
        if (confirmedCl < ctx.windowStart || confirmedCl > ctx.cp.chainlength()) {
            return RowDecision.EXCLUDE;
        }
        Long spenderCl = ctx.ancestry.chainlengthForBlock(spender);
        if (spenderCl == null) {
            if (spDecision == OwnerDecision.FLOOR_BASELINE) {
                // Unretained below-floor spender: floor membership validates
                // the canonical leaf.
                return RowDecision.FLOOR;
            }
            return RowDecision.DEFER;
        }
        if (spenderCl < ctx.windowStart || spenderCl > ctx.cp.chainlength()) {
            return RowDecision.EXCLUDE;
        }
        if (outDecision == OwnerDecision.FLOOR_BASELINE
                && spDecision == OwnerDecision.ON_ANCESTRY) {
            // Output at/below the floor but spent on retained ancestry above
            // it: a proven post-floor spend transition.
            return RowDecision.INCLUDE;
        }
        if (outDecision == OwnerDecision.FLOOR_BASELINE
                || spDecision == OwnerDecision.FLOOR_BASELINE) {
            return RowDecision.FLOOR;
        }
        return RowDecision.INCLUDE;
    }

    private static RowDecision stakeBondBurnsPredicate(Context ctx, RowView rv) {
        Sha256Hash bondBlock = asHash(rv.key("blockhash"));
        Sha256Hash burnedBy = asHash(rv.key("burned_by"));
        if (bondBlock == null || burnedBy == null) {
            return RowDecision.EXCLUDE;
        }
        RowDecision owner = ctx.ancestry.ownerDecisionForRow(bondBlock);
        if (owner == RowDecision.EXCLUDE || owner == RowDecision.DEFER) {
            return owner;
        }
        OwnerDecision burner = ctx.ancestry.ownerDecision(burnedBy);
        if (burner == OwnerDecision.NOT_ON_ANCESTRY) {
            return RowDecision.EXCLUDE;
        }
        if (burner == OwnerDecision.DEFER) {
            return RowDecision.DEFER;
        }
        if (burner == OwnerDecision.ON_ANCESTRY) {
            // Burn on retained ancestry above the floor: a proven post-floor
            // burn transition.
            return RowDecision.INCLUDE;
        }
        // Burner at/below the verified floor (or unretained): preserve the
        // canonical fields and let floorCheck validate the leaf.
        return RowDecision.FLOOR;
    }

    private static RowDecision stakeBondsPredicate(Context ctx, RowView rv) {
        RowDecision owner = ownerPredicate(ctx, rv.key("blockhash"));
        if (owner == RowDecision.EXCLUDE || owner == RowDecision.DEFER) {
            return owner;
        }
        Object burnedByRaw = rv.inc("burned_by");
        Sha256Hash burnedBy = asHash(burnedByRaw);
        if (burnedByRaw == null) {
            // Unburned canonically has null burned_at/burned_by.
            rv.setInc("burned_at", null);
            rv.setInc("burned_by", null);
            return owner;
        }
        if (burnedBy == null) {
            rv.setInc("burned_at", null);
            rv.setInc("burned_by", null);
            return owner;
        }
        OwnerDecision d = ctx.ancestry.ownerDecision(burnedBy);
        if (d == OwnerDecision.NOT_ON_ANCESTRY) {
            rv.setInc("burned_at", null);
            rv.setInc("burned_by", null);
            return owner;
        }
        if (d == OwnerDecision.DEFER) {
            return RowDecision.DEFER;
        }
        if (d == OwnerDecision.FLOOR_BASELINE) {
            // Burner at/below the verified floor (or unretained): preserve the
            // canonical burned fields and let floorCheck validate the leaf.
            return RowDecision.FLOOR;
        }
        // Burner on retained ancestry above the floor: a proven post-floor
        // burn transition, authoritative at C even when the bond is a
        // floor-baseline row.
        return RowDecision.INCLUDE;
    }

    private static RowDecision stakeDepositsPredicate(Context ctx, RowView rv) {
        Object blockhash = rv.inc("blockhash");
        if (blockhash == null) {
            return RowDecision.EXCLUDE;
        }
        RowDecision owner = ownerPredicate(ctx, blockhash);
        if (owner == RowDecision.EXCLUDE || owner == RowDecision.DEFER) {
            return owner;
        }
        byte[] pubkey = asBytes(rv.key("pubkey"));
        Sha256Hash ownerBlock = asHash(blockhash);
        if (pubkey == null || pubkey.length == 0 || ownerBlock == null) {
            return RowDecision.EXCLUDE;
        }
        String pubHex = hex(pubkey);
        AncestryFold.Derived derived = ctx.posRules.derivedC();
        if (derived == null) {
            ctx.noteDefer("stake-deposits-derived-unavailable:" + ctx.posRules.derivedDeferReason());
            return RowDecision.DEFER;
        }
        boolean storedSlashed = Boolean.TRUE.equals(rv.inc("slashed"));
        boolean storedExiting = Boolean.TRUE.equals(rv.inc("exiting"));
        Long storedWithdrawableValue = rv.hasInc("withdrawable_epoch")
                ? asLong(rv.inc("withdrawable_epoch")) : null;
        long storedWithdrawable = storedWithdrawableValue == null ? -1L : storedWithdrawableValue;
        List<AncestryFold.BranchGeneration> gens = ctx.posRules.generationsFor(derived, pubHex);
        if (!gens.isEmpty()) {
            AncestryFold.BranchGeneration latest = gens.get(gens.size() - 1);
            setStakeLifecycle(rv, latest.activationEpoch(),
                    latest.slashPosition() >= 0, latest.exitPosition() >= 0,
                    latest.withdrawableEpoch() >= 0 ? latest.withdrawableEpoch() : -1L,
                    false, null);
            if (ctx.randaoMap == null) {
                ctx.randaoMap = ctx.posRules.canonicalRandaoCommitments(derived);
            }
            if (!ctx.randaoMap.complete()) {
                ctx.noteDefer("stake-deposits-randao-unavailable:" + ctx.randaoMap.reason());
                return RowDecision.DEFER;
            }
            if (rv.hasInc("randao_commitment")) {
                rv.setInc("randao_commitment", ctx.randaoMap.commitments().get(pubHex));
            }
            if (owner == RowDecision.FLOOR) {
                return authenticateFloorStakeDecision(ctx, rv, derived, pubHex,
                        storedSlashed, storedExiting, storedWithdrawable);
            }
            return owner;
        }

        // No accepted validator generation: the only valid stake_deposits row
        // without a generation is a canonical applied-slash refund lock keyed
        // by the synthetic mint tx hash.
        boolean rawRefund = Boolean.TRUE.equals(rv.inc("refund_lock"));
        SlashOutcomeLoad load = slashOutcomeLoad(ctx);
        SlashOutcomeInfo match = load.find(pubHex, hashHex(ownerBlock));
        if (match != null) {
            setStakeLifecycle(rv, -1L, true, false, match.withdrawableEpoch(), true, null);
            return owner;
        }
        if (owner == RowDecision.FLOOR) {
            // The windowed floor fold no longer carries the pre-floor STAKE
            // lifecycle needed to rebuild this generation. Preserve the stored
            // canonical fields for unchanged baseline columns, derive any
            // proven above-floor exit/slash transition, and authenticate the
            // baseline leaf against the floor membership image before emitting
            // a changed leaf.
            List<AncestryFold.LifecycleEvent> aboveFloor =
                    aboveFloorLifecycleEvents(ctx, derived, pubHex);
            boolean slashed = storedSlashed;
            boolean exiting = storedExiting;
            long earliestExit = Long.MAX_VALUE;
            long earliestSlash = Long.MAX_VALUE;
            for (AncestryFold.LifecycleEvent ev : aboveFloor) {
                if (ev.kind() == 'L') {
                    slashed = true;
                    earliestSlash = Math.min(earliestSlash, ev.effectivePosition());
                } else if (ev.kind() == 'X') {
                    exiting = true;
                    earliestExit = Math.min(earliestExit, ev.effectivePosition());
                }
            }
            long withdrawable = storedWithdrawable;
            if (withdrawable < 0) {
                long effective = earliestExit != Long.MAX_VALUE ? earliestExit
                        : (earliestSlash != Long.MAX_VALUE ? earliestSlash : -1L);
                if (effective >= 0) {
                    withdrawable = stakeWithdrawableEpoch(ctx, effective);
                    if (withdrawable == Long.MIN_VALUE) {
                        ctx.noteDefer("stake-deposits-withdrawable-overflow");
                        return RowDecision.DEFER;
                    }
                }
            }
            setStakeOffenceLifecycle(rv, slashed, exiting, withdrawable);
            return authenticateFloorStakeDecision(ctx, rv, derived, pubHex,
                    storedSlashed, storedExiting, storedWithdrawable);
        }
        if (rawRefund) {
            if (!load.complete()) {
                ctx.noteDefer("stake-deposits-refund-lock-unavailable:" + load.reason());
                return RowDecision.DEFER;
            }
            return RowDecision.EXCLUDE;
        }
        if (!load.complete()) {
            ctx.noteDefer("stake-deposits-lifecycle-unavailable:" + load.reason());
            return RowDecision.DEFER;
        }
        ctx.noteDefer("stake-deposits-lifecycle-generation-unavailable");
        return RowDecision.DEFER;
    }

    /** Canonical stake lifecycle columns as of the verified floor checkpoint. */
    private record StakeLifecycle(boolean slashed, boolean exiting, long withdrawableEpoch,
            Long baselineAmount, BigInteger referenceAmount) {
    }

    /**
     * Total amount of proven above-floor STAKE top-ups for {@code pubHex} on
     * {@code ancestry(C)}. A floor-baseline row's live amount includes those
     * top-ups while the verified floor image still carries the pre-top-up
     * amount. Returns {@code null} when an above-floor STAKE event amount is
     * not readable so the caller fails closed instead of guessing.
     */
    private static BigInteger aboveFloorStakeTopUpAmount(Context ctx,
            AncestryFold.Derived derived, String pubHex) {
        if (derived == null || derived.lifecycleEvents() == null) {
            return BigInteger.ZERO;
        }
        BigInteger total = BigInteger.ZERO;
        for (AncestryFold.LifecycleEvent ev : derived.lifecycleEvents()) {
            if (ev == null || ev.kind() != 'S' || ev.pubkey() == null
                    || !pubHex.equals(hex(ev.pubkey()))) {
                continue;
            }
            if (ctx.ancestry.ownerDecision(ev.blockHash()) != OwnerDecision.ON_ANCESTRY) {
                continue;
            }
            BigInteger amount = stakeEventAmount(ctx, ev.blockHash());
            if (amount == null) {
                return null;
            }
            total = total.add(amount);
        }
        return total;
    }

    private static BigInteger stakeEventAmount(Context ctx, Sha256Hash blockHash) {
        if (blockHash == null) {
            return null;
        }
        SnapshotCanonicalPosRules.ActionFact af = ctx.posRules.readActionFact(blockHash);
        if (af != null && af.kind() == 'S' && af.amount() != null) {
            return af.amount();
        }
        try {
            Block body = ctx.store.get(blockHash);
            if (body == null) {
                return null;
            }
            StakeRecord record = StakeService.stakeRecordFromBlock(body, ctx.store, ctx.params);
            return record == null ? null : record.getAmount();
        } catch (Exception e) {
            return null;
        }
    }

    private record StakeBaselineResult(FloorCheck check, StakeLifecycle lifecycle) {
    }

    private static long stakeWithdrawableEpoch(Context ctx, long effectivePosition) {
        long slots = Math.max(1L, ctx.cp.slotsPerEpoch());
        try {
            return Math.addExact(effectivePosition / slots,
                    StakeService.withdrawalDelayEpochs(slots));
        } catch (ArithmeticException e) {
            return Long.MIN_VALUE;
        }
    }

    private static StateTree.Leaf stakeDepositsLeaf(RowView rv) {
        CoverageEntry entry = INCLUDE_TABLE_ENTRIES.get("stake_deposits");
        return StateRows.rowLeaf(entry.domainTag(), rv.keyColumns, rv.keys,
                rv.incColumns, rv.incs);
    }

    /**
     * Candidate floor-baseline lifecycle states for a floor-baseline stake row.
     * The first candidate is derived from the retained windowed ancestry
     * events at/below the floor (or the stored columns when no event exists);
     * when an above-floor offence is present, a second candidate strips that
     * offence from the stored columns to cover pre-window offences. Every
     * candidate must still hash to the verified floor membership image.
     */
    private static List<StakeLifecycle> baselineStakeLifecycles(Context ctx,
            AncestryFold.Derived derived, String pubHex, boolean storedSlashed,
            boolean storedExiting, long storedWithdrawable, Long storedAmount) {
        if (storedAmount == null) {
            return List.of();
        }
        BigInteger topUps = aboveFloorStakeTopUpAmount(ctx, derived, pubHex);
        if (topUps == null) {
            return List.of();
        }
        BigInteger leakApplied = ctx.aboveFloorStakeLeakApplied(pubHex);
        if (leakApplied == null) {
            return List.of();
        }
        BigInteger baseline = BigInteger.valueOf(storedAmount)
                .subtract(topUps).add(leakApplied);
        if (baseline.signum() <= 0 || baseline.bitLength() > 63) {
            return List.of();
        }
        Long baselineAmount;
        try {
            baselineAmount = baseline.longValueExact();
        } catch (ArithmeticException e) {
            return List.of();
        }
        // Full-node generation references reconstruct the STAKE event total
        // (floor baseline plus above-floor top-ups); leaks lower the live
        // aggregate without changing the generation's nominal amount.
        BigInteger referenceAmount = baseline.add(topUps);
        boolean preSlashed = false;
        boolean preExiting = false;
        long earliestPreExit = Long.MAX_VALUE;
        long earliestPreSlash = Long.MAX_VALUE;
        boolean aboveSlashed = false;
        boolean aboveExiting = false;
        if (derived != null && derived.lifecycleEvents() != null) {
            for (AncestryFold.LifecycleEvent ev : derived.lifecycleEvents()) {
                if (ev == null || ev.pubkey() == null
                        || !pubHex.equals(hex(ev.pubkey()))) {
                    continue;
                }
                if (ev.kind() != 'X' && ev.kind() != 'L') {
                    continue;
                }
                boolean above = ctx.ancestry.ownerDecision(ev.blockHash())
                        == OwnerDecision.ON_ANCESTRY;
                if (above) {
                    if (ev.kind() == 'L') {
                        aboveSlashed = true;
                    } else {
                        aboveExiting = true;
                    }
                    continue;
                }
                if (ev.kind() == 'L') {
                    preSlashed = true;
                    earliestPreSlash = Math.min(earliestPreSlash, ev.effectivePosition());
                } else {
                    preExiting = true;
                    earliestPreExit = Math.min(earliestPreExit, ev.effectivePosition());
                }
            }
        }
        boolean hasAbove = aboveSlashed || aboveExiting;
        List<StakeLifecycle> candidates = new ArrayList<>();
        if (preSlashed || preExiting) {
            long withdrawable = preExiting
                    ? stakeWithdrawableEpoch(ctx, earliestPreExit)
                    : stakeWithdrawableEpoch(ctx, earliestPreSlash);
            candidates.add(new StakeLifecycle(preSlashed, preExiting, withdrawable,
                    baselineAmount, referenceAmount));
        } else if (hasAbove) {
            candidates.add(new StakeLifecycle(false, false, -1L, baselineAmount,
                    referenceAmount));
        } else {
            candidates.add(new StakeLifecycle(storedSlashed, storedExiting,
                    storedWithdrawable, baselineAmount, referenceAmount));
        }
        if (hasAbove) {
            boolean bSlashed = storedSlashed && !aboveSlashed;
            boolean bExiting = storedExiting && !aboveExiting;
            long bWithdrawable = (bSlashed || bExiting) ? storedWithdrawable : -1L;
            StakeLifecycle stripped = new StakeLifecycle(bSlashed, bExiting, bWithdrawable,
                    baselineAmount, referenceAmount);
            if (!candidates.contains(stripped)) {
                candidates.add(stripped);
            }
        }
        return candidates;
    }

    private static StakeBaselineResult checkStakeBaseline(Context ctx, RowView candidate,
            List<StakeLifecycle> candidates) {
        if (ctx.floor == null) {
            return new StakeBaselineResult(FloorCheck.ALLOW,
                    candidates.isEmpty() ? null : candidates.get(0));
        }
        boolean deferred = false;
        for (StakeLifecycle lifecycle : candidates) {
            if (lifecycle == null) {
                continue;
            }
            if (lifecycle.withdrawableEpoch() == Long.MIN_VALUE) {
                deferred = true;
                continue;
            }
            RowView baseline = candidate.copy();
            setStakeOffenceLifecycle(baseline, lifecycle.slashed(), lifecycle.exiting(),
                    lifecycle.withdrawableEpoch());
            if (lifecycle.baselineAmount() != null && baseline.hasInc("amount")) {
                baseline.setInc("amount", lifecycle.baselineAmount());
            }
            FloorCheck fc = ctx.floorCheck("stake", stakeDepositsLeaf(baseline));
            if (fc == FloorCheck.ALLOW) {
                return new StakeBaselineResult(fc, lifecycle);
            }
            if (fc == FloorCheck.DEFER) {
                deferred = true;
            }
        }
        return new StakeBaselineResult(
                candidates.isEmpty() || deferred ? FloorCheck.DEFER : FloorCheck.EXCLUDE,
                null);
    }

    private static RowDecision authenticateFloorStakeDecision(Context ctx, RowView candidate,
            AncestryFold.Derived derived, String pubHex, boolean storedSlashed,
            boolean storedExiting, long storedWithdrawable) {
        Long storedAmount = asLong(candidate.inc("amount"));
        List<StakeLifecycle> candidates = baselineStakeLifecycles(ctx, derived, pubHex,
                storedSlashed, storedExiting, storedWithdrawable, storedAmount);
        StakeBaselineResult baseline = checkStakeBaseline(ctx, candidate, candidates);
        if (baseline.check() == FloorCheck.DEFER) {
            ctx.noteDefer("owner-below-floor-value-mismatch");
            return RowDecision.DEFER;
        }
        if (baseline.check() != FloorCheck.ALLOW || baseline.lifecycle() == null) {
            return RowDecision.EXCLUDE;
        }
        RowView baselineView = candidate.copy();
        setStakeOffenceLifecycle(baselineView, baseline.lifecycle().slashed(),
                baseline.lifecycle().exiting(), baseline.lifecycle().withdrawableEpoch());
        if (baseline.lifecycle().baselineAmount() != null && baselineView.hasInc("amount")) {
            baselineView.setInc("amount", baseline.lifecycle().baselineAmount());
        }
        StateTree.Leaf candidateLeaf = stakeDepositsLeaf(candidate);
        StateTree.Leaf baselineLeaf = stakeDepositsLeaf(baselineView);
        if (Arrays.equals(candidateLeaf.keyMaterial(), baselineLeaf.keyMaterial())
                && Arrays.equals(candidateLeaf.valueBytes(), baselineLeaf.valueBytes())) {
            // Unchanged floor baseline: let the normal floorCheck path include
            // the leaf (or defer on a value mismatch).
            return RowDecision.FLOOR;
        }
        // A proven above-floor lifecycle transition emitted from an
        // authenticated baseline leaf.
        return RowDecision.INCLUDE;
    }

    private static List<AncestryFold.LifecycleEvent> aboveFloorLifecycleEvents(Context ctx,
            AncestryFold.Derived derived, String pubHex) {
        List<AncestryFold.LifecycleEvent> out = new ArrayList<>();
        if (derived == null || derived.lifecycleEvents() == null) {
            return out;
        }
        for (AncestryFold.LifecycleEvent ev : derived.lifecycleEvents()) {
            if (ev == null || ev.pubkey() == null || !pubHex.equals(hex(ev.pubkey()))) {
                continue;
            }
            if (ev.kind() != 'X' && ev.kind() != 'L') {
                continue;
            }
            if (ctx.ancestry.ownerDecision(ev.blockHash()) == OwnerDecision.ON_ANCESTRY) {
                out.add(ev);
            }
        }
        return out;
    }

    private static void setStakeOffenceLifecycle(RowView rv, boolean slashed, boolean exiting,
            long withdrawableEpoch) {
        if (rv.hasInc("slashed")) {
            rv.setInc("slashed", slashed);
        }
        if (rv.hasInc("exiting")) {
            rv.setInc("exiting", exiting);
        }
        if (rv.hasInc("withdrawable_epoch")) {
            rv.setInc("withdrawable_epoch", withdrawableEpoch);
        }
    }

    private static void setStakeLifecycle(RowView rv, long activatedEpoch, boolean slashed,
            boolean exiting, long withdrawableEpoch, boolean refundLock, byte[] randaoCommitment) {
        if (rv.hasInc("activated_epoch")) {
            rv.setInc("activated_epoch", activatedEpoch);
        }
        if (rv.hasInc("slashed")) {
            rv.setInc("slashed", slashed);
        }
        if (rv.hasInc("exiting")) {
            rv.setInc("exiting", exiting);
        }
        if (rv.hasInc("withdrawable_epoch")) {
            rv.setInc("withdrawable_epoch", withdrawableEpoch);
        }
        if (rv.hasInc("refund_lock")) {
            rv.setInc("refund_lock", refundLock);
        }
        if (rv.hasInc("randao_commitment")) {
            rv.setInc("randao_commitment", randaoCommitment);
        }
    }

    private static final class SlashOutcomeLoad {
        final boolean complete;
        final String reason;
        final Map<String, List<SlashOutcomeInfo>> bySlashBlock;

        SlashOutcomeLoad(boolean complete, String reason,
                Map<String, List<SlashOutcomeInfo>> bySlashBlock) {
            this.complete = complete;
            this.reason = reason;
            this.bySlashBlock = bySlashBlock;
        }

        boolean complete() {
            return complete;
        }

        String reason() {
            return reason;
        }

        SlashOutcomeInfo find(String mintTxHash, String slashBlockHash) {
            List<SlashOutcomeInfo> list = bySlashBlock.get(slashBlockHash);
            if (list == null) {
                return null;
            }
            for (SlashOutcomeInfo info : list) {
                if (mintTxHash != null && mintTxHash.equals(info.mintTxHash())) {
                    return info;
                }
            }
            return null;
        }
    }

    private record SlashOutcomeInfo(String mintTxHash, String slashBlockHash,
            long withdrawableEpoch) {
    }

    private static SlashOutcomeLoad slashOutcomeLoad(Context ctx) {
        if (ctx.slashOutcomeLoad != null) {
            return ctx.slashOutcomeLoad;
        }
        Map<String, List<SlashOutcomeInfo>> bySlash = new HashMap<>();
        boolean complete = true;
        String reason = null;
        TableSnapshot posSnap;
        try {
            posSnap = readTable(ctx, "pos_state", TableFilter.NONE);
        } catch (BlockStoreException e) {
            ctx.slashOutcomeLoad = new SlashOutcomeLoad(false,
                    "pos_state-unreadable:" + e.getMessage(), bySlash);
            return ctx.slashOutcomeLoad;
        }
        if (posSnap != null && posSnap.present) {
            StateRows.Column keyCol = snap_keyColumn(posSnap);
            StateRows.Column valueCol = posSnap.includedColumns.get(0);
            for (Row row : posSnap.rows) {
                RowView rv = new RowView(posSnap, row);
                String service = asString(rv.key("service"));
                String key = asString(rv.key("key"));
                if (!"slashout".equals(service) || key == null) {
                    continue;
                }
                SlashKey slashKey = parseSlashKey(key);
                OwnerDecision slashDecision = ctx.ancestry.ownerDecision(slashKey.slashing());
                OwnerDecision anchorDecision = slashKey.anchor() == null
                        ? OwnerDecision.ON_ANCESTRY
                        : ctx.ancestry.ownerDecision(slashKey.anchor());
                if (slashDecision == OwnerDecision.NOT_ON_ANCESTRY
                        || anchorDecision == OwnerDecision.NOT_ON_ANCESTRY) {
                    continue;
                }
                if (slashDecision == OwnerDecision.DEFER
                        || anchorDecision == OwnerDecision.DEFER) {
                    complete = false;
                    reason = "slashout-ancestry-deferred";
                    continue;
                }
                byte[] value = asBytes(rv.inc("value"));
                if (value == null) {
                    continue;
                }
                boolean floorBaseline = slashDecision == OwnerDecision.FLOOR_BASELINE
                        || anchorDecision == OwnerDecision.FLOOR_BASELINE;
                boolean allFloor = slashDecision == OwnerDecision.FLOOR_BASELINE
                        && (slashKey.anchor() == null
                                || anchorDecision == OwnerDecision.FLOOR_BASELINE);
                if (floorBaseline && !allFloor) {
                    complete = false;
                    reason = "slashout-mixed-floor-position";
                    continue;
                }
                if (floorBaseline) {
                    // A below-floor slashout row is canonical only when the
                    // verified floor membership image authenticates its exact
                    // leaf (key + full outcome value).
                    StateTree.Leaf leaf = StateRows.rowLeaf("pos_state:slashout",
                            List.of(keyCol), List.of(key),
                            List.of(valueCol), List.of((Object) value));
                    FloorCheck fc = ctx.floorCheck("stake", leaf);
                    if (fc == FloorCheck.EXCLUDE) {
                        continue;
                    }
                    if (fc == FloorCheck.DEFER) {
                        complete = false;
                        reason = "slashout-floor-value-mismatch";
                        continue;
                    }
                }
                ParsedSlashOutcome parsed = parseSlashOutcomeValue(key, slashKey.slashing(), value);
                if (parsed == null || parsed.mismatch()
                        || !slashOutcomePositionValid(ctx, parsed)) {
                    continue;
                }
                if (!"applied".equals(parsed.status())) {
                    continue;
                }
                if (!floorBaseline) {
                    SnapshotCanonicalPosRules.Result canonical = ctx.posRules.slashOutcome(
                            slashKey.slashing(), slashKey.anchor(), parsed.status(),
                            slashOutcomeFields(parsed));
                    if (canonical.defer()) {
                        complete = false;
                        reason = "slashout-canonical-" + canonical.reason();
                        continue;
                    }
                    if (!canonical.include()) {
                        continue;
                    }
                }
                if (parsed.mintTxHash() == null) {
                    continue;
                }
                if (parsed.seized().subtract(parsed.penalty()).signum() <= 0) {
                    continue;
                }
                String slashBlock = hashHex(slashKey.slashing());
                bySlash.computeIfAbsent(slashBlock, k -> new ArrayList<>())
                        .add(new SlashOutcomeInfo(parsed.mintTxHash(), slashBlock,
                                parsed.withdrawableEpoch()));
            }
        }
        ctx.slashOutcomeLoad = new SlashOutcomeLoad(complete, reason, bySlash);
        return ctx.slashOutcomeLoad;
    }

    private static final class VaultReleaseIndex {
        final boolean complete;
        final String reason;
        final Set<String> releasedRefs;
        final Set<String> releasedAboveFloorRefs;

        VaultReleaseIndex(boolean complete, String reason, Set<String> releasedRefs,
                Set<String> releasedAboveFloorRefs) {
            this.complete = complete;
            this.reason = reason;
            this.releasedRefs = releasedRefs;
            this.releasedAboveFloorRefs = releasedAboveFloorRefs;
        }

        boolean complete() {
            return complete;
        }

        String reason() {
            return reason;
        }
    }

    private static VaultReleaseIndex vaultReleaseIndex(Context ctx) {
        if (ctx.vaultReleaseIndex != null) {
            return ctx.vaultReleaseIndex;
        }
        Set<String> released = new HashSet<>();
        Set<String> releasedAboveFloor = new HashSet<>();
        long floorChainlength = ctx.floor == null ? Long.MIN_VALUE
                : ctx.floor.floor.checkpointChainlength;
        boolean complete = true;
        String reason = null;
        for (Map.Entry<String, Long> e : ctx.ancestry.onAncestry.entrySet()) {
            if (e.getValue() == null || e.getValue() > ctx.cp.chainlength()) {
                continue;
            }
            Sha256Hash hash = parseHashHex(e.getKey());
            if (hash == null) {
                continue;
            }
            String type = ctx.headers.type(hash);
            if (type == null) {
                Block body;
                try {
                    body = ctx.store.get(hash);
                } catch (Exception ex) {
                    complete = false;
                    reason = "vault-release-block-unreadable:" + hash;
                    continue;
                }
                if (body == null) {
                    complete = false;
                    reason = "vault-release-block-missing:" + hash;
                    continue;
                }
                type = body.getBlockType() == null ? null : body.getBlockType().name();
            }
            if (type == null
                    || !type.toUpperCase(Locale.ROOT).contains("CROSSTANGLE")) {
                continue;
            }
            Block body;
            try {
                body = ctx.store.get(hash);
            } catch (Exception ex) {
                complete = false;
                reason = "vault-release-block-unreadable:" + hash;
                continue;
            }
            if (body == null) {
                complete = false;
                reason = "vault-release-block-missing:" + hash;
                continue;
            }
            if (body.getTransactions() == null) {
                continue;
            }
            for (net.bigtai.core.Transaction tx : body.getTransactions()) {
                if (tx == null || !"VaultReleaseInfo".equals(tx.getDataClassName())
                        || tx.getData() == null) {
                    continue;
                }
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> data = net.bigtai.utils.Json.jsonmapper()
                            .readValue(tx.getData(), Map.class);
                    if (data == null) {
                        continue;
                    }
                    Object chainId = data.get("chainId");
                    Object vaultRef = data.get("vaultRef");
                    if (chainId == null || vaultRef == null) {
                        continue;
                    }
                    String refKey = chainId + "|" + normalizeHashRef(vaultRef.toString());
                    released.add(refKey);
                    if (ctx.floor != null && e.getValue() > floorChainlength) {
                        releasedAboveFloor.add(refKey);
                    }
                } catch (Exception malformed) {
                    complete = false;
                    reason = "vault-release-tx-malformed:" + hash;
                }
            }
        }
        ctx.vaultReleaseIndex = new VaultReleaseIndex(complete, reason, released,
                releasedAboveFloor);
        return ctx.vaultReleaseIndex;
    }

    private static String normalizeHashHex(String s) {
        return s == null ? null : s.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeHashRef(String ref) {
        String r = ref == null ? null : ref.trim().toLowerCase(Locale.ROOT);
        if (r == null) {
            return null;
        }
        int sep = r.indexOf(':');
        return sep >= 0 ? r.substring(0, sep) + r.substring(sep) : r;
    }

    private static RowDecision vaultPredicate(Context ctx, RowView rv) {
        Object pegInRaw = rv.inc("pegInBlockHash");
        if (pegInRaw == null) {
            return RowDecision.EXCLUDE;
        }
        String pegIn = asString(pegInRaw);
        RowDecision owner = ownerPredicate(ctx, pegIn);
        if (owner == RowDecision.EXCLUDE || owner == RowDecision.DEFER) {
            return owner;
        }
        String chainId = asString(rv.key("chainId"));
        if (chainId == null) {
            return RowDecision.EXCLUDE;
        }
        String ref = normalizeHashHex(pegIn) + ":0";
        String releaseKey = chainId + "|" + normalizeHashRef(ref);
        VaultReleaseIndex index = vaultReleaseIndex(ctx);
        boolean released = index.releasedRefs.contains(releaseKey);
        boolean releasedAboveFloor = index.releasedAboveFloorRefs.contains(releaseKey);
        if (!index.complete()) {
            ctx.noteDefer("vault-spent-canonicalization-unavailable:" + index.reason());
            return RowDecision.DEFER;
        }
        if (owner == RowDecision.FLOOR) {
            if (releasedAboveFloor) {
                // A release proven on retained ancestry above the floor is a
                // post-floor transition: the canonical C state is spent even
                // though the floor baseline image still holds spent=false.
                if (rv.hasInc("spent")) {
                    rv.setInc("spent", true);
                }
                return RowDecision.INCLUDE;
            }
            // The floor membership image proves the baseline row; pre-floor
            // releases belong to that baseline. Preserve the canonical stored
            // spent flag so the floor value-hash check (not this predicate)
            // verifies it.
            boolean baselineSpent = released || Boolean.TRUE.equals(rv.inc("spent"));
            if (rv.hasInc("spent")) {
                rv.setInc("spent", baselineSpent);
            }
            return owner;
        }
        if (rv.hasInc("spent")) {
            rv.setInc("spent", released);
        }
        return owner;
    }

    /**
     * Result of canonicalizing {@code spent}/{@code spenderblockhash}. A
     * {@code FLOOR} decision preserves the canonical stored fields and must be
     * validated against the verified floor membership; a
     * {@code postFloorTransition} is a spend proven by retained ancestry above
     * the floor and is authoritative at C regardless of the owner's floor
     * baseline.
     */
    private record SpentDecision(RowDecision decision, boolean postFloorTransition) {
        static SpentDecision plain(RowDecision decision) {
            return new SpentDecision(decision, false);
        }
    }

    /**
     * Canonicalizes spent/spenderblockhash after the owner filter. Returns
     * INCLUDE (possibly normalized to unspent, or a post-floor transition),
     * FLOOR (floor-baseline reference to be validated by floorCheck), EXCLUDE
     * (spent outside the partial window), or DEFER (spender ancestry/link
     * cannot be proven).
     */
    private static SpentDecision normalizeSpent(Context ctx, RowView rv, boolean partialWindow) {
        if (!rv.hasInc("spent") || !rv.hasInc("spenderblockhash")) {
            return SpentDecision.plain(RowDecision.INCLUDE);
        }
        boolean spent = Boolean.TRUE.equals(rv.inc("spent"));
        byte[] spenderRaw = asBytes(rv.inc("spenderblockhash"));
        if (!spent) {
            rv.setInc("spenderblockhash", null);
            return SpentDecision.plain(RowDecision.INCLUDE);
        }
        Sha256Hash spender = asHash(spenderRaw);
        if (spender == null) {
            rv.setInc("spent", false);
            rv.setInc("spenderblockhash", null);
            return SpentDecision.plain(RowDecision.INCLUDE);
        }
        OwnerDecision d = ctx.ancestry.ownerDecision(spender);
        if (d == OwnerDecision.NOT_ON_ANCESTRY) {
            rv.setInc("spent", false);
            rv.setInc("spenderblockhash", null);
            return SpentDecision.plain(RowDecision.INCLUDE);
        }
        if (d == OwnerDecision.DEFER) {
            return SpentDecision.plain(RowDecision.DEFER);
        }
        if (d == OwnerDecision.FLOOR_BASELINE) {
            Long cl = ctx.ancestry.chainlengthForBlock(spender);
            if (cl != null) {
                if (cl > ctx.cp.chainlength()) {
                    return SpentDecision.plain(RowDecision.DEFER);
                }
                if (partialWindow && cl < ctx.windowStart) {
                    return SpentDecision.plain(RowDecision.EXCLUDE);
                }
            }
            // Spender at/below the verified floor (or unretained). Preserve the
            // canonical stored spent/spenderblockhash fields; floorCheck
            // validates the leaf against the verified floor membership.
            return SpentDecision.plain(RowDecision.FLOOR);
        }
        Long cl = ctx.ancestry.chainlengthForBlock(spender);
        if (cl == null || cl > ctx.cp.chainlength()) {
            return SpentDecision.plain(RowDecision.DEFER);
        }
        if (partialWindow && cl < ctx.windowStart) {
            return SpentDecision.plain(RowDecision.EXCLUDE);
        }
        // ON_ANCESTRY: when a floor exists the spender is above the floor, so
        // the stored spent fields are a proven post-floor transition.
        return new SpentDecision(RowDecision.INCLUDE, ctx.floor != null);
    }

    private static void trackIncluded(Context ctx, String table, RowView rv) {
        switch (table) {
            case "outputs" -> {
                String join = objectIdentity(rv.keyColumn("hash"), rv.key("hash")) + ":"
                        + objectIdentity(rv.keyColumn("outputindex"), rv.key("outputindex"));
                ctx.includedOutputs.add(join);
            }
            case "paymultisign" -> ctx.includedPayMultisign.add(
                    objectIdentity(rv.keyColumn("orderid"), rv.key("orderid")));
            case "security_snapshot" -> ctx.includedSecuritySnapshots.add(
                    objectIdentity(rv.keyColumn("actionid"), rv.key("actionid")));
            default -> {
            }
        }
    }

    // ------------------------------------------------------------------
    // pos_state Include services (A.3/A.7)
    // ------------------------------------------------------------------

    private static void processPosState(Context ctx, CoverageEntry tableEntry)
            throws BlockStoreException {
        TableSnapshot snap = readTable(ctx, "pos_state", TableFilter.NONE);
        if (snap == null || !snap.present) {
            return;
        }
        // Group rows by service deterministically.
        Map<String, List<PosRow>> byService = new TreeMap<>();
        for (Row row : snap.rows) {
            RowView rv = new RowView(snap, row);
            String service = asString(rv.key("service"));
            String key = asString(rv.key("key"));
            if (service == null || key == null) {
                throw new FailClosedException("pos_state service/key is null");
            }
            Object value = rv.inc("value");
            byService.computeIfAbsent(service, k -> new ArrayList<>())
                    .add(new PosRow(key, asBytes(value)));
        }
        StateRows.Column valueColumn = snap.includedColumns.get(0);
        StateRows.Column keyColumn = snap_keyColumn(snap);
        long[] posValidatorsSeen = new long[] {0};
        for (Map.Entry<String, List<PosRow>> e : byService.entrySet()) {
            String serviceName = e.getKey();
            List<PosRow> rows = e.getValue();
            CoverageEntry service = SERVICE_ENTRIES.get(serviceName);
            if (service == null) {
                throw new FailClosedException("unknown pos_state service " + serviceName);
            }
            if (service.classCode() != CoverageEntry.CLASS_INCLUDE
                    && service.classCode() != CoverageEntry.CLASS_MIXED) {
                continue; // Node-local/Derived-recompute row: never in root.
            }
            if (serviceName.equals("randao") || serviceName.equals("fee")) {
                // Canonical singletons are produced from ancestry(C), never from
                // a local row; validate no unknown keys remain unclassified.
                if (serviceName.equals("randao")) {
                    for (PosRow row : rows) {
                        serviceRowDecision(ctx, service, row.key, row.value, Map.of());
                    }
                }
                continue;
            }
            if (serviceName.equals("posvalidators")) {
                posValidatorsSeen[0] += rows.size();
                for (PosRow row : rows) {
                    ctx.posStateKeysSeen.add(row.key);
                }
            }
            boolean withdraw = serviceName.equals("withdraw");
            WithdrawReleaseEpochs withdrawEpochs = withdraw
                    ? collectWithdrawReleaseEpochs(ctx, service, rows)
                    : WithdrawReleaseEpochs.empty();
            Map<String, SnapshotCanonicalPosRules.LegacyBranchState> legacyBranchStates =
                    (serviceName.equals("posslash") || serviceName.equals("posexit"))
                            ? legacyBranchStates(ctx, rows) : Map.of();
            for (PosRow row : rows) {
                ctx.pendingDeferReason = null;
                RowDecision decision = withdraw
                        ? withdrawRowDecision(ctx, row.key, withdrawEpochs)
                        : serviceRowDecision(ctx, service, row.key, row.value, legacyBranchStates);
                if (decision != RowDecision.INCLUDE && decision != RowDecision.FLOOR) {
                    if (decision == RowDecision.DEFER) {
                        String specific = ctx.takeDeferReason();
                        ctx.deferRow("pos_state:" + serviceName,
                                specific == null ? "service-row-deferred" : specific);
                    }
                    continue;
                }
                StateTree.Leaf leaf = StateRows.rowLeaf(service.domainTag(),
                        List.of(keyColumn), List.of(row.key),
                        List.of(valueColumn), List.of((Object) row.value));
                if (decision == RowDecision.FLOOR) {
                    FloorCheck fc = ctx.floorCheck(service.module(), leaf);
                    if (fc != FloorCheck.ALLOW) {
                        if (fc == FloorCheck.DEFER) {
                            ctx.deferRow("pos_state:" + serviceName,
                                    "owner-below-floor-value-mismatch");
                        }
                        continue;
                    }
                }
                ctx.addLeaf(service.module(), leaf);
                ctx.count("pos_state");
                ctx.count("pos_state:" + serviceName);
            }
        }
        produceCanonicalSingletons(ctx, keyColumn, valueColumn);
        checkPosValidatorsCompleteness(ctx, posValidatorsSeen[0]);
    }

    private record PosRow(String key, byte[] value) {
    }

    private static StateRows.Column snap_keyColumn(TableSnapshot snap) {
        if (snap.keyColumns.size() != 2 || !snap.keyColumns.get(0).name().equals("service")
                || !snap.keyColumns.get(1).name().equals("key")) {
            throw new FailClosedException("pos_state key columns must be service,key");
        }
        return snap.keyColumns.get(1);
    }

    private enum ServiceDecision {
        INCLUDE, EXCLUDE, FLOOR, POST_FLOOR, DEFER
    }

    private static ServiceDecision serviceDecisionFromOwner(OwnerDecision d) {
        return switch (d) {
            case ON_ANCESTRY -> ServiceDecision.INCLUDE;
            case NOT_ON_ANCESTRY -> ServiceDecision.EXCLUDE;
            case FLOOR_BASELINE -> ServiceDecision.FLOOR;
            case DEFER -> ServiceDecision.DEFER;
        };
    }

    private static RowDecision toRowDecision(ServiceDecision d) {
        return switch (d) {
            case INCLUDE, POST_FLOOR -> RowDecision.INCLUDE;
            case EXCLUDE -> RowDecision.EXCLUDE;
            case FLOOR -> RowDecision.FLOOR;
            case DEFER -> RowDecision.DEFER;
        };
    }

    private static ServiceDecision combine(ServiceDecision a, ServiceDecision b) {
        if (a == ServiceDecision.EXCLUDE || b == ServiceDecision.EXCLUDE) {
            return ServiceDecision.EXCLUDE;
        }
        if (a == ServiceDecision.DEFER || b == ServiceDecision.DEFER) {
            return ServiceDecision.DEFER;
        }
        if (a == ServiceDecision.POST_FLOOR || b == ServiceDecision.POST_FLOOR) {
            return ServiceDecision.POST_FLOOR;
        }
        if (a == ServiceDecision.INCLUDE || b == ServiceDecision.INCLUDE) {
            // One reference on retained ancestry above the floor makes the row
            // a proven post-floor transition even when the other reference is
            // a floor-baseline block.
            return a == ServiceDecision.FLOOR || b == ServiceDecision.FLOOR
                    ? ServiceDecision.POST_FLOOR : ServiceDecision.INCLUDE;
        }
        return ServiceDecision.FLOOR;
    }

    private static ServiceDecision checkAncestry(Context ctx, Sha256Hash hash) {
        if (hash == null) {
            return ServiceDecision.DEFER;
        }
        return serviceDecisionFromOwner(ctx.ancestry.ownerDecision(hash));
    }

    private static RowDecision serviceRowDecision(Context ctx, CoverageEntry service, String key,
            byte[] value, Map<String, SnapshotCanonicalPosRules.LegacyBranchState> legacyBranchStates) {
        String name = service.name();
        return switch (name) {
            case "brfact" -> toRowDecision(brfactRow(ctx, key));
            case "postx" -> toRowDecision(postxRow(ctx, key));
            case "ordersettle" -> toRowDecision(ownerHashRow(ctx, parseHashHex(key)));
            case "posslash_ev" -> posRuleDecision(ctx, ctx.posRules.posSlashEv(key, value));
            case "posslash", "posexit" -> posRuleDecision(ctx,
                    ctx.posRules.slashOrExit(name, key, value, legacyStateFor(key, legacyBranchStates)));
            case "slashout", "slashprogress" -> slashOutcomeRowDecision(ctx, name, key, value);
            case "slotmap" -> toRowDecision(slotmapRow(ctx, key, value));
            case "stakeact", "stakeconf" -> toRowDecision(stakeLedgerRow(ctx, key));
            case "pospreimg" -> toRowDecision(ownerHashRow(ctx, parseHashHex(key)));
            case "exitnonce" -> posRuleDecision(ctx, ctx.posRules.exitNonce(key, value));
            case "genseed" -> posRuleDecision(ctx, ctx.posRules.genseed(key, value));
            case "bridge_confirm" -> toRowDecision(bridgeConfirmRow(ctx, key));
            case "refout" -> toRowDecision(refoutRow(ctx, key));
            case "posvalidators" -> toRowDecision(posvalidatorsRow(ctx, key));
            case "randao" -> skipRandaoLocalRow(ctx, key);
            case "fee" -> RowDecision.EXCLUDE;
            case "pos" -> toRowDecision(posBridgeRow(ctx, key, value));
            case "leak" -> toRowDecision(leakRow(ctx, key, value));
            case "withdraw" -> withdrawRowDecision(ctx, key, WithdrawReleaseEpochs.empty());
            default -> throw new FailClosedException("no A.7 predicate for Include service " + name);
        };
    }

    private static RowDecision posRuleDecision(Context ctx,
            SnapshotCanonicalPosRules.Result result) {
        return switch (result.decision()) {
            case INCLUDE -> RowDecision.INCLUDE;
            case EXCLUDE -> RowDecision.EXCLUDE;
            case FLOOR -> RowDecision.FLOOR;
            case DEFER -> {
                ctx.noteDefer(result.reason());
                yield RowDecision.DEFER;
            }
        };
    }

    private static SnapshotCanonicalPosRules.LegacyBranchState legacyStateFor(String key,
            Map<String, SnapshotCanonicalPosRules.LegacyBranchState> states) {
        int sep = key.indexOf(':');
        String pub = sep > 0 ? key.substring(0, sep) : key;
        return states.getOrDefault(SnapshotCanonicalPosRules.normalizeHex(pub),
                SnapshotCanonicalPosRules.LegacyBranchState.NONE);
    }

    /**
     * On-ancestry branch-row presence per pubkey for the legacy posslash/posexit
     * suppression rule (A.7). Off-ancestry/sibling branch rows do not suppress
     * the legacy row; missing ancestry data defers the legacy row.
     */
    private static Map<String, SnapshotCanonicalPosRules.LegacyBranchState> legacyBranchStates(
            Context ctx, List<PosRow> rows) {
        Map<String, SnapshotCanonicalPosRules.LegacyBranchState> out = new HashMap<>();
        for (PosRow row : rows) {
            int sep = row.key.indexOf(':');
            if (sep <= 0) {
                continue;
            }
            String pub = SnapshotCanonicalPosRules.normalizeHex(row.key.substring(0, sep));
            SnapshotCanonicalPosRules.Result r = ctx.posRules.branchBeaconOnAncestry(row.key);
            SnapshotCanonicalPosRules.LegacyBranchState state =
                    r.include() ? SnapshotCanonicalPosRules.LegacyBranchState.ON_ANCESTRY
                            : (r.defer() ? SnapshotCanonicalPosRules.LegacyBranchState.DEFER
                                    : SnapshotCanonicalPosRules.LegacyBranchState.NONE);
            SnapshotCanonicalPosRules.LegacyBranchState prior = out.get(pub);
            if (state == SnapshotCanonicalPosRules.LegacyBranchState.ON_ANCESTRY) {
                out.put(pub, state);
            } else if (state == SnapshotCanonicalPosRules.LegacyBranchState.DEFER
                    && prior != SnapshotCanonicalPosRules.LegacyBranchState.ON_ANCESTRY) {
                out.put(pub, state);
            } else if (prior == null) {
                out.put(pub, state);
            }
        }
        return out;
    }

    private static RowDecision skipRandaoLocalRow(Context ctx, String key) {
        if (key.equals("fseed") || key.equals("fsep")) {
            return RowDecision.EXCLUDE; // canonical singleton computed below
        }
        if (key.startsWith("withheld_")) {
            return RowDecision.EXCLUDE; // Derived-recompute
        }
        throw new FailClosedException("unknown randao key " + key);
    }

    private static ServiceDecision ownerHashRow(Context ctx, Sha256Hash hash) {
        if (hash == null) {
            throw new FailClosedException("malformed block hash in pos_state key");
        }
        return checkAncestry(ctx, hash);
    }

    private static ServiceDecision brfactRow(Context ctx, String key) {
        Sha256Hash block = null;
        if (key.startsWith("b_") || key.startsWith("a_")) {
            block = parseHashHex(key.substring(2));
        } else if (key.startsWith("xn_") || key.startsWith("ti_")) {
            block = parseHashHex(key.substring(3));
        } else if (key.startsWith("tx_")) {
            int last = key.lastIndexOf('_');
            if (last > 3) {
                block = parseHashHex(key.substring(last + 1));
            }
        } else if (key.startsWith("xi_")) {
            int last = key.lastIndexOf(':');
            if (last > 3) {
                block = parseHashHex(key.substring(last + 1));
            }
        } else {
            throw new FailClosedException("unknown brfact key " + key);
        }
        if (block == null) {
            throw new FailClosedException("malformed brfact key " + key);
        }
        ServiceDecision owner = checkAncestry(ctx, block);
        if (owner == ServiceDecision.EXCLUDE || owner == ServiceDecision.DEFER) {
            return owner;
        }
        Long cl = ctx.ancestry.chainlengthForBlock(block);
        if (cl != null) {
            if (cl < ctx.windowStart || cl > ctx.cp.chainlength()) {
                return ServiceDecision.EXCLUDE;
            }
            return owner;
        }
        if (owner == ServiceDecision.FLOOR) {
            // An unretained at/below-floor block: the floor membership image
            // validates the exact canonical leaf.
            return ServiceDecision.FLOOR;
        }
        return ServiceDecision.DEFER;
    }

    private static ServiceDecision postxRow(Context ctx, String key) {
        Sha256Hash block;
        Sha256Hash beacon = null;
        if (key.startsWith("x_")) {
            block = parseHashHex(key.substring(2));
        } else if (key.startsWith("b_") || key.startsWith("p_")) {
            String rest = key.substring(2);
            int sep = rest.indexOf('_');
            if (sep <= 0) {
                throw new FailClosedException("malformed postx key " + key);
            }
            beacon = parseHashHex(rest.substring(0, sep));
            block = parseHashHex(rest.substring(sep + 1));
        } else {
            throw new FailClosedException("unknown postx key " + key);
        }
        if (block == null || (beacon == null && !key.startsWith("x_"))) {
            throw new FailClosedException("malformed postx key " + key);
        }
        ServiceDecision d = checkAncestry(ctx, block);
        if (beacon != null) {
            d = combine(d, checkAncestry(ctx, beacon));
        }
        return d;
    }

    private record SlashKey(Sha256Hash anchor, Sha256Hash slashing) {
    }

    private static SlashKey parseSlashKey(String key) {
        String[] parts = key.split("\\|", -1);
        if (parts.length > 2) {
            throw new FailClosedException("malformed slashout/slashprogress key " + key);
        }
        Sha256Hash slashing;
        Sha256Hash anchor = null;
        if (parts.length == 2) {
            anchor = parseHashHex(parts[0]);
            slashing = parseHashHex(parts[1]);
        } else {
            slashing = parseHashHex(parts[0]);
        }
        if (slashing == null || (parts.length == 2 && anchor == null)) {
            throw new FailClosedException("malformed slashout/slashprogress key " + key);
        }
        return new SlashKey(anchor, slashing);
    }

    private record ParsedSlashOutcome(String status, String pubkeyHex, Sha256Hash generation,
            byte[] withdrawalCredentials, BigInteger amount, long activatedEpoch,
            long stakeWithdrawableEpoch, boolean exiting, boolean slashed,
            Sha256Hash stakeTxHash, BigInteger seized, BigInteger penalty, boolean minted,
            long burnPosition, long confirmingPosition, long withdrawableEpoch,
            BigInteger refund, BigInteger reporterReward, String mintTxHash,
            Sha256Hash slashBlock) {
        boolean mismatch() {
            return "__mismatch__".equals(status);
        }
    }

    /**
     * Strict shape parse for a {@code slashout} value. Returns null when no
     * value is stored (the caller treats that as unclassifiable). The rich
     * fields are validated for canonical shape and internal arithmetic; the
     * outcome itself is bound to on-ancestry facts separately.
     */
    private static ParsedSlashOutcome parseSlashOutcomeValue(String key, Sha256Hash expectedSlash,
            byte[] value) {
        if (value == null) {
            return null;
        }
        String[] p = new String(value, StandardCharsets.UTF_8).split("\\|", -1);
        if (p.length < 20 || (!"applied".equals(p[0]) && !"noop".equals(p[0]))) {
            throw new FailClosedException("malformed slashout value for " + key);
        }
        Sha256Hash namedSlash = parseHashHex(p[19]);
        if (namedSlash == null) {
            throw new FailClosedException("malformed slashout block hash for " + key);
        }
        String pubkeyHex = null;
        if (!"-".equals(p[1]) && !p[1].isEmpty()) {
            if (!isHexString(p[1])) {
                throw new FailClosedException("malformed slashout pubkey for " + key);
            }
            pubkeyHex = p[1].toLowerCase(Locale.ROOT);
        }
        if ("applied".equals(p[0]) && pubkeyHex == null) {
            throw new FailClosedException("applied slashout missing pubkey for " + key);
        }
        Sha256Hash generation = null;
        if (!"-".equals(p[2]) && !p[2].isEmpty()) {
            generation = parseHashHex(p[2]);
            if (generation == null) {
                throw new FailClosedException("malformed slashout generation for " + key);
            }
        }
        BigInteger amount;
        try {
            amount = new BigInteger(p[3]);
        } catch (NumberFormatException e) {
            throw new FailClosedException("malformed slashout stake amount for " + key, e);
        }
        if (amount.signum() < 0) {
            throw new FailClosedException("negative slashout stake amount for " + key);
        }
        byte[] withdrawalCredentials = null;
        if (!"-".equals(p[4]) && !p[4].isEmpty()) {
            if (!isHexString(p[4])) {
                throw new FailClosedException("malformed slashout credentials for " + key);
            }
            withdrawalCredentials = SnapshotCanonicalPosRules.decodeHex(p[4]);
            if (withdrawalCredentials == null) {
                throw new FailClosedException("malformed slashout credentials for " + key);
            }
        }
        long activatedEpoch;
        long stakeWithdrawableEpoch;
        long burnPosition;
        long confirmingPosition;
        long withdrawable;
        try {
            activatedEpoch = Long.parseLong(p[5]);
            stakeWithdrawableEpoch = Long.parseLong(p[6]);
            burnPosition = Long.parseLong(p[13]);
            confirmingPosition = Long.parseLong(p[14]);
            withdrawable = Long.parseLong(p[15]);
        } catch (NumberFormatException e) {
            throw new FailClosedException("malformed slashout numeric field for " + key, e);
        }
        if (activatedEpoch < -1L || stakeWithdrawableEpoch < -1L
                || burnPosition < -1L || confirmingPosition < -1L || withdrawable < -1L) {
            throw new FailClosedException("negative slashout position for " + key);
        }
        if (!"true".equals(p[7]) && !"false".equals(p[7])
                || !"true".equals(p[8]) && !"false".equals(p[8])
                || !"true".equals(p[12]) && !"false".equals(p[12])) {
            throw new FailClosedException("malformed slashout flag for " + key);
        }
        Sha256Hash stakeTxHash = null;
        if (!"-".equals(p[9]) && !p[9].isEmpty()) {
            stakeTxHash = parseHashHex(p[9]);
            if (stakeTxHash == null) {
                throw new FailClosedException("malformed slashout stake tx for " + key);
            }
        }
        BigInteger seized;
        BigInteger penalty;
        BigInteger refund;
        BigInteger reporterReward;
        try {
            seized = new BigInteger(p[10]);
            penalty = new BigInteger(p[11]);
            if ("-".equals(p[16]) || p[16].isEmpty()
                    || "-".equals(p[17]) || p[17].isEmpty()) {
                throw new FailClosedException("missing slashout refund/reporter field for " + key);
            }
            refund = new BigInteger(p[16]);
            reporterReward = new BigInteger(p[17]);
        } catch (NumberFormatException e) {
            throw new FailClosedException("malformed slashout rich field for " + key, e);
        }
        if (seized.signum() < 0 || penalty.signum() < 0
                || refund.signum() < 0 || reporterReward.signum() < 0) {
            throw new FailClosedException("negative slashout rich field for " + key);
        }
        String mintTx = null;
        if (!"-".equals(p[18]) && !p[18].isEmpty()) {
            if (parseHashHex(p[18]) == null) {
                throw new FailClosedException("malformed slashout mint tx for " + key);
            }
            mintTx = p[18].toLowerCase(Locale.ROOT);
        }
        boolean mismatch = (expectedSlash != null && !namedSlash.equals(expectedSlash))
                || penalty.compareTo(seized) > 0
                || !refund.equals(seized.subtract(penalty).max(BigInteger.ZERO))
                || !reporterReward.equals(penalty.divide(
                        BigInteger.valueOf(StakeService.WHISTLEBLOWER_REWARD_DIVISOR)))
                || burnPosition != confirmingPosition;
        if (mismatch) {
            return new ParsedSlashOutcome("__mismatch__", pubkeyHex, generation,
                    withdrawalCredentials, amount, activatedEpoch, stakeWithdrawableEpoch,
                    Boolean.parseBoolean(p[7]), Boolean.parseBoolean(p[8]), stakeTxHash,
                    seized, penalty, Boolean.parseBoolean(p[12]), burnPosition,
                    confirmingPosition, withdrawable, refund, reporterReward, mintTx,
                    namedSlash);
        }
        return new ParsedSlashOutcome(p[0], pubkeyHex, generation, withdrawalCredentials,
                amount, activatedEpoch, stakeWithdrawableEpoch, Boolean.parseBoolean(p[7]),
                Boolean.parseBoolean(p[8]), stakeTxHash, seized, penalty,
                Boolean.parseBoolean(p[12]), burnPosition, confirmingPosition, withdrawable,
                refund, reporterReward, mintTx, namedSlash);
    }

    private record ParsedSlashProgress(BigInteger seized, BigInteger penalty, boolean minted) {
    }

    private static ParsedSlashProgress parseSlashProgressValue(String key, byte[] value) {
        if (value == null) {
            throw new FailClosedException("missing slashprogress value for " + key);
        }
        String[] p = new String(value, StandardCharsets.UTF_8).split("\\|", -1);
        if (p.length != 3) {
            throw new FailClosedException("malformed slashprogress value for " + key);
        }
        BigInteger seized;
        BigInteger penalty;
        try {
            seized = new BigInteger(p[0]);
            penalty = new BigInteger(p[1]);
            if (seized.signum() < 0 || penalty.signum() < 0) {
                throw new FailClosedException("negative slashprogress amount for " + key);
            }
            if (penalty.compareTo(seized) > 0) {
                throw new FailClosedException("slashprogress penalty exceeds seized for " + key);
            }
        } catch (NumberFormatException e) {
            throw new FailClosedException("malformed slashprogress amount for " + key, e);
        }
        if (!"true".equals(p[2]) && !"false".equals(p[2])) {
            throw new FailClosedException("malformed slashprogress minted flag for " + key);
        }
        return new ParsedSlashProgress(seized, penalty, "true".equals(p[2]));
    }

    private static RowDecision slashOutcomeRowDecision(Context ctx, String service, String key,
            byte[] value) {
        SlashKey parsed = parseSlashKey(key);
        SlashKey slashKey = parsed;
        OwnerDecision slashOwner = ctx.ancestry.ownerDecision(slashKey.slashing());
        OwnerDecision anchorOwner = slashKey.anchor() == null
                ? OwnerDecision.ON_ANCESTRY : ctx.ancestry.ownerDecision(slashKey.anchor());
        if (slashOwner == OwnerDecision.NOT_ON_ANCESTRY
                || anchorOwner == OwnerDecision.NOT_ON_ANCESTRY) {
            return RowDecision.EXCLUDE;
        }
        if (slashOwner == OwnerDecision.DEFER || anchorOwner == OwnerDecision.DEFER) {
            ctx.noteDefer(service + "-key-ancestry-deferred");
            return RowDecision.DEFER;
        }
        boolean anyFloor = slashOwner == OwnerDecision.FLOOR_BASELINE
                || anchorOwner == OwnerDecision.FLOOR_BASELINE;
        boolean allFloor = slashOwner == OwnerDecision.FLOOR_BASELINE
                && (slashKey.anchor() == null || anchorOwner == OwnerDecision.FLOOR_BASELINE);
        if (anyFloor && !allFloor) {
            ctx.noteDefer(service + "-mixed-floor-position");
            return RowDecision.DEFER;
        }

        if ("slashout".equals(service)) {
            ParsedSlashOutcome outcome = parseSlashOutcomeValue(key, slashKey.slashing(), value);
            if (outcome != null) {
                if (outcome.mismatch() || !slashOutcomePositionValid(ctx, outcome)) {
                    return RowDecision.EXCLUDE; // value names a different slashing block
                }
                if (!allFloor) {
                    SnapshotCanonicalPosRules.Result canonical = ctx.posRules.slashOutcome(
                            slashKey.slashing(), slashKey.anchor(), outcome.status(),
                            slashOutcomeFields(outcome));
                    RowDecision ruled = posRuleDecision(ctx, canonical);
                    if (ruled != RowDecision.INCLUDE) {
                        return ruled;
                    }
                }
            }
        } else {
            ParsedSlashProgress progress = parseSlashProgressValue(key, value);
            if (!allFloor) {
                SnapshotCanonicalPosRules.Result canonical = ctx.posRules.slashProgress(
                        slashKey.slashing(), slashKey.anchor(), progress.seized(),
                        progress.penalty(), progress.minted());
                RowDecision ruled = posRuleDecision(ctx, canonical);
                if (ruled != RowDecision.INCLUDE) {
                    return ruled;
                }
            }
        }
        return allFloor ? RowDecision.FLOOR : RowDecision.INCLUDE;
    }

    private static SnapshotCanonicalPosRules.SlashOutcomeFields slashOutcomeFields(
            ParsedSlashOutcome parsed) {
        return new SnapshotCanonicalPosRules.SlashOutcomeFields(parsed.generation(),
                parsed.pubkeyHex(), parsed.withdrawalCredentials(), parsed.stakeTxHash(),
                parsed.amount(), parsed.burnPosition(), parsed.confirmingPosition(),
                parsed.withdrawableEpoch(), parsed.seized(), parsed.penalty());
    }

    /**
     * Deterministic slashout position/withdrawable arithmetic independent of
     * the confirming anchor (so it also checks floor-baseline rows): the burn
     * and confirming positions are the same recorded evaluation position and
     * the withdrawable epoch is that position's chain epoch plus the protocol
     * withdrawal delay ({@code -1} when the position is unknown).
     */
    private static boolean slashOutcomePositionValid(Context ctx, ParsedSlashOutcome outcome) {
        if (outcome.burnPosition() != outcome.confirmingPosition()) {
            return false;
        }
        long slots = Math.max(1L, ctx.cp.slotsPerEpoch());
        if (outcome.burnPosition() >= 0) {
            long expected;
            try {
                expected = Math.addExact(outcome.burnPosition() / slots,
                        StakeService.withdrawalDelayEpochs(slots));
            } catch (ArithmeticException e) {
                return false;
            }
            return outcome.withdrawableEpoch() == expected;
        }
        return outcome.withdrawableEpoch() == -1L;
    }

    private static ServiceDecision slotmapRow(Context ctx, String key, byte[] value) {
        if (!key.startsWith("beacon_")) {
            throw new FailClosedException("unknown slotmap key " + key);
        }
        long slot;
        try {
            slot = Long.parseLong(key.substring("beacon_".length()));
        } catch (NumberFormatException e) {
            throw new FailClosedException("malformed slotmap key " + key, e);
        }
        if (!SnapshotSelector.inSlotWindow(slot, ctx.cp.slot(), ctx.cp.slotsPerEpoch())) {
            return ServiceDecision.EXCLUDE;
        }
        if (value == null || value.length != 32) {
            throw new FailClosedException("malformed slotmap beacon value for " + key);
        }
        Sha256Hash beacon = hashFromBytes(value);
        ServiceDecision d = checkAncestry(ctx, beacon);
        if (d == ServiceDecision.EXCLUDE || d == ServiceDecision.DEFER) {
            return d;
        }
        Long headerSlot = ctx.headers.slot(beacon);
        if (headerSlot != null && headerSlot != slot) {
            return ServiceDecision.EXCLUDE;
        }
        return d;
    }

    private static ServiceDecision stakeLedgerRow(Context ctx, String key) {
        int sep = key.indexOf(':');
        String stakeHex = sep > 0 ? key.substring(0, sep) : key;
        Sha256Hash stakeBlock = parseHashHex(stakeHex);
        if (stakeBlock == null) {
            throw new FailClosedException("malformed stakeact/stakeconf key " + key);
        }
        ServiceDecision d = checkAncestry(ctx, stakeBlock);
        if (sep > 0) {
            Sha256Hash beacon = parseHashHex(key.substring(sep + 1));
            if (beacon == null) {
                throw new FailClosedException("malformed stakeact/stakeconf branch key " + key);
            }
            d = combine(d, checkAncestry(ctx, beacon));
        }
        return d;
    }

    private static ServiceDecision bridgeConfirmRow(Context ctx, String key) {
        String rest;
        if (key.startsWith("cs2|")) {
            rest = key.substring(4);
        } else if (key.startsWith("cs|")) {
            rest = key.substring(3);
        } else if (key.startsWith("c|")) {
            rest = key.substring(2);
        } else {
            throw new FailClosedException("unknown bridge_confirm key " + key);
        }
        Sha256Hash beacon = parseHashHex(rest);
        if (beacon == null) {
            throw new FailClosedException("malformed bridge_confirm key " + key);
        }
        return checkAncestry(ctx, beacon);
    }

    private static ServiceDecision refoutRow(Context ctx, String key) {
        if (key.startsWith("sum|")) {
            Sha256Hash beacon = parseHashHex(key.substring(4));
            if (beacon == null) {
                throw new FailClosedException("malformed refout key " + key);
            }
            return checkAncestry(ctx, beacon);
        }
        String[] parts = key.split("\\|", -1);
        if (parts.length < 2) {
            throw new FailClosedException("malformed refout key " + key);
        }
        Sha256Hash beacon = parseHashHex(parts[0]);
        if (beacon == null) {
            throw new FailClosedException("malformed refout key " + key);
        }
        ServiceDecision d = checkAncestry(ctx, beacon);
        if (parts.length >= 4) {
            Sha256Hash block = parseHashHex(parts[3]);
            if (block == null) {
                throw new FailClosedException("malformed refout block hash in " + key);
            }
            d = combine(d, checkAncestry(ctx, block));
        }
        return d;
    }

    private static ServiceDecision posvalidatorsRow(Context ctx, String key) {
        String prefix = "validators_";
        if (!key.startsWith(prefix)) {
            throw new FailClosedException("unknown posvalidators key " + key);
        }
        String suffix = "_chain";
        if (!key.endsWith(suffix)) {
            // Shared validators_<epoch> and legacy validators_<epoch>_<beacon>
            // rows are excluded from root/import (R27).
            return ServiceDecision.EXCLUDE;
        }
        String middle = key.substring(prefix.length(), key.length() - suffix.length());
        int sep = middle.indexOf('_');
        if (sep <= 0) {
            throw new FailClosedException("malformed posvalidators key " + key);
        }
        long epoch;
        try {
            epoch = Long.parseLong(middle.substring(0, sep));
        } catch (NumberFormatException e) {
            throw new FailClosedException("malformed posvalidators epoch in " + key, e);
        }
        Sha256Hash boundary = parseHashHex(middle.substring(sep + 1));
        if (boundary == null) {
            throw new FailClosedException("malformed posvalidators boundary in " + key);
        }
        if (!SnapshotSelector.inEpochWindow(epoch, ctx.cp.slotEpoch())) {
            return ServiceDecision.EXCLUDE;
        }
        ServiceDecision owner = checkAncestry(ctx, boundary);
        if (owner == ServiceDecision.EXCLUDE || owner == ServiceDecision.DEFER) {
            return owner;
        }
        if (owner == ServiceDecision.FLOOR) {
            // The floor membership image authenticates the canonical
            // boundary-keyed leaf; the epoch-boundary derivation below needs
            // pre-floor headers that need not be retained.
            return ServiceDecision.FLOOR;
        }
        Sha256Hash canonical = ctx.ancestry.canonicalEpochBoundary(epoch,
                ctx.cp.slotsPerEpoch());
        if (canonical == null) {
            return ServiceDecision.DEFER;
        }
        return canonical.equals(boundary) ? ServiceDecision.INCLUDE : ServiceDecision.EXCLUDE;
    }

    private static ServiceDecision posBridgeRow(Context ctx, String key, byte[] value) {
        boolean include = key.startsWith("issuedlock_") || key.startsWith("issuedlockinfo_")
                || key.startsWith("bridgeburn_");
        if (key.startsWith("slotsight_") || key.startsWith("usedslot_")) {
            return ServiceDecision.EXCLUDE; // Node-local prefixes
        }
        if (!include) {
            throw new FailClosedException("unknown pos key " + key);
        }
        if (value == null || value.length < 32) {
            throw new FailClosedException("malformed pos bridge value for " + key);
        }
        byte[] first = Arrays.copyOfRange(value, 0, 32);
        Sha256Hash block = hashFromBytes(first);
        return checkAncestry(ctx, block);
    }

    private static ServiceDecision leakRow(Context ctx, String key, byte[] value) {
        if (key.startsWith("pending_")) {
            return ServiceDecision.EXCLUDE; // Node-local deferral marker
        }
        if (key.startsWith("owner_")) {
            Sha256Hash boundary = parseHashHex(key.substring("owner_".length()));
            if (boundary == null) {
                throw new FailClosedException("malformed leak owner_ key " + key);
            }
            ServiceDecision d = checkAncestry(ctx, boundary);
            if (d == ServiceDecision.EXCLUDE) {
                return ServiceDecision.EXCLUDE;
            }
            if (d == ServiceDecision.DEFER) {
                return ServiceDecision.DEFER;
            }
            Long cl = ctx.ancestry.chainlengthForBlock(boundary);
            if (cl != null && (cl < ctx.windowStart || cl > ctx.cp.chainlength())) {
                return ServiceDecision.EXCLUDE;
            }
            if (d == ServiceDecision.FLOOR) {
                // At/below-floor boundary: floor membership validates the exact
                // canonical owner_ leaf; no pre-floor ancestry walk is used.
                return ServiceDecision.FLOOR;
            }
            if (cl == null) {
                ctx.noteDefer("leak-owner-header-missing");
                return ServiceDecision.DEFER;
            }
            long epoch = parseLeakEpochValue(value, "leak-owner", ctx);
            if (epoch == Long.MIN_VALUE) {
                return ServiceDecision.DEFER;
            }
            ServiceDecision boundaryDecision = leakBoundaryCheck(ctx, epoch, boundary,
                    "leak-owner");
            if (boundaryDecision != null) {
                return boundaryDecision;
            }
            Boolean scheduled = ctx.posRules.leakEpochScheduled(epoch);
            if (scheduled == null) {
                ctx.noteDefer("leak-owner-ancestry-unavailable");
                return ServiceDecision.DEFER;
            }
            if (!scheduled) {
                return ServiceDecision.EXCLUDE; // the epoch was never applied on this chain
            }
            // {@code owner_<boundaryHash>} is the canonical boundary->epoch
            // alias written unconditionally by applyInactivityLeak after it
            // normalizes the anchor to canonicalLeakBoundary(epoch). Its value
            // and boundary binding are fully determined on ancestry(C).
            return ServiceDecision.INCLUDE;
        }
        if (key.startsWith("leakburn_")) {
            String rest = key.substring("leakburn_".length());
            String[] parts = rest.split("_", -1);
            if (parts.length != 3) {
                throw new FailClosedException("malformed leakburn_ key " + key);
            }
            Sha256Hash block = parseHashHex(parts[0]);
            Sha256Hash tx = parseHashHex(parts[1]);
            if (block == null || tx == null) {
                throw new FailClosedException("malformed leakburn_ key " + key);
            }
            long outputIndex;
            try {
                outputIndex = Long.parseLong(parts[2]);
            } catch (NumberFormatException e) {
                throw new FailClosedException("malformed leakburn_ index " + key, e);
            }
            if (outputIndex < 0) {
                throw new FailClosedException("negative leakburn_ index " + key);
            }
            ServiceDecision d = checkAncestry(ctx, block);
            if (d == ServiceDecision.EXCLUDE || d == ServiceDecision.DEFER) {
                return d;
            }
            Long cl = ctx.ancestry.chainlengthForBlock(block);
            if (cl != null && (cl < ctx.windowStart || cl > ctx.cp.chainlength())) {
                return ServiceDecision.EXCLUDE;
            }
            if (d == ServiceDecision.FLOOR) {
                // At/below-floor burn block: floor membership validates the
                // exact canonical leakburn_ leaf.
                return ServiceDecision.FLOOR;
            }
            if (cl == null) {
                ctx.noteDefer("leakburn-header-missing");
                return ServiceDecision.DEFER;
            }
            ParsedLeakBurn leakBurn = parseLeakBurnValue(value);
            if (leakBurn == null) {
                // Unreadable value shape: still fail closed on the processing result.
                ctx.noteDefer("canonical-leak-processing-result-unavailable");
                return ServiceDecision.DEFER;
            }
            if (leakBurn.position() > ctx.cp.chainlength()) {
                return ServiceDecision.EXCLUDE; // burn position is above C: not yet burned at C
            }
            SnapshotCanonicalPosRules.Result positionCheck =
                    ctx.posRules.leakBurnPosition(leakBurn.position(), cl);
            if (positionCheck.defer()) {
                ctx.noteDefer(positionCheck.reason());
                return ServiceDecision.DEFER;
            }
            if (!positionCheck.include()) {
                return ServiceDecision.EXCLUDE;
            }
            SnapshotCanonicalPosRules.Result bondCheck = ctx.posRules.leakBurnBond(
                    block, tx, outputIndex, leakBurn.pubkeyHex(), leakBurn.amount());
            if (bondCheck.defer()) {
                ctx.noteDefer(bondCheck.reason());
                return ServiceDecision.DEFER;
            }
            if (!bondCheck.include()) {
                return ServiceDecision.EXCLUDE;
            }
            SnapshotCanonicalPosRules.Result burnCheck = ctx.posRules.leakBurnOutcome(
                    block, tx, outputIndex, leakBurn.pubkeyHex(), leakBurn.amount(),
                    leakBurn.position(), cl);
            if (burnCheck.defer()) {
                ctx.noteDefer(burnCheck.reason());
                return ServiceDecision.DEFER;
            }
            if (!burnCheck.include()) {
                return ServiceDecision.EXCLUDE;
            }
            return ServiceDecision.INCLUDE;
        }
        String epochPrefix = null;
        for (String prefix : List.of("leakb_", "delta_", "done_", "revert_", "brevert_",
                "baseupto_", "base_", "applied_epoch_", "cover_", "fstate_")) {
            if (key.startsWith(prefix)) {
                epochPrefix = prefix;
                break;
            }
        }
        if (epochPrefix == null) {
            throw new FailClosedException("unknown leak key " + key);
        }
        String rest = key.substring(epochPrefix.length());
        int sep = rest.indexOf('_');
        String epochText = sep > 0 ? rest.substring(0, sep) : rest;
        long epoch;
        try {
            epoch = Long.parseLong(epochText);
        } catch (NumberFormatException e) {
            throw new FailClosedException("malformed leak epoch in " + key, e);
        }
        String suffix = sep > 0 ? rest.substring(sep + 1) : "";
        switch (epochPrefix) {
            case "delta_", "done_", "revert_", "brevert_" -> {
                if (sep <= 0 || !isHexString(suffix)) {
                    throw new FailClosedException("malformed leak key " + key);
                }
            }
            case "base_", "baseupto_" -> {
                if (sep <= 0 || parseHashHex(suffix) == null) {
                    throw new FailClosedException("malformed leak boundary in " + key);
                }
            }
            case "fstate_" -> {
                if (sep <= 0 || (!"-".equals(suffix) && parseHashHex(suffix) == null)) {
                    throw new FailClosedException("malformed leak fstate_ freeze in " + key);
                }
            }
            default -> {
                if (sep >= 0) {
                    throw new FailClosedException("malformed leak key " + key);
                }
            }
        }
        if (!SnapshotSelector.inEpochWindow(epoch, ctx.cp.epoch())) {
            return ServiceDecision.EXCLUDE;
        }
        // Resolve an explicit boundary/freeze owner before canonical leak
        // derivation: a verified-floor baseline reference is authenticated by
        // the floor membership image (R21) instead of deferring on a pre-floor
        // ancestry walk.
        Sha256Hash floorReference = null;
        if (epochPrefix.equals("leakb_")) {
            if (value == null || value.length != 32) {
                throw new FailClosedException("malformed leakb_ boundary value for " + key);
            }
            floorReference = hashFromBytes(value);
        } else if (epochPrefix.equals("base_") || epochPrefix.equals("baseupto_")) {
            floorReference = parseHashHex(suffix);
        } else if (epochPrefix.equals("fstate_") && !"-".equals(suffix)) {
            floorReference = parseHashHex(suffix);
        }
        if (floorReference != null) {
            ServiceDecision referenceDecision = checkAncestry(ctx, floorReference);
            if (referenceDecision == ServiceDecision.EXCLUDE) {
                return ServiceDecision.EXCLUDE;
            }
            if (referenceDecision == ServiceDecision.DEFER) {
                return ServiceDecision.DEFER;
            }
            if (referenceDecision == ServiceDecision.FLOOR) {
                return ServiceDecision.FLOOR;
            }
        }
        // Membership refinement: an epoch-keyed leak row can only exist at C
        // after that epoch's canonical leak boundary has been crossed on
        // ancestry(C). A future/uncrossed epoch is deterministically absent.
        SnapshotCanonicalPosRules.LeakBoundary epochBoundary =
                ctx.posRules.canonicalLeakBoundary(epoch);
        switch (epochBoundary.state()) {
            case NOT_CROSSED -> {
                return ServiceDecision.EXCLUDE;
            }
            case UNAVAILABLE -> {
                ctx.noteDefer(epochPrefix + "-boundary-unavailable:" + epochBoundary.reason());
                return ServiceDecision.DEFER;
            }
            case CROSSED -> {
                // fall through below
            }
        }
        if (epochPrefix.equals("leakb_")) {
            if (value == null || value.length != 32) {
                throw new FailClosedException("malformed leakb_ boundary value for " + key);
            }
            Sha256Hash boundary = hashFromBytes(value);
            ServiceDecision d = checkAncestry(ctx, boundary);
            if (d == ServiceDecision.EXCLUDE) {
                return ServiceDecision.EXCLUDE;
            }
            if (d == ServiceDecision.DEFER) {
                return ServiceDecision.DEFER;
            }
            if (d == ServiceDecision.FLOOR) {
                return ServiceDecision.FLOOR;
            }
            ServiceDecision boundaryResult = leakBoundaryCheck(ctx, epoch, boundary, "leakb");
            if (boundaryResult != null) {
                return boundaryResult;
            }
            SnapshotCanonicalPosRules.LeakEpochOutcome epochOutcome =
                    ctx.posRules.leakEpochOutcome(epoch);
            if (epochOutcome.defer()) {
                ctx.noteDefer("leakb-outcome:" + epochOutcome.reason());
                return ServiceDecision.DEFER;
            }
            if (epochOutcome.absent() || !epochOutcome.outcome().leakActive()) {
                return ServiceDecision.EXCLUDE; // no leak was applied for this epoch
            }
            // {@code leakb_<epoch>} is the canonical boundary beacon itself;
            // once matched to canonicalLeakBoundary(epoch) it is exact.
            return ServiceDecision.INCLUDE;
        }
        if (epochPrefix.equals("base_") || epochPrefix.equals("baseupto_")) {
            Sha256Hash boundary = parseHashHex(suffix);
            ServiceDecision d = checkAncestry(ctx, boundary);
            if (d == ServiceDecision.EXCLUDE) {
                return ServiceDecision.EXCLUDE;
            }
            if (d == ServiceDecision.DEFER) {
                return ServiceDecision.DEFER;
            }
            if (d == ServiceDecision.FLOOR) {
                return ServiceDecision.FLOOR;
            }
        }
        if (epochPrefix.equals("fstate_")) {
            if (!"-".equals(suffix)) {
                Sha256Hash freeze = parseHashHex(suffix);
                ServiceDecision d = checkAncestry(ctx, freeze);
                if (d == ServiceDecision.EXCLUDE) {
                    return ServiceDecision.EXCLUDE;
                }
                if (d == ServiceDecision.DEFER) {
                    return ServiceDecision.DEFER;
                }
                if (d == ServiceDecision.FLOOR) {
                    return ServiceDecision.FLOOR;
                }
            }
        }
        ParsedLeakFstate parsedFstate = null;
        switch (epochPrefix) {
            case "applied_epoch_", "cover_", "done_", "brevert_" ->
                    requireLeakMarkerValue(key, value);
            case "delta_" -> parseLeakDeltaValue(key, value);
            case "revert_" -> parseNonNegativeDecimal(key, value, "revert");
            case "baseupto_" -> parseLeakBasisUpto(key, value);
            case "base_" -> parseLeakBasisValue(key, value);
            case "fstate_" -> parsedFstate = parseLeakFstateValue(key, value);
            default -> {
                // leakb_ value/ancestry was already checked above.
            }
        }
        if (parsedFstate != null) {
            ServiceDecision fstateDecision =
                    validateLeakFstate(ctx, epoch, suffix, epochBoundary, parsedFstate);
            if (fstateDecision != null) {
                return fstateDecision;
            }
            SnapshotCanonicalPosRules.LeakEpochOutcome eo =
                    ctx.posRules.leakEpochOutcome(epoch);
            if (eo.defer()) {
                ctx.noteDefer("leak-fstate-outcome:" + eo.reason());
                return ServiceDecision.DEFER;
            }
            if (eo.absent()) {
                return ServiceDecision.EXCLUDE;
            }
            String expected = eo.outcome().fstateValue();
            String actual = new String(value, StandardCharsets.UTF_8);
            return expected.equals(actual) ? ServiceDecision.INCLUDE
                    : ServiceDecision.EXCLUDE;
        }
        if (epochPrefix.equals("base_") || epochPrefix.equals("baseupto_")) {
            // A completed leak application (with or without an actual leak)
            // deletes its basis pair; canonical state at C retains no basis.
            SnapshotCanonicalPosRules.LeakEpochOutcome eo =
                    ctx.posRules.leakEpochOutcome(epoch);
            if (eo.defer()) {
                ctx.noteDefer(epochPrefix + "-outcome:" + eo.reason());
                return ServiceDecision.DEFER;
            }
            return ServiceDecision.EXCLUDE;
        }
        if (epochPrefix.equals("applied_epoch_") || epochPrefix.equals("cover_")) {
            SnapshotCanonicalPosRules.LeakEpochOutcome eo =
                    ctx.posRules.leakEpochOutcome(epoch);
            if (eo.defer()) {
                ctx.noteDefer(epochPrefix + "-outcome:" + eo.reason());
                return ServiceDecision.DEFER;
            }
            return eo.applied() ? ServiceDecision.INCLUDE : ServiceDecision.EXCLUDE;
        }
        if (epochPrefix.equals("delta_") || epochPrefix.equals("done_")) {
            SnapshotCanonicalPosRules.LeakEpochOutcome eo =
                    ctx.posRules.leakEpochOutcome(epoch);
            if (eo.defer()) {
                ctx.noteDefer(epochPrefix + "-outcome:" + eo.reason());
                return ServiceDecision.DEFER;
            }
            if (eo.absent() || !eo.outcome().leakActive()) {
                return ServiceDecision.EXCLUDE;
            }
            String pubHex = suffix.toLowerCase(Locale.ROOT);
            String deltaDefer = eo.outcome().deltaDeferReasons().get(pubHex);
            if (deltaDefer != null) {
                ctx.noteDefer(epochPrefix + "-replay:" + deltaDefer);
                return ServiceDecision.DEFER;
            }
            CasperService.CanonicalLeakDelta canonical =
                    eo.outcome().deltas().get(pubHex);
            if (canonical == null) {
                return ServiceDecision.EXCLUDE; // not leaked in the canonical outcome
            }
            if (epochPrefix.equals("delta_")) {
                return Arrays.equals(value,
                        canonical.recordValue().getBytes(StandardCharsets.UTF_8))
                        ? ServiceDecision.INCLUDE : ServiceDecision.EXCLUDE;
            }
            return ServiceDecision.INCLUDE;
        }
        if (epochPrefix.equals("revert_") || epochPrefix.equals("brevert_")) {
            SnapshotCanonicalPosRules.LeakEpochOutcome eo =
                    ctx.posRules.leakEpochOutcome(epoch);
            if (eo.defer()) {
                ctx.noteDefer(epochPrefix + "-outcome:" + eo.reason());
                return ServiceDecision.DEFER;
            }
            // Revert intent markers exist only transiently during an unwind and
            // are deleted before the canonical applied state is settled.
            return ServiceDecision.EXCLUDE;
        }
        ctx.noteDefer("canonical-leak-processing-result-unavailable");
        return ServiceDecision.DEFER;
    }

    private record ParsedLeakBurn(String pubkeyHex, BigInteger amount, long position) {
    }

    private static ParsedLeakBurn parseLeakBurnValue(byte[] value) {
        if (value == null) {
            return null;
        }
        String text = new String(value, StandardCharsets.UTF_8);
        String[] parts = text.split("\\|", -1);
        if (parts.length != 3 || !isHexString(parts[0])) {
            return null;
        }
        try {
            BigInteger amount = new BigInteger(parts[1]);
            long position = Long.parseLong(parts[2]);
            if (amount.signum() < 0 || position < 0) {
                return null;
            }
            return new ParsedLeakBurn(parts[0].toLowerCase(Locale.ROOT), amount, position);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void requireLeakMarkerValue(String key, byte[] value) {
        if (value == null || value.length != 1 || value[0] != 1) {
            throw new FailClosedException("malformed leak marker value for " + key);
        }
    }

    private static void parseNonNegativeDecimal(String key, byte[] value, String what) {
        if (value == null) {
            throw new FailClosedException("missing leak " + what + " value for " + key);
        }
        try {
            BigInteger v = new BigInteger(new String(value, StandardCharsets.UTF_8).trim());
            if (v.signum() < 0) {
                throw new FailClosedException("negative leak " + what + " value for " + key);
            }
        } catch (NumberFormatException e) {
            throw new FailClosedException("malformed leak " + what + " value for " + key, e);
        }
    }

    private static void parseLeakDeltaValue(String key, byte[] value) {
        if (value == null) {
            throw new FailClosedException("missing leak delta value for " + key);
        }
        String text = new String(value, StandardCharsets.UTF_8);
        try {
            if (text.startsWith("v2:") || text.startsWith("v3:") || text.startsWith("v4:")) {
                String[] parts = text.split(":", -1);
                if (parts.length < 4) {
                    throw new FailClosedException("malformed leak delta record for " + key);
                }
                BigInteger pre = new BigInteger(parts[1]);
                BigInteger reduced = new BigInteger(parts[2]);
                BigInteger applied = new BigInteger(parts[3]);
                if (pre.signum() < 0 || reduced.signum() < 0 || applied.signum() < 0) {
                    throw new FailClosedException("negative leak delta field for " + key);
                }
                if ("v4".equals(parts[0])) {
                    if (parts.length < 13) {
                        throw new FailClosedException("malformed v4 leak delta for " + key);
                    }
                    int burnedCount = Integer.parseInt(parts[12]);
                    if (burnedCount < 0 || parts.length != 13 + burnedCount) {
                        throw new FailClosedException("malformed v4 leak burn list for " + key);
                    }
                }
            } else {
                if (new BigInteger(text.trim()).signum() < 0) {
                    throw new FailClosedException("negative legacy leak delta for " + key);
                }
            }
        } catch (NumberFormatException e) {
            throw new FailClosedException("malformed leak delta value for " + key, e);
        }
    }

    private record LeakDeltaRecord(String version, BigInteger pre, BigInteger reduced,
            BigInteger applied, BigInteger minted, List<BigInteger> burnedAmounts) {
    }

    private static LeakDeltaRecord parseLeakDeltaRecord(byte[] value) {
        if (value == null) {
            return null;
        }
        String text = new String(value, StandardCharsets.UTF_8);
        try {
            if (!(text.startsWith("v2:") || text.startsWith("v3:") || text.startsWith("v4:"))) {
                BigInteger applied = new BigInteger(text.trim());
                return new LeakDeltaRecord("legacy", null, null, applied, null, List.of());
            }
            String[] parts = text.split(":", -1);
            if (parts.length < 4) {
                return null;
            }
            String version = parts[0];
            BigInteger pre = new BigInteger(parts[1]);
            BigInteger reduced = new BigInteger(parts[2]);
            BigInteger applied = new BigInteger(parts[3]);
            if ("v2".equals(version)) {
                return new LeakDeltaRecord(version, pre, reduced, applied, null, List.of());
            }
            if (parts.length < 7) {
                return null;
            }
            BigInteger minted = new BigInteger(parts[6]);
            boolean v4 = "v4".equals(version);
            int countIndex = v4 ? 12 : 10;
            if (parts.length <= countIndex) {
                return null;
            }
            int count = Integer.parseInt(parts[countIndex]);
            if (count < 0 || parts.length != countIndex + 1 + count) {
                return null;
            }
            List<BigInteger> amounts = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                String[] fields = parts[countIndex + 1 + i].split("\\|", -1);
                if (fields.length < 5) {
                    return null;
                }
                amounts.add(new BigInteger(fields[3]));
            }
            return new LeakDeltaRecord(version, pre, reduced, applied, minted, amounts);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void parseLeakBasisUpto(String key, byte[] value) {
        if (value == null) {
            throw new FailClosedException("missing leak baseupto value for " + key);
        }
        try {
            long upto = Long.parseLong(new String(value, StandardCharsets.UTF_8).trim());
            if (upto < -1L) {
                throw new FailClosedException("negative leak baseupto value for " + key);
            }
        } catch (NumberFormatException e) {
            throw new FailClosedException("malformed leak baseupto value for " + key, e);
        }
    }

    private static void parseLeakBasisValue(String key, byte[] value) {
        if (value == null) {
            throw new FailClosedException("missing leak basis value for " + key);
        }
        String text = new String(value, StandardCharsets.UTF_8);
        if (text.isEmpty()) {
            return;
        }
        String[] parts = text.split(";", -1);
        String previous = null;
        int lastNonEmpty = parts.length - 1;
        if (lastNonEmpty >= 0 && parts[lastNonEmpty].isEmpty()) {
            lastNonEmpty--;
        }
        for (int i = 0; i <= lastNonEmpty; i++) {
            String entry = parts[i];
            int eq = entry.indexOf('=');
            if (eq <= 0 || eq + 1 >= entry.length()) {
                throw new FailClosedException("malformed leak basis entry for " + key);
            }
            String pubHex = entry.substring(0, eq);
            if (!isHexString(pubHex)) {
                throw new FailClosedException("malformed leak basis pubkey for " + key);
            }
            if (previous != null && previous.compareTo(pubHex) >= 0) {
                throw new FailClosedException("non-canonical leak basis order for " + key);
            }
            previous = pubHex;
            try {
                if (new BigInteger(entry.substring(eq + 1)).signum() < 0) {
                    throw new FailClosedException("negative leak basis amount for " + key);
                }
            } catch (NumberFormatException e) {
                throw new FailClosedException("malformed leak basis amount for " + key, e);
            }
        }
    }

    private record ParsedLeakFstate(String hashHex, boolean justified, boolean finalized,
            long finalizedEpoch) {
    }

    private static ParsedLeakFstate parseLeakFstateValue(String key, byte[] value) {
        if (value == null) {
            throw new FailClosedException("missing leak fstate value for " + key);
        }
        String text = new String(value, StandardCharsets.UTF_8);
        String[] parts = text.split(":", -1);
        if (parts.length != 4) {
            throw new FailClosedException("malformed leak fstate value for " + key);
        }
        if (!parts[0].isEmpty() && parseHashHex(parts[0]) == null) {
            throw new FailClosedException("malformed leak fstate hash for " + key);
        }
        if (!"true".equals(parts[1]) && !"false".equals(parts[1])
                || !"true".equals(parts[2]) && !"false".equals(parts[2])) {
            throw new FailClosedException("malformed leak fstate flag for " + key);
        }
        try {
            long finalized = Long.parseLong(parts[3]);
            if (finalized < -1L) {
                throw new FailClosedException("negative leak fstate epoch for " + key);
            }
            return new ParsedLeakFstate(normalizeHashHex(parts[0]),
                    "true".equals(parts[1]), "true".equals(parts[2]), finalized);
        } catch (NumberFormatException e) {
            throw new FailClosedException("malformed leak fstate epoch for " + key, e);
        }
    }

    /**
     * A.7 leak finality cache binding: the freeze in
     * {@code fstate_<epoch>_<freeze>} is the canonical boundary beacon of
     * {@code epoch}; the value hash is that epoch's target boundary
     * (the canonical boundary of {@code epoch - 1}); and the flags obey the
     * FFG fold invariants (finalized implies justified and finalizedEpoch==epoch).
     * Returns EXCLUDE for proven contradictions, DEFER for missing ancestry, or
     * null when the deterministic binding holds (the row still defers the full
     * justification replay).
     */
    private static ServiceDecision validateLeakFstate(Context ctx, long epoch, String freeze,
            SnapshotCanonicalPosRules.LeakBoundary epochBoundary,
            ParsedLeakFstate parsed) {
        if (freeze == null || "-".equals(freeze)
                || !freeze.equalsIgnoreCase(hashHex(epochBoundary.hash()))) {
            return ServiceDecision.EXCLUDE;
        }
        if (parsed.finalized() && !parsed.justified()) {
            return ServiceDecision.EXCLUDE;
        }
        if (parsed.finalized() && parsed.finalizedEpoch() != epoch) {
            return ServiceDecision.EXCLUDE;
        }
        if (parsed.finalizedEpoch() > epoch) {
            return ServiceDecision.EXCLUDE;
        }
        if (epoch == 0) {
            if (parsed.hashHex().isEmpty() || !parsed.justified() || !parsed.finalized()
                    || parsed.finalizedEpoch() != 0) {
                return ServiceDecision.EXCLUDE;
            }
            return null;
        }
        if (parsed.hashHex().isEmpty()) {
            return ServiceDecision.EXCLUDE;
        }
        SnapshotCanonicalPosRules.LeakBoundary target =
                ctx.posRules.canonicalLeakBoundary(epoch - 1);
        switch (target.state()) {
            case CROSSED -> {
                if (!parsed.hashHex().equalsIgnoreCase(hashHex(target.hash()))) {
                    return ServiceDecision.EXCLUDE;
                }
            }
            case UNAVAILABLE -> {
                if (target.reason() != null
                        && !"leak-boundary-unavailable".equals(target.reason())) {
                    ctx.noteDefer("leak-fstate-target-boundary:" + target.reason());
                    return ServiceDecision.DEFER;
                }
            }
            case NOT_CROSSED -> {
                return ServiceDecision.EXCLUDE;
            }
        }
        return null;
    }

    private static long parseLeakEpochValue(byte[] value, String scope, Context ctx) {
        if (value == null) {
            ctx.noteDefer(scope + "-epoch-missing");
            return Long.MIN_VALUE;
        }
        try {
            long epoch = Long.parseLong(new String(value, StandardCharsets.UTF_8).trim());
            if (epoch < 0) {
                ctx.noteDefer(scope + "-epoch-negative");
                return Long.MIN_VALUE;
            }
            return epoch;
        } catch (NumberFormatException e) {
            ctx.noteDefer(scope + "-epoch-unreadable");
            return Long.MIN_VALUE;
        }
    }

    /**
     * Compares a leak row's epoch boundary against the canonical boundary
     * beacon at C. Returns EXCLUDE for a proven non-canonical/future boundary,
     * DEFER when the boundary cannot be derived, or null when the boundary
     * matches (the processing value itself is still deferred separately).
     */
    private static ServiceDecision leakBoundaryCheck(Context ctx, long epoch,
            Sha256Hash expectedBoundary, String scope) {
        SnapshotCanonicalPosRules.LeakBoundary boundary =
                ctx.posRules.canonicalLeakBoundary(epoch);
        return switch (boundary.state()) {
            case NOT_CROSSED -> ServiceDecision.EXCLUDE;
            case UNAVAILABLE -> {
                ctx.noteDefer(scope + "-boundary-unavailable:" + boundary.reason());
                yield ServiceDecision.DEFER;
            }
            case CROSSED -> expectedBoundary != null && expectedBoundary.equals(boundary.hash())
                    ? null : ServiceDecision.EXCLUDE;
        };
    }

    private static boolean isHexString(String s) {
        if (s == null || s.isEmpty() || (s.length() & 1) != 0) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (Character.digit(s.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    private record WithdrawReleaseEpochs(Set<Long> onAncestry, Set<Long> floorBaseline,
            Set<Long> deferred) {
        static WithdrawReleaseEpochs empty() {
            return new WithdrawReleaseEpochs(Set.of(), Set.of(), Set.of());
        }
    }

    private static WithdrawReleaseEpochs collectWithdrawReleaseEpochs(Context ctx,
            CoverageEntry service, List<PosRow> rows) {
        Set<Long> onAncestry = new HashSet<>();
        Set<Long> floorBaseline = new HashSet<>();
        Set<Long> deferred = new HashSet<>();
        for (PosRow row : rows) {
            String key = row.key;
            if (!key.startsWith("relb_")) {
                continue;
            }
            String rest = key.substring("relb_".length());
            int sep = rest.lastIndexOf('_');
            if (sep <= 0) {
                continue;
            }
            Sha256Hash beacon = parseHashHex(rest.substring(0, sep));
            long epoch;
            try {
                epoch = Long.parseLong(rest.substring(sep + 1));
            } catch (NumberFormatException e) {
                continue;
            }
            if (beacon == null) {
                continue;
            }
            if (!SnapshotSelector.inEpochWindow(epoch, ctx.cp.epoch())) {
                continue;
            }
            switch (ctx.ancestry.ownerDecision(beacon)) {
                case ON_ANCESTRY -> onAncestry.add(epoch);
                case FLOOR_BASELINE -> floorBaseline.add(epoch);
                case DEFER -> deferred.add(epoch);
                case NOT_ON_ANCESTRY -> {
                    // A release marker for an off-ancestry beacon is not canonical.
                }
            }
        }
        return new WithdrawReleaseEpochs(onAncestry, floorBaseline, deferred);
    }

    private static RowDecision withdrawRowDecision(Context ctx, String key,
            WithdrawReleaseEpochs releaseEpochs) {
        if (key.equals("cursor")) {
            return RowDecision.EXCLUDE; // Node-local legacy cursor
        }
        if (key.startsWith("rel_")) {
            long epoch;
            try {
                epoch = Long.parseLong(key.substring("rel_".length()));
            } catch (NumberFormatException e) {
                throw new FailClosedException("malformed withdraw rel_ key " + key, e);
            }
            if (!SnapshotSelector.inEpochWindow(epoch, ctx.cp.epoch())) {
                return RowDecision.EXCLUDE;
            }
            if (releaseEpochs.onAncestry().contains(epoch)) {
                // Release marker on retained ancestry above the floor: proven
                // post-floor transition.
                return RowDecision.INCLUDE;
            }
            if (releaseEpochs.floorBaseline().contains(epoch)) {
                return RowDecision.FLOOR;
            }
            if (releaseEpochs.deferred().contains(epoch)) {
                return RowDecision.DEFER;
            }
            return RowDecision.EXCLUDE;
        }
        if (key.startsWith("relb_") || key.startsWith("wep_")) {
            String prefix = key.startsWith("relb_") ? "relb_" : "wep_";
            String rest = key.substring(prefix.length());
            int sep = rest.lastIndexOf('_');
            if (sep <= 0) {
                throw new FailClosedException("malformed withdraw key " + key);
            }
            Sha256Hash beacon = parseHashHex(rest.substring(0, sep));
            long epoch;
            try {
                epoch = Long.parseLong(rest.substring(sep + 1));
            } catch (NumberFormatException e) {
                throw new FailClosedException("malformed withdraw epoch in " + key, e);
            }
            if (beacon == null) {
                throw new FailClosedException("malformed withdraw beacon in " + key);
            }
            if (!SnapshotSelector.inEpochWindow(epoch, ctx.cp.epoch())) {
                return RowDecision.EXCLUDE;
            }
            return toRowDecision(checkAncestry(ctx, beacon));
        }
        if (key.startsWith("brel_")) {
            String[] parts = key.substring("brel_".length()).split(":", -1);
            if (parts.length != 3) {
                throw new FailClosedException("malformed withdraw brel_ key " + key);
            }
            Sha256Hash anchor = parseHashHex(parts[2]);
            if (anchor == null) {
                throw new FailClosedException("malformed withdraw brel_ anchor in " + key);
            }
            return toRowDecision(checkAncestry(ctx, anchor));
        }
        if (key.startsWith("wrel_")) {
            String rest = key.substring("wrel_".length());
            int sep = rest.indexOf('_');
            if (sep <= 0) {
                throw new FailClosedException("malformed withdraw wrel_ key " + key);
            }
            Sha256Hash beacon = parseHashHex(rest.substring(0, sep));
            if (beacon == null) {
                throw new FailClosedException("malformed withdraw wrel_ beacon in " + key);
            }
            return toRowDecision(checkAncestry(ctx, beacon));
        }
        if (key.startsWith("bondrel_")) {
            String rest = key.substring("bondrel_".length());
            String[] parts = rest.split("_", -1);
            if (parts.length != 3) {
                throw new FailClosedException("malformed withdraw bondrel_ key " + key);
            }
            Sha256Hash block = parseHashHex(parts[0]);
            if (block == null || parseHashHex(parts[1]) == null) {
                throw new FailClosedException("malformed withdraw bondrel_ key " + key);
            }
            ServiceDecision d = checkAncestry(ctx, block);
            if (d == ServiceDecision.EXCLUDE || d == ServiceDecision.DEFER) {
                return toRowDecision(d);
            }
            Long cl = ctx.ancestry.chainlengthForBlock(block);
            if (cl != null) {
                if (cl < ctx.windowStart || cl > ctx.cp.chainlength()) {
                    return RowDecision.EXCLUDE;
                }
                return toRowDecision(d);
            }
            if (d == ServiceDecision.FLOOR) {
                return RowDecision.FLOOR;
            }
            return RowDecision.DEFER;
        }
        throw new FailClosedException("unknown withdraw key " + key);
    }

    private static void produceCanonicalSingletons(Context ctx, StateRows.Column keyColumn,
            StateRows.Column valueColumn) {
        // randao fseed/fsep: latest finalized checkpoint on ancestry(C) at <= C.cl
        // (derived finality, never the node-local persisted value).
        CoverageEntry randao = SERVICE_ENTRIES.get("randao");
        if (randao != null && isSelected(ctx, randao.module())) {
            try {
                CasperService.ChainFinalityAnchor anchor = CasperService
                        .finalizedAnchorOnAncestry(ctx.cp.checkpoint(), ctx.cp.chainlength(),
                                ctx.store, ctx.cp.slotsPerEpoch(), ctx.eraId);
                byte[] fseed = anchor == null ? new byte[32] : anchor.blockHash().getBytes();
                byte[] fsep = (anchor == null ? "0" : Long.toString(anchor.epoch()))
                        .getBytes(StandardCharsets.UTF_8);
                addSingletonLeaf(ctx, randao, "fseed", fseed, keyColumn, valueColumn);
                addSingletonLeaf(ctx, randao, "fsep", fsep, keyColumn, valueColumn);
            } catch (RuntimeException e) {
                ctx.deferredCounts.merge("pos_state:randao:fseed-fsep-finality-unavailable", 2L,
                        Long::sum);
            }
        }
        // fee: canonical singleton computed over every block on ancestry(C) at
        // <= C.cl, never copied from a local surplus row.
        CoverageEntry fee = SERVICE_ENTRIES.get("fee");
        if (fee != null && isSelected(ctx, fee.module())) {
        SnapshotFeeAccounting.Result feeValue = SnapshotFeeAccounting.canonicalFeeAtC(
                ctx.store, ctx.params, ctx.cp.checkpoint(), ctx.cp, ctx.eraId);
            if (feeValue.deferred()) {
                ctx.deferRow("pos_state:fee", feeValue.deferReason());
            } else {
                String chainId = ctx.params.getChainId();
                if (chainId == null || chainId.isEmpty()) {
                    ctx.deferRow("pos_state:fee", "missing-chain-id-for-fee-singleton");
                } else {
                    addSingletonLeaf(ctx, fee, chainId, SnapshotFeeAccounting.encode(feeValue.value()),
                            keyColumn, valueColumn);
                }
            }
        }
    }

    private static boolean isSelected(Context ctx, String module) {
        return BUILT_IN_MODULES.contains(module) || ctx.selectedModules.contains(module);
    }

    private static void addSingletonLeaf(Context ctx, CoverageEntry service, String key,
            byte[] value, StateRows.Column keyColumn, StateRows.Column valueColumn) {
        StateTree.Leaf leaf = StateRows.rowLeaf(service.domainTag(),
                List.of(keyColumn), List.of(key),
                List.of(valueColumn), List.of((Object) value));
        ctx.addLeaf(service.module(), leaf);
        ctx.count("pos_state");
        ctx.count("pos_state:" + service.name());
    }

    private static void checkPosValidatorsCompleteness(Context ctx, long seenRows) {
        if (seenRows == 0) {
            return;
        }
        long start = Math.max(0L, ctx.cp.slotEpoch() - SnapshotConstants.W_EPOCH);
        for (long epoch = start; epoch <= ctx.cp.slotEpoch(); epoch++) {
            Sha256Hash boundary = ctx.ancestry.canonicalEpochBoundary(epoch,
                    ctx.cp.slotsPerEpoch());
            if (boundary == null) {
                continue;
            }
            String key = "validators_" + epoch + "_" + boundary.toString() + "_chain";
            if (!ctx.posStateKeysSeen.contains(key)) {
                ctx.deferRow("pos_state:posvalidators",
                        "missing-canonical-chain-epoch-" + epoch);
            }
        }
    }

    // ------------------------------------------------------------------
    // value helpers
    // ------------------------------------------------------------------

    private static Sha256Hash parseHashHex(String s) {
        if (s == null) {
            return null;
        }
        String h = s.startsWith("0x") || s.startsWith("0X") ? s.substring(2) : s;
        if (h.length() != 64) {
            return null;
        }
        try {
            return Sha256Hash.wrap(h);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Sha256Hash hashFromBytes(byte[] bytes) {
        if (bytes == null || bytes.length != 32) {
            return null;
        }
        return Sha256Hash.wrap(bytes);
    }

    private static Sha256Hash asHash(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Sha256Hash h) {
            return h;
        }
        if (value instanceof byte[] bytes) {
            return hashFromBytes(bytes);
        }
        if (value instanceof String s) {
            return parseHashHex(s.trim());
        }
        return null;
    }

    private static String asString(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return value.toString();
    }

    private static byte[] asBytes(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof byte[] bytes) {
            return bytes;
        }
        if (value instanceof String s) {
            return s.getBytes(StandardCharsets.UTF_8);
        }
        return null;
    }

    private static Long asLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static String objectIdentity(StateRows.Column column, Object value) {
        if (value == null) {
            return "null";
        }
        return switch (column.kind()) {
            case BYTES -> "b:" + hex((byte[]) value);
            case TEXT -> "s:" + value;
            case I64, I32, BIGINT, DECIMAL -> "n:" + value;
            case BOOL -> "z:" + value;
        };
    }

    private static String hex(byte[] bytes) {
        if (bytes == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static String hashHex(Sha256Hash h) {
        return h.toString().toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------
    // Context and row view
    // ------------------------------------------------------------------

    private enum OwnerDecision {
        ON_ANCESTRY, NOT_ON_ANCESTRY, FLOOR_BASELINE, DEFER
    }

    private enum RowDecision {
        INCLUDE, FLOOR, EXCLUDE, DEFER
    }

    private enum FloorCheck {
        ALLOW, EXCLUDE, DEFER
    }

    private static final class Context {
        final CheckpointContext cp;
        final BlockStoreInterface store;
        final SnapshotStateRowSource rowSource;
        final Set<String> selectedModules;
        final NetworkParameters params;
        final long eraId;
        final long windowStart;
        final FloorView floor;
        final Map<String, TableSnapshot> tables = new HashMap<>();
        final Map<String, List<StateTree.Leaf>> modules = new TreeMap<>();
        final Map<String, Long> rowCounts = new TreeMap<>();
        final Map<String, Long> deferredCounts = new TreeMap<>();
        final Set<String> missing = new TreeSet<>();
        final Set<String> includedOutputs = new HashSet<>();
        final Set<String> includedPayMultisign = new HashSet<>();
        final Set<String> includedSecuritySnapshots = new HashSet<>();
        final Set<String> posStateKeysSeen = new HashSet<>();
        SlashOutcomeLoad slashOutcomeLoad;
        VaultReleaseIndex vaultReleaseIndex;
        SnapshotCanonicalPosRules.RandaoMap randaoMap;
        String pendingDeferReason;
        SnapshotCanonicalPosRules posRules;
        HeaderIndex headers;
        AncestryIndex ancestry;
        private boolean aboveFloorLeakResolved;
        private boolean aboveFloorLeakUnavailable;
        private Map<String, BigInteger> aboveFloorLeakApplied;
        private Set<String> aboveFloorLeakDeferred;

        Context(CheckpointContext cp, long windowStart, FloorView floor,
                BlockStoreInterface store, SnapshotStateRowSource rowSource,
                Set<String> selectedModules, NetworkParameters params, long eraId) {
            this.cp = cp;
            this.store = store;
            this.rowSource = rowSource;
            this.selectedModules = selectedModules;
            this.params = params;
            this.eraId = eraId;
            this.windowStart = windowStart;
            this.floor = floor;
        }

        boolean isModuleSelected(String module) {
            return BUILT_IN_MODULES.contains(module) || selectedModules.contains(module);
        }

        void addLeaf(String module, StateTree.Leaf leaf) {
            modules.computeIfAbsent(module, k -> new ArrayList<>()).add(leaf);
        }

        void count(String key) {
            rowCounts.merge(key, 1L, Long::sum);
        }

        void deferRow(String scope, String reason) {
            deferredCounts.merge(scope + ":" + reason, 1L, Long::sum);
        }

        void noteDefer(String reason) {
            pendingDeferReason = reason;
        }

        String takeDeferReason() {
            String out = pendingDeferReason;
            pendingDeferReason = null;
            return out;
        }

        FloorCheck floorCheck(String module, StateTree.Leaf leaf) {
            return floor == null ? FloorCheck.EXCLUDE : floor.check(module, leaf);
        }

        /**
         * Total applied above-floor inactivity-leak reduction for
         * {@code pubHex} on ancestry(C). A floor-baseline row's live amount is
         * the floor amount plus above-floor STAKE top-ups minus the applied
         * above-floor leaks; the verified floor image carries the pre-leak
         * amount. Every above-floor leak epoch whose canonical processing
         * outcome is unavailable or ambiguous fails closed (returns
         * {@code null}) so the caller defers instead of guessing.
         */
        BigInteger aboveFloorStakeLeakApplied(String pubHex) {
            if (floor == null || posRules == null || pubHex == null) {
                return BigInteger.ZERO;
            }
            resolveAboveFloorLeaks();
            if (aboveFloorLeakUnavailable) {
                return null;
            }
            String normalized = SnapshotCanonicalPosRules.normalizeHex(pubHex);
            if (aboveFloorLeakDeferred.contains(normalized)) {
                return null;
            }
            return aboveFloorLeakApplied.getOrDefault(normalized, BigInteger.ZERO);
        }

        private void resolveAboveFloorLeaks() {
            if (aboveFloorLeakResolved) {
                return;
            }
            aboveFloorLeakResolved = true;
            aboveFloorLeakApplied = new HashMap<>();
            aboveFloorLeakDeferred = new HashSet<>();
            long slots = Math.max(1L, cp.slotsPerEpoch());
            long floorCl = floor.floor.checkpointChainlength;
            long chainlength = cp.chainlength();
            if (chainlength <= 0) {
                return;
            }
            long firstEpoch = Math.max(0L, floorCl / slots);
            long lastEpoch = (chainlength - 1L) / slots - 1L;
            for (long epoch = firstEpoch; epoch <= lastEpoch; epoch++) {
                try {
                    SnapshotCanonicalPosRules.LeakBoundary boundary =
                            posRules.canonicalLeakBoundary(epoch);
                    if (boundary.state()
                            == SnapshotCanonicalPosRules.LeakBoundaryState.NOT_CROSSED) {
                        continue;
                    }
                    if (boundary.state()
                            == SnapshotCanonicalPosRules.LeakBoundaryState.UNAVAILABLE
                            || boundary.hash() == null) {
                        aboveFloorLeakUnavailable = true;
                        return;
                    }
                    OwnerDecision owner = ancestry.ownerDecision(boundary.hash());
                    if (owner == OwnerDecision.FLOOR_BASELINE) {
                        // Confirm the boundary really sits at/below the floor
                        // rather than being an unpositioned hash. A boundary
                        // that cannot be placed against the floor is ambiguous
                        // and must fail closed.
                        Long boundaryCl = ancestry.chainlengthForBlock(boundary.hash());
                        if (boundaryCl == null) {
                            try {
                                long storedCl = store.getRewardChainLength(boundary.hash());
                                if (storedCl >= 0) {
                                    boundaryCl = storedCl;
                                }
                            } catch (BlockStoreException e) {
                                aboveFloorLeakUnavailable = true;
                                return;
                            }
                        }
                        if (boundaryCl == null) {
                            aboveFloorLeakUnavailable = true;
                            return;
                        }
                        if (boundaryCl <= floorCl) {
                            // The reduction is already inside the floor image.
                            continue;
                        }
                        // Positioned above the floor despite missing ancestry
                        // membership: process its canonical leak outcome below.
                    } else if (owner != OwnerDecision.ON_ANCESTRY) {
                        aboveFloorLeakUnavailable = true;
                        return;
                    }
                    Boolean scheduled = posRules.leakEpochScheduled(epoch);
                    if (scheduled == null) {
                        aboveFloorLeakUnavailable = true;
                        return;
                    }
                    if (!scheduled.booleanValue()) {
                        continue;
                    }
                    SnapshotCanonicalPosRules.LeakEpochOutcome outcome =
                            posRules.leakEpochOutcome(epoch);
                    if (outcome.defer()) {
                        aboveFloorLeakUnavailable = true;
                        return;
                    }
                    if (outcome.absent()) {
                        continue;
                    }
                    CasperService.CanonicalLeakOutcome leak = outcome.outcome();
                    if (leak == null || !leak.available()) {
                        aboveFloorLeakUnavailable = true;
                        return;
                    }
                    if (!leak.leakActive()) {
                        continue;
                    }
                    for (String pub : leak.deltaDeferReasons().keySet()) {
                        aboveFloorLeakDeferred.add(SnapshotCanonicalPosRules.normalizeHex(pub));
                    }
                    for (Map.Entry<String, CasperService.CanonicalLeakDelta> entry
                            : leak.deltas().entrySet()) {
                        CasperService.CanonicalLeakDelta delta = entry.getValue();
                        if (delta == null || delta.applied() == null
                                || delta.applied().signum() <= 0) {
                            continue;
                        }
                        aboveFloorLeakApplied.merge(
                                SnapshotCanonicalPosRules.normalizeHex(entry.getKey()),
                                delta.applied(), BigInteger::add);
                    }
                } catch (RuntimeException e) {
                    aboveFloorLeakUnavailable = true;
                    return;
                }
            }
        }

        /**
         * Authenticates the validator's pre-floor {@code stake_deposits}
         * baseline row against the verified floor membership image and returns
         * a canonical {@link StakeRecord} for pre-floor value references
         * (slashout generations and above-floor branch rows). Never fabricates
         * a baseline: absent/unreadable/mismatched state fails closed.
         */
        SnapshotCanonicalPosRules.BaselineStake resolveFloorBaselineStake(String pubkeyHex) {
            if (floor == null || pubkeyHex == null || pubkeyHex.isBlank()) {
                return SnapshotCanonicalPosRules.BaselineStake.absent();
            }
            String normalized = SnapshotCanonicalPosRules.normalizeHex(pubkeyHex);
            TableSnapshot snap;
            try {
                snap = readTable(this, "stake_deposits", TableFilter.NONE);
            } catch (BlockStoreException e) {
                return SnapshotCanonicalPosRules.BaselineStake.deferred(
                        "stake-deposits-unreadable:" + e.getMessage());
            }
            if (snap == null || !snap.present) {
                return SnapshotCanonicalPosRules.BaselineStake.absent();
            }
            RowView row = null;
            for (Row candidate : snap.rows) {
                RowView rv = new RowView(snap, candidate);
                byte[] pub = asBytes(rv.key("pubkey"));
                if (pub != null && hex(pub).equals(normalized)) {
                    row = rv;
                    break;
                }
            }
            if (row == null) {
                return SnapshotCanonicalPosRules.BaselineStake.absent();
            }
            Sha256Hash rowBlockHash = asHash(row.inc("blockhash"));
            Sha256Hash rowTxHash = asHash(row.inc("txhash"));
            if (rowBlockHash == null && rowTxHash != null) {
                // A genesis-seed row carries no STAKE block identity and is
                // excluded from floor membership (stakeDepositsPredicate
                // drops null-blockhash rows). Treat the seed as an absent
                // bonded baseline so slashOrExit's configured-seed generation
                // fallback runs instead of failing floor authentication.
                return SnapshotCanonicalPosRules.BaselineStake.absent();
            }
            if (rowBlockHash != null
                    && ancestry.ownerDecision(rowBlockHash) == OwnerDecision.ON_ANCESTRY) {
                // The current row's STAKE generation started above the floor;
                // it is not a floor-baseline row, so there is nothing to
                // authenticate against the floor membership image.
                return SnapshotCanonicalPosRules.BaselineStake.absent();
            }
            AncestryFold.Derived derived = posRules.derivedC();
            if (derived == null) {
                return SnapshotCanonicalPosRules.BaselineStake.deferred(
                        "stake-derived-unavailable:" + posRules.derivedDeferReason());
            }
            boolean storedSlashed = Boolean.TRUE.equals(row.inc("slashed"));
            boolean storedExiting = Boolean.TRUE.equals(row.inc("exiting"));
            Long storedWithdrawableValue = row.hasInc("withdrawable_epoch")
                    ? asLong(row.inc("withdrawable_epoch")) : null;
            long storedWithdrawable = storedWithdrawableValue == null
                    ? -1L : storedWithdrawableValue;
            Long storedAmount = asLong(row.inc("amount"));
            List<StakeLifecycle> candidates = baselineStakeLifecycles(this, derived, normalized,
                    storedSlashed, storedExiting, storedWithdrawable, storedAmount);
            StakeBaselineResult baseline = checkStakeBaseline(this, row, candidates);
            if (baseline.check() == FloorCheck.DEFER) {
                return SnapshotCanonicalPosRules.BaselineStake.deferred(
                        "owner-below-floor-value-mismatch");
            }
            if (baseline.check() == FloorCheck.EXCLUDE) {
                // The pubkey is absent from the verified floor membership
                // image: there is no pre-floor bonded baseline for it.
                return SnapshotCanonicalPosRules.BaselineStake.absent();
            }
            if (baseline.check() != FloorCheck.ALLOW || baseline.lifecycle() == null) {
                return SnapshotCanonicalPosRules.BaselineStake.deferred(
                        "floor-baseline-not-authenticated");
            }
            byte[] pub = asBytes(row.key("pubkey"));
            BigInteger amount = baseline.lifecycle().referenceAmount();
            if (amount == null) {
                amount = storedAmount == null
                        ? BigInteger.ZERO : BigInteger.valueOf(storedAmount);
            }
            StakeRecord record = new StakeRecord(pub, amount,
                    asBytes(row.inc("withdrawal_credentials")));
            Sha256Hash blockHash = rowBlockHash;
            if (blockHash == null) {
                return SnapshotCanonicalPosRules.BaselineStake.deferred(
                        "stake-baseline-blockhash-missing");
            }
            record.setBlockHash(blockHash);
            record.setTxHash(asHash(row.inc("txhash")));
            Long activatedValue = asLong(row.inc("activated_epoch"));
            record.setActivatedEpoch(activatedValue == null ? -1L : activatedValue);
            record.setRandaoCommitment(asBytes(row.inc("randao_commitment")));
            record.setSlashed(baseline.lifecycle().slashed());
            record.setExiting(baseline.lifecycle().exiting());
            record.setWithdrawableEpoch(baseline.lifecycle().withdrawableEpoch());
            record.setRefundLock(Boolean.TRUE.equals(row.inc("refund_lock")));
            return SnapshotCanonicalPosRules.BaselineStake.authenticated(record);
        }

        Result finish() {
            Map<String, List<StateTree.Leaf>> sortedModules = new TreeMap<>();
            for (Map.Entry<String, List<StateTree.Leaf>> e : modules.entrySet()) {
                String module = e.getKey();
                String namespace = StateSnapshotBuilder.namespaceForModule(module);
                List<StateTree.Leaf> sorted = new ArrayList<>(e.getValue());
                sorted.sort(Comparator.comparing((StateTree.Leaf l) -> l.keyHash(namespace),
                        StateCodec::compareUnsigned));
                sortedModules.put(module, sorted);
            }
            List<String> deferred = new ArrayList<>();
            for (Map.Entry<String, Long> e : deferredCounts.entrySet()) {
                deferred.add("deferred:" + e.getKey() + "=" + e.getValue());
            }
            return new Result(cp, sortedModules, rowCounts, deferred,
                    new ArrayList<>(missing));
        }
    }

    private static final class RowView {
        final List<StateRows.Column> keyColumns;
        final List<StateRows.Column> incColumns;
        final List<Object> keys;
        final List<Object> incs;

        RowView(TableSnapshot snap, Row row) {
            this.keyColumns = snap.keyColumns;
            this.incColumns = snap.includedColumns;
            this.keys = new ArrayList<>(row.keyValues);
            this.incs = new ArrayList<>(row.includedValues);
        }

        private RowView(List<StateRows.Column> keyColumns, List<Object> keys,
                List<StateRows.Column> incColumns, List<Object> incs) {
            this.keyColumns = keyColumns;
            this.incColumns = incColumns;
            this.keys = keys;
            this.incs = incs;
        }

        RowView copy() {
            return new RowView(keyColumns, new ArrayList<>(keys), incColumns,
                    new ArrayList<>(incs));
        }

        Object key(String name) {
            return get(keyColumns, keys, name);
        }

        Object inc(String name) {
            return get(incColumns, incs, name);
        }

        boolean hasInc(String name) {
            return indexOf(incColumns, name) >= 0;
        }

        void setInc(String name, Object value) {
            int idx = indexOf(incColumns, name);
            if (idx >= 0) {
                incs.set(idx, value);
            }
        }

        StateRows.Column keyColumn(String name) {
            int idx = indexOf(keyColumns, name);
            if (idx < 0) {
                throw new FailClosedException("missing key column " + name);
            }
            return keyColumns.get(idx);
        }

        StateRows.Column incColumn(String name) {
            int idx = indexOf(incColumns, name);
            if (idx < 0) {
                throw new FailClosedException("missing included column " + name);
            }
            return incColumns.get(idx);
        }

        private static Object get(List<StateRows.Column> columns, List<Object> values,
                String name) {
            int idx = indexOf(columns, name);
            if (idx < 0) {
                throw new FailClosedException("manifest column " + name + " not present in row");
            }
            return values.get(idx);
        }

        private static int indexOf(List<StateRows.Column> columns, String name) {
            for (int i = 0; i < columns.size(); i++) {
                if (columns.get(i).name().equals(name)) {
                    return i;
                }
            }
            return -1;
        }
    }

    // ------------------------------------------------------------------
    // Header index and ancestry view
    // ------------------------------------------------------------------

    private static final class HeaderIndex {
        final Map<String, Long> chainlength = new HashMap<>();
        final Map<String, Long> slot = new HashMap<>();
        final Map<String, String> type = new HashMap<>();

        static HeaderIndex from(Context ctx, TableSnapshot blocks) {
            HeaderIndex out = new HeaderIndex();
            for (Row row : blocks.rows) {
                RowView rv = new RowView(blocks, row);
                Sha256Hash hash = asHash(rv.key("hash"));
                Long cl = asLong(rv.inc("chainlength"));
                Long sl = asLong(rv.inc("slot"));
                String bt = asString(rv.inc("blocktype"));
                if (hash == null) {
                    throw new FailClosedException("blocks hash is malformed");
                }
                String key = hashHex(hash);
                Long prior = out.chainlength.put(key, cl);
                if (prior != null && cl != null && !prior.equals(cl)) {
                    throw new FailClosedException("duplicate blocks header " + hash
                            + " with different chainlength");
                }
                if (sl != null) {
                    out.slot.put(key, sl);
                }
                if (bt != null) {
                    out.type.put(key, bt);
                }
            }
            return out;
        }

        Long chainlength(Sha256Hash hash) {
            return chainlength.get(hashHex(hash));
        }

        Long slot(Sha256Hash hash) {
            return slot.get(hashHex(hash));
        }

        String type(Sha256Hash hash) {
            return type.get(hashHex(hash));
        }
    }

    private static final class AncestryIndex {
        final CheckpointContext cp;
        final Map<String, Long> onAncestry;
        final long windowStart;
        final HeaderIndex headers;
        final long walkedMinChainlength;
        final boolean complete;
        final boolean bodiesIncomplete;
        final FloorView floor;

        AncestryIndex(CheckpointContext cp, Map<String, Long> onAncestry, long windowStart,
                HeaderIndex headers, long walkedMinChainlength, boolean complete,
                boolean bodiesIncomplete, FloorView floor) {
            this.cp = cp;
            this.onAncestry = onAncestry;
            this.windowStart = windowStart;
            this.headers = headers;
            this.walkedMinChainlength = walkedMinChainlength;
            this.complete = complete;
            this.bodiesIncomplete = bodiesIncomplete;
            this.floor = floor;
        }

        static AncestryIndex build(BlockStoreInterface store, NetworkParameters params,
                CheckpointContext cp, long windowStart, HeaderIndex headers, FloorView floor,
                long expectedEraId) {
            Map<String, Long> map = new HashMap<>();
            boolean complete = false;
            boolean bodiesIncomplete = false;
            long walkedMin = 0;
            try {
                AncestryFold fold = AncestryFold.walkFromVerifiedFloor(cp.checkpoint(), cp.chainlength(), store,
                        params, expectedEraId);
                for (AncestryFold.Beacon b : fold.beacons()) {
                    if (b.chainlength() <= cp.chainlength()) {
                        map.merge(hashHex(b.hash()), b.chainlength(), Math::min);
                    }
                }
                for (Map.Entry<Sha256Hash, Long> e : fold.confirmedBlocks().entrySet()) {
                    if (e.getValue() <= cp.chainlength()) {
                        map.merge(hashHex(e.getKey()), e.getValue(), Math::min);
                    }
                }
                complete = fold.isComplete();
                walkedMin = 0;
            } catch (TransientCheckException e) {
                map = new HashMap<>();
            } catch (BlockStoreException e) {
                map = new HashMap<>();
            } catch (RuntimeException e) {
                // A store/fold shape that cannot serve the full ancestry falls
                // back to the bounded reward-chain walk below.
                map = new HashMap<>();
            }
            if (!complete) {
                map = new HashMap<>();
                long floorCl = floor == null ? Long.MIN_VALUE
                        : floor.floor.checkpointChainlength;
                Sha256Hash floorHash = floor == null ? null : bytesHash(floor.floor.checkpointHash);
                Sha256Hash cursor = cp.checkpoint();
                long cl = cp.chainlength();
                Set<String> visited = new HashSet<>();
                walkedMin = cl;
                while (cursor != null) {
                    String h = hashHex(cursor);
                    if (!visited.add(h)) {
                        throw new TransientCheckException("ancestry cycle at " + cursor);
                    }
                    map.putIfAbsent(h, cl);
                    if (floor != null && cursor.equals(floorHash)) {
                        if (cl != floorCl) {
                            throw new TransientCheckException("floor checkpoint chainlength "
                                    + floorCl + " != walked chainlength " + cl);
                        }
                        walkedMin = Math.min(walkedMin, cl);
                        break;
                    }
                    if (cl == 0) {
                        walkedMin = 0;
                        break;
                    }
                    // Confirmed non-beacon blocks referenced by this reward beacon.
                    try {
                        Block block = store.get(cursor);
                        if (block != null) {
                            RewardInfo ri = rewardInfoOrNull(block, cursor);
                            if (ri != null && ri.getBlocks() != null) {
                                for (Sha256Hash ref : ri.getBlocks()) {
                                    if (ref != null) {
                                        map.merge(hashHex(ref), cl, Math::min);
                                    }
                                }
                            }
                        } else if (store.isBlockPruned(cursor)) {
                            bodiesIncomplete = true;
                        }
                    } catch (BlockStoreException e) {
                        bodiesIncomplete = true;
                    } catch (RuntimeException e) {
                        bodiesIncomplete = true;
                    }
                    Sha256Hash prev;
                    try {
                        prev = store.getRewardPrevBlockHash(cursor);
                    } catch (BlockStoreException e) {
                        throw new TransientCheckException("reward chain link unreadable at " + cursor,
                                e);
                    }
                    if (prev == null || prev.equals(Sha256Hash.ZERO_HASH)) {
                        if (cl == 0) {
                            walkedMin = 0;
                            break;
                        }
                        throw new TransientCheckException("reward chain ends before genesis at "
                                + cursor + " (chainlength " + cl + ")");
                    }
                    long prevCl;
                    try {
                        prevCl = store.getRewardChainLength(prev);
                    } catch (BlockStoreException e) {
                        throw new TransientCheckException("reward chain position unreadable at "
                                + prev, e);
                    }
                    if (prevCl < 0 || prevCl >= cl) {
                        throw new TransientCheckException("reward chain position invalid at "
                                + prev + ": " + prevCl + " (from " + cl + ")");
                    }
                    if (prevCl < windowStart) {
                        // Link itself is on ancestry; below-window history is not walked.
                        map.putIfAbsent(hashHex(prev), prevCl);
                        walkedMin = prevCl;
                        break;
                    }
                    cursor = prev;
                    cl = prevCl;
                    walkedMin = cl;
                }
                complete = false;
            }
            return new AncestryIndex(cp, map, windowStart, headers, walkedMin, complete,
                    bodiesIncomplete, floor);
        }

        private static RewardInfo rewardInfoOrNull(Block block, Sha256Hash hash) {
            try {
                if (block.getTransactions() == null || block.getTransactions().isEmpty()
                        || block.getTransactions().get(0).getData() == null) {
                    return null;
                }
                return new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
            } catch (RuntimeException e) {
                return null;
            }
        }

        private static Sha256Hash bytesHash(byte[] bytes) {
            if (bytes == null || bytes.length != 32) {
                return null;
            }
            return Sha256Hash.wrap(bytes);
        }

        OwnerDecision ownerDecision(Sha256Hash hash) {
            if (hash == null) {
                return OwnerDecision.NOT_ON_ANCESTRY;
            }
            String key = hashHex(hash);
            Long pos = onAncestry.get(key);
            if (pos != null) {
                if (pos > cp.chainlength()) {
                    return OwnerDecision.NOT_ON_ANCESTRY;
                }
                if (floor != null && pos <= floor.floor.checkpointChainlength) {
                    return OwnerDecision.FLOOR_BASELINE;
                }
                return OwnerDecision.ON_ANCESTRY;
            }
            Long headerCl = headers.chainlength(hash);
            if (headerCl != null) {
                if (headerCl > cp.chainlength()) {
                    return OwnerDecision.NOT_ON_ANCESTRY;
                }
                if (floor != null && headerCl <= floor.floor.checkpointChainlength) {
                    return OwnerDecision.FLOOR_BASELINE;
                }
                if (headerCl < windowStart) {
                    // Below the confirmed window (or at/below the floor) needs R21 floor
                    // membership; the caller checks the leaf against the floor image.
                    return floor != null ? OwnerDecision.FLOOR_BASELINE
                            : OwnerDecision.DEFER;
                }
                if (complete) {
                    return OwnerDecision.NOT_ON_ANCESTRY; // side branch/orphan in complete view
                }
                if (bodiesIncomplete) {
                    return OwnerDecision.DEFER;
                }
                return OwnerDecision.NOT_ON_ANCESTRY;
            }
            // No retained header for this hash.
            if (floor != null) {
                // A verified floor exists: an owner without a retained header is
                // not classified as a side branch/orphan. The floor membership
                // image decides include (present with matching value), exclude
                // (absent) or defer (present with a mismatching value). Only a
                // complete non-floor ancestry may conclude NOT_ON_ANCESTRY here.
                return OwnerDecision.FLOOR_BASELINE;
            }
            if (complete) {
                return OwnerDecision.NOT_ON_ANCESTRY;
            }
            if (bodiesIncomplete) {
                return OwnerDecision.DEFER;
            }
            return OwnerDecision.DEFER;
        }

        RowDecision ownerDecisionForRow(Sha256Hash hash) {
            return switch (ownerDecision(hash)) {
                case ON_ANCESTRY -> RowDecision.INCLUDE;
                case NOT_ON_ANCESTRY -> RowDecision.EXCLUDE;
                case FLOOR_BASELINE -> RowDecision.FLOOR;
                case DEFER -> RowDecision.DEFER;
            };
        }

        Long chainlengthOfOnAncestry(Sha256Hash hash) {
            String key = hashHex(hash);
            Long pos = onAncestry.get(key);
            if (pos != null) {
                return pos;
            }
            return headers.chainlength(hash);
        }

        /** Spender/owner position: prefer the retained header chainlength (A.4). */
        Long chainlengthForBlock(Sha256Hash hash) {
            Long headerCl = headers.chainlength(hash);
            if (headerCl != null) {
                return headerCl;
            }
            return onAncestry.get(hashHex(hash));
        }

        Long headerChainlength(Sha256Hash hash) {
            return headers.chainlength(hash);
        }

        Sha256Hash canonicalEpochBoundary(long epoch, long slotsPerEpoch) {
            long boundarySlot = epoch * slotsPerEpoch;
            Sha256Hash best = null;
            long bestSlot = Long.MIN_VALUE;
            for (Map.Entry<String, Long> e : onAncestry.entrySet()) {
                if (e.getValue() > cp.chainlength()) {
                    continue;
                }
                Sha256Hash h = parseHashHex(e.getKey());
                if (h == null) {
                    continue;
                }
                String type = headers.type(h);
                if (type == null || !type.toUpperCase(Locale.ROOT).contains("BEACON")) {
                    continue;
                }
                Long slot = headers.slot(h);
                if (slot == null || slot < 0 || slot >= boundarySlot) {
                    continue;
                }
                if (slot > bestSlot || (slot == bestSlot && best != null
                        && h.toString().compareTo(best.toString()) < 0)) {
                    best = h;
                    bestSlot = slot;
                }
            }
            return best;
        }
    }

    /** Verified A.21 floor baseline view over FloorMembershipImage leaves. */
    private static final class FloorView {
        final SnapshotFloor floor;
        final VerifiedFloorBaseline baseline;

        FloorView(VerifiedFloorBaseline baseline) {
            this.baseline = baseline;
            this.floor = baseline.floor;
        }

        static FloorView load(BlockStoreInterface store, NetworkParameters params,
                CheckpointContext cp, long windowStart, long expectedEraId) {
            VerifiedFloorBaseline baseline = VerifiedFloorBaseline.load(store, params,
                    cp.checkpoint(), cp.chainlength(), windowStart, expectedEraId);
            return baseline == null ? null : new FloorView(baseline);
        }

        FloorCheck check(String module, StateTree.Leaf leaf) {
            if (!baseline.hasModule(module)) {
                return FloorCheck.EXCLUDE; // module not in the floor baseline
            }
            byte[] valueHash = baseline.valueHash(module, leaf.keyMaterial());
            if (valueHash == null) {
                return FloorCheck.EXCLUDE;
            }
            return Arrays.equals(valueHash, StateTree.valueHash(leaf.valueBytes()))
                    ? FloorCheck.ALLOW : FloorCheck.DEFER;
        }
    }
}
