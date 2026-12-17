package fr.polytech.polyopenstack.api.audit;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Name of the action recorded in {@code audit_log} for a write endpoint, e.g. {@code user.create}.
 * Every POST, PUT, PATCH and DELETE endpoint carries one (checked by AuditCoverageTest).
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Audit {
    String value();
}
