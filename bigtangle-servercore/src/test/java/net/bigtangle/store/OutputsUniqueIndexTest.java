package net.bigtangle.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.params.TestParams;

/**
 * {@code outputs} is the only table in the schema without a PRIMARY KEY, which
 * made {@code PostgreSQLFullBlockStore.duplicateInsert()}'s
 * "ON CONFLICT DO NOTHING" a silent no-op: every re-connect of an
 * already-indexed block appended another copy of the same outpoint and every
 * balance/spend-candidate query summed the copies (2026-10-03 prod audit of the
 * ORDER chain: 62132 duplicated outpoints, up to 204 copies, 13944 extra
 * spendable BC rows).
 */
public class OutputsUniqueIndexTest {

    private static final String UNIQUE_INDEX = "outputs_hash_outputindex_blockhash_uniq";

    private static final class Probe extends PostgreSQLFullBlockStore {
        Probe() {
            super(TestParams.get(), null);
        }

        List<String> indexes() {
            return getCreateIndexesSQL();
        }

        List<String> migration() {
            return outputsMigrationSQL();
        }

        String duplicate() {
            return duplicateInsert();
        }
    }

    @Test
    public void freshSchemaKeysOutputsOnHashIndexBlockhash() {
        String ddl = String.join("\n", new Probe().indexes());
        assertTrue(ddl.contains("CREATE UNIQUE INDEX IF NOT EXISTS " + UNIQUE_INDEX
                + " ON outputs (hash, outputindex, blockhash)"),
                "without a unique key duplicateInsert() silently appends copies:\n" + ddl);
    }

    @Test
    public void postgresInsertsCarryTheConflictClause() {
        assertTrue(new Probe().duplicate().contains("ON CONFLICT"),
                "the Postgres store must turn a re-insert into a no-op");
    }

    @Test
    public void migrationDedupesBeforeBuildingTheUniqueIndex() {
        List<String> migration = new Probe().migration();
        assertEquals(2, migration.size(), "dedupe first, then the index: " + migration);
        String dedupe = migration.get(0);
        assertTrue(dedupe.startsWith("DELETE FROM outputs"), "dedupe must run first: " + dedupe);
        assertTrue(dedupe.contains("row_number() OVER"), dedupe);
        assertTrue(dedupe.contains("PARTITION BY hash, outputindex, blockhash"), dedupe);
        // the consumed copy has to win, otherwise the migration resurrects a
        // spent outpoint as spendable
        assertTrue(dedupe.contains("ORDER BY spent DESC"), dedupe);
        assertTrue(migration.get(1).contains(UNIQUE_INDEX), "index second: " + migration.get(1));
    }
}
