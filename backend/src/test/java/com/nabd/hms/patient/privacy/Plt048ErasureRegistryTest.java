package com.nabd.hms.patient.privacy;

import com.nabd.hms.patient.internal.privacy.DsrExportService;
import com.nabd.hms.shared.PatientDataExporter.Erasure;
import com.nabd.hms.shared.PatientDataExporter.Table;
import com.nabd.hms.support.ApiTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PLT-048 completeness. Every exported table says what an erasure does with it; the tables an erasure deletes can be deleted (no
 * remaining table holds a foreign key to them that would refuse or leave a half-deleted patient) and the app role may delete from them.
 * To fix a failure: set the table's disposition in its module's PatientDataExporter (delete(), retain(class), deidentify()).
 */
class Plt048ErasureRegistryTest extends ApiTestBase {

    /** Tables the engine deletes itself through their parent before the registry's own DELETEs (ErasureService.finish). */
    private static final Set<String> HANDLED_BY_ENGINE = Set.of("proxy_invites", "secure_link_opens");

    /**
     * m9: master-schema tables an erasure never touches, with the legal basis. They hold clinic business identifiers (GSTIN, PAN, licence and
     * registration numbers), not patient data, so no PatientDataExporter declares them. Add a table here only with a stated basis.
     */
    private static final Map<String, String> ERASURE_EXEMPT = Map.of("master.tenant_verifications", "tax/regulatory retention");

    private final JdbcTemplate su = new JdbcTemplate(superuserDataSource());

    @Autowired DsrExportService exports;

    private List<Table> declared() {
        List<Table> all = new ArrayList<>();
        exports.registry().forEach(e -> all.addAll(e.tables()));
        return all;
    }

    @Test
    void m9_exemptMasterTablesExistCarryALegalBasisAndAreNeverPatientExports() {
        Set<String> exported = new TreeSet<>();
        declared().forEach(t -> exported.add(t.name()));
        ERASURE_EXEMPT.forEach((table, basis) -> {
            assertThat(basis).as("legal basis of %s", table).isNotBlank();
            assertThat(su.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, table)).as("%s exists", table).isTrue();
            assertThat(exported).as("%s is not a patient export", table).doesNotContain(table, table.substring(table.indexOf('.') + 1));
        });
        assertThat(ERASURE_EXEMPT).containsEntry("master.tenant_verifications", "tax/regulatory retention");
    }

    @Test
    void everyExportedTableHasADispositionAndARetainedTableNamesItsClass() {
        for (Table t : declared()) {
            if (!t.exported()) {
                continue;
            }
            assertThat(t.erasure()).as("erasure disposition of %s", t.name()).isNotEqualTo(Erasure.UNSET);
            if (t.erasure() == Erasure.RETAIN) {
                assertThat(t.retentionClass()).as("retention class of %s", t.name()).isIn("clinical", "tax", "audit", "consent");
            }
        }
    }

    @Test
    void aDeletedTableIsNeverReferencedByATableThatSurvives() {
        Set<String> deleted = new TreeSet<>();
        declared().stream().filter(t -> t.exported() && t.erasure() == Erasure.DELETE).forEach(t -> deleted.add(t.name()));
        deleted.addAll(HANDLED_BY_ENGINE);
        assertThat(deleted).isNotEmpty();

        // confdeltype: a = no action, r = restrict, c = cascade, n = set null, d = set default
        List<Map<String, Object>> fks = su.queryForList("""
                SELECT c.conrelid::regclass::text AS child, c.confrelid::regclass::text AS parent, c.conname, c.confdeltype::text AS del
                  FROM pg_constraint c
                 WHERE c.contype = 'f' AND c.connamespace = 'public'::regnamespace""");
        List<String> blockers = new ArrayList<>();
        for (Map<String, Object> fk : fks) {
            String parent = (String) fk.get("parent");
            String child = (String) fk.get("child");
            String del = (String) fk.get("del");
            if (deleted.contains(parent) && !deleted.contains(child) && ("a".equals(del) || "r".equals(del))) {
                blockers.add(child + " -> " + parent + " (" + fk.get("conname") + ")");
            }
        }
        assertThat(blockers).as("tables that keep rows pointing at a table the erasure deletes: declare the child as delete, or make the FK cascade").isEmpty();
    }

    @Test
    void theAppRoleMayDeleteFromEveryDeletedTable() {
        List<String> missing = new ArrayList<>();
        Set<String> names = new TreeSet<>(HANDLED_BY_ENGINE);
        declared().stream().filter(t -> t.exported() && t.erasure() == Erasure.DELETE).forEach(t -> names.add(t.name()));
        for (String n : names) {
            Boolean ok = su.queryForObject("SELECT has_table_privilege('nabd_app', ?::regclass, 'DELETE')", Boolean.class, "public." + n);
            if (!Boolean.TRUE.equals(ok)) {
                missing.add(n);
            }
        }
        assertThat(missing).as("tables the erasure deletes from but nabd_app cannot").isEmpty();
    }
}
