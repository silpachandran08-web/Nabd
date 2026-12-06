package com.nabd.hms.organization.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * HOS-002: on a hospital module's controller (or method). While the facility has the module off, every method answers 403 MODULE_OFF.
 * Native and partner both pass: in partner mode the screens still show the mirrored status.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface RequiresHospitalModule {
    /** One of {@link HospitalModules#CODES}. */
    String value();
}
