package com.nabd.hms.shared.persistence;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * OPS-011: every read inside the annotated class or method goes to the primary, even inside a readOnly transaction.
 * For safety reads that must never be stale: allergies / Rx safety, active Rx, pregnancy, stock at dispense, slot at booking,
 * invoice totals and break-glass. Without a configured replica this is a no-op. Enforced by Ops011PrimaryOnlyRulesTest.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface PrimaryOnly {
}
