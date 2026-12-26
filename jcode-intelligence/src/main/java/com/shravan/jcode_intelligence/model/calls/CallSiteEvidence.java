package com.shravan.jcode_intelligence.model.calls;

/**
 * Request-local categorized call-site provenance preserved across hydration, fusion,
 * deduplication, and reranking without flattening categories into a single route.
 */
public record CallSiteEvidence(
        CallSiteCategory category,
        AnswerClassification answerClassification,
        String targetDisplay,
        String canonicalTargetOwner,
        String canonicalTargetMember,
        String callerChunkId,
        String callerClass,
        String callerMethod,
        String callerFilePath,
        int callLine,
        boolean resolved,
        boolean verified,
        String resolutionNote,
        String actualTargetSignature,
        String repositoryId,
        String sparseGenerationId
) {
    public enum CallSiteCategory {
        CONFIRMED_CALL(1),
        INTERFACE_DISPATCH(2),
        METHOD_REFERENCE(3),
        SPRING_USAGE(4),
        UNRESOLVED_CANDIDATE(5);

        private final int rankOrder;

        CallSiteCategory(int rankOrder) {
            this.rankOrder = rankOrder;
        }

        public int rankOrder() {
            return rankOrder;
        }

        public String routeTag() {
            return switch (this) {
                case CONFIRMED_CALL -> "call_site:confirmed";
                case INTERFACE_DISPATCH -> "call_site:interface_dispatch";
                case METHOD_REFERENCE -> "call_site:method_reference";
                case SPRING_USAGE -> "call_site:spring_usage";
                case UNRESOLVED_CANDIDATE -> "call_site:unresolved";
            };
        }
    }

    public enum AnswerClassification {
        DIRECT_ANSWER,
        SUPPORTING_EVIDENCE
    }

    public CallSiteEvidence(CallSiteCategory category, AnswerClassification answerClassification,
                            String targetDisplay, String canonicalTargetOwner, String canonicalTargetMember,
                            String callerChunkId, String callerClass, String callerMethod, String callerFilePath,
                            int callLine, boolean resolved, boolean verified, String resolutionNote) {
        this(category, answerClassification, targetDisplay, canonicalTargetOwner, canonicalTargetMember,
                callerChunkId, callerClass, callerMethod, callerFilePath, callLine, resolved, verified,
                resolutionNote, null, null, null);
    }

    public CallSiteEvidence {
        category = category != null ? category : CallSiteCategory.UNRESOLVED_CANDIDATE;
        answerClassification = answerClassification != null ? answerClassification : AnswerClassification.SUPPORTING_EVIDENCE;
        targetDisplay = targetDisplay != null ? targetDisplay : "";
        canonicalTargetOwner = canonicalTargetOwner != null ? canonicalTargetOwner : "";
        canonicalTargetMember = canonicalTargetMember != null ? canonicalTargetMember : "";
        callerChunkId = callerChunkId != null ? callerChunkId : "";
        callerClass = callerClass != null ? callerClass : "";
        callerMethod = callerMethod != null ? callerMethod : "";
        callerFilePath = callerFilePath != null ? callerFilePath : "";
        resolutionNote = resolutionNote != null ? resolutionNote : "";
    }

    public String occurrenceKey() {
        return category.name() + "|" + targetDisplay + "|" + callerChunkId + "|" + callerFilePath + "|" + callLine + "|" + resolutionNote;
    }

    public static CallSiteEvidence fromRecord(CallSiteCategory category,
                                              CallTarget target,
                                              CallSiteRecord record) {
        return fromRecord(category, target, record, null);
    }

    public static CallSiteEvidence fromRecord(CallSiteCategory category, CallTarget target,
                                              CallSiteRecord record, String sparseGenerationId) {
        boolean resolved = record != null && record.resolved();
        boolean verified = isIndependentlyVerified(category, target, record);
        AnswerClassification classification = switch (category) {
            case CONFIRMED_CALL -> resolved ? AnswerClassification.DIRECT_ANSWER : AnswerClassification.SUPPORTING_EVIDENCE;
            case INTERFACE_DISPATCH -> verified ? AnswerClassification.DIRECT_ANSWER : AnswerClassification.SUPPORTING_EVIDENCE;
            case METHOD_REFERENCE, SPRING_USAGE, UNRESOLVED_CANDIDATE -> AnswerClassification.SUPPORTING_EVIDENCE;
        };
        String owner = record != null ? record.calleeOwnerFqn() : "";
        // Independently confirmed dispatch binds to the resolved receiver type.
        if (category == CallSiteCategory.INTERFACE_DISPATCH && verified && record != null
                && record.receiverTypeFqn() != null) owner = record.receiverTypeFqn();
        String member = record != null ? record.calleeName() : "";
        return new CallSiteEvidence(
                category,
                classification,
                target != null && target.displayTarget() != null ? target.displayTarget() : "",
                owner,
                member,
                record != null ? record.callerChunkId() : "",
                record != null ? record.callerClass() : "",
                record != null ? record.callerMethod() : "",
                record != null ? record.callerFilePath() : "",
                record != null ? record.callLine() : 0,
                resolved,
                verified,
                record != null ? record.resolutionNote() : "",
                record != null ? record.calleeSignature() : null,
                record != null ? record.repositoryId() : null,
                sparseGenerationId
        );
    }

    private static boolean isIndependentlyVerified(CallSiteCategory category, CallTarget target, CallSiteRecord record) {
        if (record == null || !record.resolved()) {
            return false;
        }
        if (category == CallSiteCategory.CONFIRMED_CALL) {
            return true;
        }
        if (category == CallSiteCategory.INTERFACE_DISPATCH) {
            String note = record.resolutionNote();
            boolean fallbackSupertypeNote = note != null
                    && note.startsWith("Polymorphic/interface dispatch candidate via supertype");
            if (fallbackSupertypeNote) {
                return false;
            }
            if (record.receiverTypeFqn() == null || record.receiverTypeFqn().isBlank()) {
                return false;
            }
            if (target != null && target.isOwnerQualified() && target.ownerType() != null) {
                String reqOwner = target.ownerType().trim();
                String receiverFqn = record.receiverTypeFqn().trim();
                String receiverSimple = record.receiverTypeSimple() != null ? record.receiverTypeSimple().trim() : "";
                return reqOwner.equals(receiverFqn)
                        || receiverFqn.endsWith("." + reqOwner)
                        || reqOwner.equals(receiverSimple);
            }
            return record.calleeOwnerFqn() != null && !record.calleeOwnerFqn().isBlank();
        }
        return category == CallSiteCategory.SPRING_USAGE && record.springWiringVerified();
    }
}
