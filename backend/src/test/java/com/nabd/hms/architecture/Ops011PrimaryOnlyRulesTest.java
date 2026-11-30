package com.nabd.hms.architecture;

import com.nabd.hms.shared.persistence.PrimaryOnly;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * OPS-011: safety reads never come from the read replica. Each class below reads something that must be current at the moment
 * of a clinical or money decision, so it carries @PrimaryOnly (ReadReplicaConfig pins it to the primary, even inside readOnly).
 */
class Ops011PrimaryOnlyRulesTest {

    static final String ROOT = ArchitectureRules.ROOT;

    /** allergies / Rx safety, active Rx, pregnancy, stock at dispense, slot at booking, invoice totals, break-glass. */
    static final List<String> SAFETY_READS = List.of(
            ROOT + ".clinical.RxSafetyService",
            ROOT + ".clinical.LocalRulesRxSafetyService",
            ROOT + ".clinical.AllergyService",
            ROOT + ".clinical.ActiveMedicinesService",
            ROOT + ".clinical.PregnancyStatusRepository",
            ROOT + ".pharmacy.PharmacyService",
            ROOT + ".pharmacy.PharmacyDispenseService",
            ROOT + ".queue.SlotValidator",
            ROOT + ".queue.AppointmentService",
            ROOT + ".billing.CheckoutService",
            ROOT + ".billing.dues.DuesService",
            ROOT + ".billing.DayCloseService",
            ROOT + ".billing.PharmacyReturnService",
            ROOT + ".auth.BreakGlassService");

    static ArchRule primaryOnly(List<String> names) {
        return classes().that().haveNameMatching(String.join("|", names.stream().map(n -> n.replace(".", "\\.")).toList()))
                .should().beAnnotatedWith(PrimaryOnly.class)
                .because("OPS-011: safety reads (allergies, active Rx, pregnancy, stock, slot, invoice totals, break-glass) stay on the primary");
    }

    /** Any future Rx safety engine (e.g. a licensed drug database adapter) is a safety read too. */
    static final ArchRule RX_SAFETY_IMPLEMENTATIONS = classes().that().implement(ROOT + ".clinical.RxSafetyService")
            .should().beAnnotatedWith(PrimaryOnly.class)
            .because("OPS-011: allergy, interaction and pregnancy checks must read the primary");

    @Test
    void safetyReadsArePinnedToThePrimary() {
        JavaClasses main = new ClassFileImporter().withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages(ROOT);
        primaryOnly(SAFETY_READS).check(main);
        RX_SAFETY_IMPLEMENTATIONS.check(main);
        // every listed class exists (a rename must not silently empty the rule)
        SAFETY_READS.forEach(name -> main.get(name));
    }

    @Test
    void theRuleFailsForAnUnpinnedClass() {
        JavaClasses reports = new ClassFileImporter().importPackages(ROOT + ".reports");
        assertThatThrownBy(() -> primaryOnly(List.of(ROOT + ".reports.ReportsService")).check(reports))
                .hasMessageContaining("ReportsService").hasMessageContaining("PrimaryOnly");
    }
}
