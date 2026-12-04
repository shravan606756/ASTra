package com.shravan.jcode_intelligence.model.calls;

import java.util.List;

/**
 * Structured representation of a {@code calls} query target.
 *
 * @param rawInput       original user input
 * @param kind           parsed target kind
 * @param ownerType      optional declaring/target type (simple or qualified name)
 * @param methodName     target method name (or {@code "<init>"} for constructor reference; null for {@link TargetKind#TYPE})
 * @param parameterTypes optional parameter type filter for overload disambiguation; {@code null} means match any overload
 * @param displayTarget  canonical normalized display string
 */
public record CallTarget(
        String rawInput,
        TargetKind kind,
        String ownerType,
        String methodName,
        List<String> parameterTypes,
        String displayTarget
) {

    public enum TargetKind {
        /** Unqualified method name (e.g. {@code execute}, {@code execute()}, or {@code execute(BackupJob, ProcessHolder)}). */
        METHOD,
        /** Type-qualified method (e.g. {@code BackupStrategy.execute} or {@code pkg.BackupStrategy.execute(Job)}). */
        QUALIFIED_METHOD,
        /** Explicit method/constructor reference syntax (e.g. {@code BackupStrategy::execute} or {@code Foo::new}). */
        METHOD_REFERENCE,
        /** Class, interface, enum, or record target (e.g. {@code ThreadPoolTaskExecutor}, {@code BackupStrategy}). */
        TYPE
    }

    public boolean hasExplicitSignature() {
        return parameterTypes != null;
    }

    public boolean isOwnerQualified() {
        return ownerType != null && !ownerType.isBlank();
    }
}
