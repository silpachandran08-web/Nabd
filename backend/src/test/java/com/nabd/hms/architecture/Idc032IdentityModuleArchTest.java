package com.nabd.hms.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** IDC-032: other modules reach the identity plane only through identity.api, and never name an identity table. */
class Idc032IdentityModuleArchTest {

    static final String ROOT = ArchitectureRules.ROOT;

    static final ArchRule ONLY_IDENTITY_API = noClasses().that().resideOutsideOfPackage(ROOT + ".identity..")
            .should().dependOnClassesThat(resideInAPackage(ROOT + ".identity..").and(resideOutsideOfPackage(ROOT + ".identity.api..")))
            .because("IDC-032: the identity plane is reached through identity.api interfaces only, never its internals");

    private static final Pattern IDENTITY_TABLE = Pattern.compile("(?i)\\b(from|join|into|update|table|truncate)\\s+(only\\s+)?identity\\.\\w");

    @Test
    void mainCodeReachesIdentityOnlyThroughItsApi() {
        JavaClasses main = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages(ROOT);
        assertTrue(main.contain(ROOT + ".identity.internal.IdentityRoleSelfCheck") && main.contain(ROOT + ".identity.api.HealthIds"), "identity imported");
        ONLY_IDENTITY_API.check(main);
    }

    /** Not vacuous: a staff class that touched identity.abdm is caught, one that uses identity.api is not. */
    @Test
    void theRuleCatchesAnInternalDependency() {
        JavaClasses bad = new ClassFileImporter().importClasses(com.nabd.hms.staff.Idc032BadStaffFixture.class, com.nabd.hms.identity.integration.AbhaGateway.class);
        assertTrue(ONLY_IDENTITY_API.evaluate(bad).hasViolation());
    }

    /** No SQL outside the identity module names an identity table (the tenant role has no grant on it anyway; this fails the build earlier). */
    @Test
    void noSqlOutsideIdentityNamesAnIdentityTable() throws IOException {
        Path src = Path.of("src/main");
        try (Stream<Path> files = Files.walk(src)) {
            List<String> hits = files.filter(Files::isRegularFile).filter(p -> !p.toString().replace('\\', '/').contains("/com/nabd/hms/identity/"))
                    .filter(p -> p.toString().endsWith(".java") || p.toString().endsWith(".sql") || p.toString().endsWith(".xml"))
                    .filter(p -> IDENTITY_TABLE.matcher(read(p)).find()).map(Path::toString).toList();
            assertThat(hits).as("files naming an identity.* table outside the identity module").isEmpty();
        }
        assertTrue(IDENTITY_TABLE.matcher("SELECT 1 FROM identity.people").find());
    }

    private static String read(Path p) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
