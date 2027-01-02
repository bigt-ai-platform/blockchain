package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.store.SnapshotStateRowSource.RowFilter;
import net.bigtai.store.SnapshotStateRowSource.TableSnapshot;

/**
 * A.8 module selection follows the schema a chain actually provisions: L0, L1
 * order and L1 social each install a different subset of module tables, so a
 * snapshot must not fail closed on a module table the chain never carries.
 */
class SnapshotStateCollectorProvisionedModulesTest {

    /** Presence-only row source; rows are never needed for module selection. */
    private static final class PresenceSource implements SnapshotStateRowSource {
        private final Set<String> present = new HashSet<>();

        PresenceSource with(String... tables) {
            for (String t : tables) {
                present.add(t);
            }
            return this;
        }

        PresenceSource without(String... tables) {
            for (String t : tables) {
                present.remove(t);
            }
            return this;
        }

        @Override
        public TableSnapshot readTable(String tableName, RowFilter filter) {
            return TableSnapshot.absent(tableName);
        }

        @Override
        public boolean tablePresent(String tableName) throws BlockStoreException {
            return present.contains(tableName);
        }
    }

    private static Set<String> includeTablesOfModule(String module) {
        Set<String> out = new TreeSet<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_TABLE
                    && (e.classCode() == CoverageEntry.CLASS_INCLUDE
                            || e.classCode() == CoverageEntry.CLASS_MIXED)
                    && e.module().equals(module)) {
                out.add(e.name());
            }
        }
        return out;
    }

    private static Set<String> builtInsAnd(String... modules) {
        Set<String> out = new TreeSet<>(SnapshotStateCollector.BUILT_IN_MODULES);
        for (String m : modules) {
            out.add(m);
        }
        return out;
    }

    /** The prod L1 order schema: every A.8 Include table except the social log. */
    @Test
    void orderChainProvisionsEveryModuleExceptSocial() throws Exception {
        PresenceSource src = new PresenceSource();
        Set<String> all = new TreeSet<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            if (e.kind() == CoverageEntry.KIND_TABLE
                    && (e.classCode() == CoverageEntry.CLASS_INCLUDE
                            || e.classCode() == CoverageEntry.CLASS_MIXED)) {
                all.add(e.name());
            }
        }
        assertEquals(Set.of("social_group_ops"), includeTablesOfModule("social"));
        src.with(all.toArray(String[]::new)).without("social_group_ops");

        Set<String> selected = SnapshotStateCollector.provisionedModules(src);
        assertEquals(builtInsAnd("orders", "contract", "payment", "security"), selected);
        assertFalse(selected.contains("social"),
                "an absent social table must not select the social module");
    }

    /**
     * Prod L1 social schema: order, contract and security tables are absent, the
     * core/bridge/token/payment/stake tables are installed.
     */
    @Test
    void socialChainDropsOrderContractAndSecurityModules() throws Exception {
        PresenceSource src = new PresenceSource();
        src.with("blocks", "txreward", "outputs", "pos_state", "spend_index")
                .with("anchor", "vault")
                .with("tokens")
                .with("stake_deposits", "stake_bonds", "stake_bond_burns")
                .with("multisign", "multisignaddress", "outputsmulti", "paymultisign",
                        "paymultisignaddress", "userdata")
                .with("social_group_ops");

        Set<String> selected = SnapshotStateCollector.provisionedModules(src);
        assertEquals(builtInsAnd("payment", "social"), selected);
        assertFalse(selected.contains("orders"));
        assertFalse(selected.contains("contract"));
        assertFalse(selected.contains("security"));
    }

    /** A store with no module table at all selects only the built-in modules. */
    @Test
    void emptySchemaSelectsOnlyBuiltInModules() throws Exception {
        assertEquals(SnapshotStateCollector.BUILT_IN_MODULES,
                SnapshotStateCollector.provisionedModules(new PresenceSource()));
    }

    /**
     * L0 (store domain {@code CORE}) carries no order module: the core DDL creates
     * the order-book tables the reward pipeline reads, but L0 writes no order
     * state, so {@code orders}/{@code matching}/{@code ordercancel} and the
     * absent {@code orderresult} must not fail an L0 collection closed.
     */
    @Test
    void l0CoreDomainCarriesNoOrderModule() throws Exception {
        PresenceSource l0 = new PresenceSource()
                .with("blocks", "txreward", "outputs", "pos_state", "spend_index")
                .with("anchor", "vault")
                .with("tokens")
                .with("stake_deposits", "stake_bonds", "stake_bond_burns")
                .with("multisign", "multisignaddress", "outputsmulti", "paymultisign",
                        "paymultisignaddress", "userdata")
                .with("orders", "matching", "ordercancel");

        Set<String> core = SnapshotStateCollector.provisionedModules(l0,
                BlockStoreInterface.StoreDomain.CORE);
        assertEquals(builtInsAnd("payment"), core);
        assertFalse(core.contains("orders"), "L0 has no order module state");
        assertFalse(core.contains("contract"));
        assertFalse(core.contains("security"));

        // The same schema on an order node is a partially provisioned order module
        // (no orderresult) and therefore stays selected, failing closed.
        Set<String> order = SnapshotStateCollector.provisionedModules(l0,
                BlockStoreInterface.StoreDomain.ORDER);
        assertEquals(builtInsAnd("orders", "payment"), order);
        assertFalse(sourceHas(l0, "orderresult"));
    }

    private static boolean sourceHas(PresenceSource src, String table) {
        return src.present.contains(table);
    }

    /**
     * A partially provisioned module stays selected so the missing table fails
     * closed instead of being silently dropped from the state root.
     */
    @Test
    void partiallyProvisionedModuleStaysSelected() throws Exception {
        PresenceSource src = new PresenceSource()
                .with("contractevent", "contracteventcancel", "contractresult");
        Set<String> selected = SnapshotStateCollector.provisionedModules(src);
        assertTrue(selected.contains("contract"),
                "contract tables present means the module is provisioned");
        assertTrue(includeTablesOfModule("contract").contains("evm_receipt"));
        assertFalse(includeTablesOfModule("contract").stream()
                        .allMatch(t -> src.present.contains(t)),
                "the fixture is deliberately partial");
        assertEquals(builtInsAnd("contract"), selected);
    }

    /** The default (all modules) selection is unchanged and still available. */
    @Test
    void defaultSelectionStillCoversEveryModule() throws Exception {
        Set<String> all = SnapshotStateCollector.defaultSelectedModules();
        for (String module : includeTablesOfModule("social")) {
            assertTrue(all.contains("social"), module);
        }
        assertTrue(all.containsAll(SnapshotStateCollector.BUILT_IN_MODULES));
        assertTrue(all.contains("contract"));
        assertTrue(all.contains("orders"));
        assertFalse(SnapshotStateCollector.provisionedModules(new PresenceSource())
                .containsAll(all));
    }

    /** A null row source is a programming error, not a silent empty selection. */
    @Test
    void nullRowSourceIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> SnapshotStateCollector.provisionedModules(null));
        assertThrows(IllegalArgumentException.class,
                () -> SnapshotStateCollector.provisionedModules(null,
                        BlockStoreInterface.StoreDomain.CORE));
    }

    /** A null domain falls back to {@code ALL} (every module the schema provisions). */
    @Test
    void nullDomainFallsBackToAll() throws Exception {
        PresenceSource src = new PresenceSource().with("orders", "matching", "orderresult");
        assertEquals(builtInsAnd("orders"),
                SnapshotStateCollector.provisionedModules(src, null));
        assertEquals(builtInsAnd("orders"),
                SnapshotStateCollector.provisionedModules(src,
                        BlockStoreInterface.StoreDomain.ALL));
    }
}
