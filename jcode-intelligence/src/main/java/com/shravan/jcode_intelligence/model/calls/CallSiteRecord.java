package com.shravan.jcode_intelligence.model.calls;

import java.util.List;

/**
 * Immutable indexed record representing a single call site, method reference,
 * Spring/DI usage, or type-hierarchy link extracted during repository ingestion.
 */
public record CallSiteRecord(
        String entryType,
        CallKind kind,
        String repositoryId,
        String generationId,
        String revision,
        String callerFilePath,
        int callLine,
        int callerStartLine,
        int callerEndLine,
        String callerPackage,
        String callerClass,
        String callerMethod,
        String callerSignature,
        String callerChunkId,
        boolean inLambda,
        boolean recursive,
        String snippet,
        String calleeName,
        String calleeOwnerFqn,
        String calleeOwnerSimple,
        String calleeSignature,
        List<String> calleeParamTypesSimple,
        List<String> calleeParamTypesFqn,
        int argCount,
        boolean interfaceTarget,
        boolean resolved,
        String resolutionNote,
        String receiverExpression,
        String receiverTypeSimple,
        String receiverTypeFqn,
        String springBeanName,
        String springAnnotation,
        boolean springWiringVerified,
        List<String> superTypesSimple,
        List<String> superTypesFqn
) {
    public static final String ENTRY_CALL_SITE = "CALL_SITE";
    public static final String ENTRY_SPRING_USAGE = "SPRING_USAGE";
    public static final String ENTRY_TYPE_HIERARCHY = "TYPE_HIERARCHY";
}
