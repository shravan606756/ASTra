package com.shravan.jcode_intelligence.dto.response;

/**
 * Single structured call-site, method-reference, or static Spring/DI evidence entry
 * returned inside {@link CallLookupResponse}.
 */
public class CallEvidenceItem {

    private String kind;
    private String filePath;
    private int line;
    private String callerClass;
    private String callerMethod;
    private String callerSignature;
    private String callerChunkId;
    private int callerStartLine;
    private int callerEndLine;
    private boolean inLambda;
    private boolean recursive;
    private String calleeOwner;
    private String calleeName;
    private String calleeSignature;
    private String receiverExpression;
    private String receiverType;
    private String snippet;
    private String springBeanName;
    private String springAnnotation;
    private boolean resolved;
    private boolean springWiringVerified;
    private String note;

    public CallEvidenceItem() {
    }

    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public String getFilePath() {
        return filePath;
    }

    public void setFilePath(String filePath) {
        this.filePath = filePath;
    }

    public int getLine() {
        return line;
    }

    public void setLine(int line) {
        this.line = line;
    }

    public String getCallerClass() {
        return callerClass;
    }

    public void setCallerClass(String callerClass) {
        this.callerClass = callerClass;
    }

    public String getCallerMethod() {
        return callerMethod;
    }

    public void setCallerMethod(String callerMethod) {
        this.callerMethod = callerMethod;
    }

    public String getCallerSignature() {
        return callerSignature;
    }

    public void setCallerSignature(String callerSignature) {
        this.callerSignature = callerSignature;
    }

    public String getCallerChunkId() {
        return callerChunkId;
    }

    public void setCallerChunkId(String callerChunkId) {
        this.callerChunkId = callerChunkId;
    }

    public int getCallerStartLine() {
        return callerStartLine;
    }

    public void setCallerStartLine(int callerStartLine) {
        this.callerStartLine = callerStartLine;
    }

    public int getCallerEndLine() {
        return callerEndLine;
    }

    public void setCallerEndLine(int callerEndLine) {
        this.callerEndLine = callerEndLine;
    }

    public boolean isInLambda() {
        return inLambda;
    }

    public void setInLambda(boolean inLambda) {
        this.inLambda = inLambda;
    }

    public boolean isRecursive() {
        return recursive;
    }

    public void setRecursive(boolean recursive) {
        this.recursive = recursive;
    }

    public String getCalleeOwner() {
        return calleeOwner;
    }

    public void setCalleeOwner(String calleeOwner) {
        this.calleeOwner = calleeOwner;
    }

    public String getCalleeName() {
        return calleeName;
    }

    public void setCalleeName(String calleeName) {
        this.calleeName = calleeName;
    }

    public String getCalleeSignature() {
        return calleeSignature;
    }

    public void setCalleeSignature(String calleeSignature) {
        this.calleeSignature = calleeSignature;
    }

    public String getReceiverExpression() {
        return receiverExpression;
    }

    public void setReceiverExpression(String receiverExpression) {
        this.receiverExpression = receiverExpression;
    }

    public String getReceiverType() {
        return receiverType;
    }

    public void setReceiverType(String receiverType) {
        this.receiverType = receiverType;
    }

    public String getSnippet() {
        return snippet;
    }

    public void setSnippet(String snippet) {
        this.snippet = snippet;
    }

    public String getSpringBeanName() {
        return springBeanName;
    }

    public void setSpringBeanName(String springBeanName) {
        this.springBeanName = springBeanName;
    }

    public String getSpringAnnotation() {
        return springAnnotation;
    }

    public void setSpringAnnotation(String springAnnotation) {
        this.springAnnotation = springAnnotation;
    }

    public boolean isResolved() {
        return resolved;
    }

    public void setResolved(boolean resolved) {
        this.resolved = resolved;
    }

    public boolean isSpringWiringVerified() {
        return springWiringVerified;
    }

    public void setSpringWiringVerified(boolean springWiringVerified) {
        this.springWiringVerified = springWiringVerified;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }
}
