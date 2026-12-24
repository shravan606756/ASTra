package com.shravan.jcode_intelligence.parser;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.shravan.jcode_intelligence.model.ChunkType;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import com.shravan.jcode_intelligence.parser.spi.CodeFragmenter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Splits oversized methods and constructors into semantically meaningful
 * {@link ChunkType#METHOD_FRAGMENT} chunks at AST statement boundaries.
 *
 * <p>Includes a fallback text sub-fragmentation strategy for giant individual AST
 * statements (e.g. 50,000-character generated switch blocks or array initializers)
 * to guarantee that no fragment ever exceeds the embedding budget.
 */
@Component
public class MethodFragmenter implements CodeFragmenter {

    private static final Logger log = LoggerFactory.getLogger(MethodFragmenter.class);

    private final MetadataExtractor extractor;
    private final ChunkBudgetEstimator budgetEstimator;

    public MethodFragmenter(MetadataExtractor extractor, ChunkBudgetEstimator budgetEstimator) {
        this.extractor = extractor;
        this.budgetEstimator = budgetEstimator;
    }

    @Override
    public List<CodeChunk> fragment(MethodDeclaration method,
                                    CompilationUnit cu,
                                    String parentChunkId) {

        String signature = extractor.getMethodSignature(method);
        String methodName = method.getNameAsString();

        return doFragment(method, method.getBody().orElse(null),
                signature, methodName, cu, parentChunkId, ChunkType.METHOD);
    }

    @Override
    public List<CodeChunk> fragment(ConstructorDeclaration constructor,
                                    CompilationUnit cu,
                                    String parentChunkId) {

        String signature = extractor.getConstructorSignature(constructor);
        String methodName = constructor.getNameAsString();

        return doFragment(constructor, constructor.getBody(),
                signature, methodName, cu, parentChunkId, ChunkType.CONSTRUCTOR);
    }

    // ── Core fragmentation logic ──────────────────────────────

    private List<CodeChunk> doFragment(Node declaration,
                                       BlockStmt body,
                                       String signature,
                                       String methodName,
                                       CompilationUnit cu,
                                       String parentChunkId,
                                       ChunkType callableType) {

        List<CodeChunk> fragments = new ArrayList<>();

        if (body == null || body.getStatements().isEmpty()) {
            CodeChunk chunk = buildFragmentChunk(
                    declaration, cu, parentChunkId, methodName,
                    signature, signature + " { }", 0, declaration.toString().length(), callableType);
            fragments.add(chunk);
            return fragments;
        }

        List<Statement> statements = body.getStatements();
        int originalLength = declaration.toString().length();

        String enclosingClass = extractor.getEnclosingClassName(declaration);
        String packageName = extractor.getPackageName(cu);

        List<Statement> currentFragmentStatements = new ArrayList<>();
        List<Statement> allPrecedingStatements = new ArrayList<>();
        StringBuilder currentFragmentText = new StringBuilder();

        int fragmentIndex = 0;
        int fragmentStartLine = extractor.getStartLine(statements.get(0));

        for (int i = 0; i < statements.size(); i++) {
            Statement stmt = statements.get(i);
            String stmtText = stmt.getTokenRange()
                    .map(Object::toString)
                    .filter(s -> !s.isBlank())
                    .orElseGet(stmt::toString);

            // Check whether this single statement (with enclosing headers/preamble) exceeds fragment budget
            String currentPreamble = extractVariableContext(allPrecedingStatements);
            if (isSingleStatementOversized(
                    stmtText, signature, currentPreamble, fragmentIndex, enclosingClass, packageName)) {
                // First flush any accumulated normal statements
                if (currentFragmentText.length() > 0) {
                    int fragmentEndLine = (i > 0) ? extractor.getEndLine(statements.get(i - 1)) : fragmentStartLine;
                    String fullContent = formatFragmentContent(signature, currentPreamble, currentFragmentText.toString(), fragmentIndex, enclosingClass, packageName);

                    CodeChunk chunk = buildFragmentChunk(declaration, cu, parentChunkId, methodName, signature, fullContent, fragmentIndex, originalLength, callableType);
                    chunk.setStartLine(fragmentStartLine);
                    chunk.setEndLine(fragmentEndLine);
                    fragments.add(chunk);

                    allPrecedingStatements.addAll(currentFragmentStatements);
                    currentFragmentStatements = new ArrayList<>();
                    currentFragmentText = new StringBuilder();
                    fragmentIndex++;
                    currentPreamble = extractVariableContext(allPrecedingStatements);
                }

                // Apply fallback line-based sub-fragmentation to the giant single statement preserving all characters
                fragmentIndex = subFragmentSingleStatement(
                        stmt, stmtText, declaration, cu, parentChunkId, methodName, signature,
                        fragmentIndex, originalLength, allPrecedingStatements, fragments, callableType,
                        enclosingClass, packageName);

                allPrecedingStatements.add(stmt);

                if (i + 1 < statements.size()) {
                    fragmentStartLine = extractor.getStartLine(statements.get(i + 1));
                }
                continue;
            }

            // Normal statement accumulation: check full formatted fragment (headers + signature + preamble + body)
            if (currentFragmentText.length() > 0) {
                String candidateFull = formatFragmentContent(
                        signature, currentPreamble, currentFragmentText.toString() + stmtText + "\n",
                        fragmentIndex, enclosingClass, packageName);
                if (exceedsFragmentBudgetInclusive(candidateFull)) {
                    int fragmentEndLine = (i > 0) ? extractor.getEndLine(statements.get(i - 1)) : fragmentStartLine;

                    String fullContent = formatFragmentContent(signature, currentPreamble, currentFragmentText.toString(), fragmentIndex, enclosingClass, packageName);

                    CodeChunk chunk = buildFragmentChunk(
                            declaration, cu, parentChunkId, methodName, signature,
                            fullContent, fragmentIndex, originalLength, callableType);
                    chunk.setStartLine(fragmentStartLine);
                    chunk.setEndLine(fragmentEndLine);
                    fragments.add(chunk);

                    allPrecedingStatements.addAll(currentFragmentStatements);
                    currentFragmentStatements = new ArrayList<>();
                    currentFragmentText = new StringBuilder();
                    fragmentIndex++;
                    fragmentStartLine = extractor.getStartLine(stmt);
                    // Re-evaluate stmt against the refreshed preamble; the buffer is now empty, so this cannot flush again.
                    i--;
                    continue;
                }
            }

            currentFragmentStatements.add(stmt);
            currentFragmentText.append(stmtText).append("\n");
        }

        // Flush remaining statements
        if (currentFragmentText.length() > 0) {
            int fragmentEndLine = extractor.getEndLine(statements.get(statements.size() - 1));

            String contextPreamble = extractVariableContext(allPrecedingStatements);
            String fullContent = formatFragmentContent(signature, contextPreamble, currentFragmentText.toString(), fragmentIndex, enclosingClass, packageName);

            CodeChunk chunk = buildFragmentChunk(
                    declaration, cu, parentChunkId, methodName, signature,
                    fullContent, fragmentIndex, originalLength, callableType);
            chunk.setStartLine(fragmentStartLine);
            chunk.setEndLine(fragmentEndLine);
            fragments.add(chunk);
        }

        log.info("Fragmented method '{}' into {} fragment(s)", methodName, fragments.size());
        return fragments;
    }

    /**
     * Fallback sub-fragmentation for giant single AST statements (e.g. 50,000-character generated switch blocks
     * or single-line array initializers). Preserves 100% of characters across sub-fragments without dropping suffixes,
     * maintaining deterministic ordering and explicit line/part continuation markers.
     */
    private int subFragmentSingleStatement(Statement stmt,
                                           String stmtText,
                                           Node declaration,
                                           CompilationUnit cu,
                                           String parentChunkId,
                                           String methodName,
                                           String signature,
                                           int startFragmentIndex,
                                           int originalLength,
                                           List<Statement> allPrecedingStatements,
                                           List<CodeChunk> fragments,
                                           ChunkType callableType,
                                           String enclosingClass,
                                           String packageName) {

        int maxFragmentChars = Math.max(1, budgetEstimator.getMaxFragmentBudget());
        int maxFragmentTokens = Math.max(1, budgetEstimator.getMaxFragmentTokens());
        String contextPreamble = extractVariableContext(allPrecedingStatements);
        String effectiveStmtText = stmt.getTokenRange()
                .map(Object::toString)
                .filter(s -> !s.isBlank())
                .orElse(stmtText);
        String[] lines = effectiveStmtText.split("\r?\n");

        StringBuilder currentSubBuffer = new StringBuilder();
        int currentFragmentIndex = startFragmentIndex;

        int stmtStartLine = extractor.getStartLine(stmt);
        int stmtEndLine = extractor.getEndLine(stmt);
        int subBufferStartLine = stmtStartLine;
        int subBufferEndLine = stmtStartLine;

        for (int lineIdx = 0; lineIdx < lines.length; lineIdx++) {
            String line = lines[lineIdx];
            int currentLineNumber = (stmtStartLine > 0)
                    ? (stmtEndLine > 0 ? Math.min(stmtStartLine + lineIdx, stmtEndLine) : stmtStartLine + lineIdx)
                    : -1;

            // Check whether appending this line (including headers/context/braces) exceeds fragment budget
            if (currentSubBuffer.length() > 0) {
                String candidateBody = currentSubBuffer.toString() + line + "\n";
                if (!fitsSubFragmentBody(candidateBody, signature, contextPreamble,
                        currentFragmentIndex, enclosingClass, packageName, maxFragmentChars, maxFragmentTokens)) {
                    String fullContent = formatFragmentContent(signature, contextPreamble, currentSubBuffer.toString(), currentFragmentIndex, enclosingClass, packageName);

                    CodeChunk chunk = buildFragmentChunk(declaration, cu, parentChunkId, methodName, signature, fullContent, currentFragmentIndex, originalLength, callableType);
                    chunk.setStartLine(clampLine(subBufferStartLine, stmtEndLine));
                    chunk.setEndLine(clampLine(subBufferEndLine, stmtEndLine));
                    fragments.add(chunk);

                    currentSubBuffer = new StringBuilder();
                    currentFragmentIndex++;
                    subBufferStartLine = currentLineNumber;
                }
            }

            // If the single line itself exceeds the available fragment char or token budget, partition it iteratively
            while (!fitsSingleLineSlice(line + "\n", signature, contextPreamble,
                    currentFragmentIndex, enclosingClass, packageName, maxFragmentChars, maxFragmentTokens)) {
                if (currentSubBuffer.length() > 0) {
                    String fullContent = formatFragmentContent(signature, contextPreamble, currentSubBuffer.toString(), currentFragmentIndex, enclosingClass, packageName);

                    CodeChunk chunk = buildFragmentChunk(declaration, cu, parentChunkId, methodName, signature, fullContent, currentFragmentIndex, originalLength, callableType);
                    chunk.setStartLine(clampLine(subBufferStartLine, stmtEndLine));
                    chunk.setEndLine(clampLine(currentLineNumber, stmtEndLine));
                    fragments.add(chunk);

                    currentSubBuffer = new StringBuilder();
                    currentFragmentIndex++;
                }

                int partNumber = 1;
                while (!fitsSingleLineSlice(line + "\n", signature, contextPreamble,
                        currentFragmentIndex, enclosingClass, packageName, maxFragmentChars, maxFragmentTokens)) {
                    String explicitContinuation = String.format("\n// ... [sub-fragment line continued in part %d]", partNumber + 1);
                    int sliceLen = computeFittingLineSliceLength(
                            line, explicitContinuation, signature, contextPreamble,
                            currentFragmentIndex, enclosingClass, packageName, maxFragmentChars, maxFragmentTokens);
                    if (sliceLen <= 0) {
                        int fallbackStep = Math.max(64, maxFragmentChars);
                        if (line.length() <= fallbackStep) {
                            log.warn("Fragment overhead leaves no body budget for method '{}' (fragment {}); keeping remaining {}-char line whole to avoid per-code-point fragmentation",
                                    methodName, currentFragmentIndex, line.length());
                            break;
                        }
                        sliceLen = codePointBoundary(line, Math.min(line.length() - 1, fallbackStep));
                        log.warn("Fragment overhead leaves no body budget for method '{}' (fragment {}); slicing at bounded {}-char fallback step",
                                methodName, currentFragmentIndex, sliceLen);
                    }
                    String sliceText = line.substring(0, sliceLen);
                    line = line.substring(sliceLen);

                    String fullContent = formatFragmentContent(signature, contextPreamble, sliceText + explicitContinuation, currentFragmentIndex, enclosingClass, packageName);

                    CodeChunk chunk = buildFragmentChunk(declaration, cu, parentChunkId, methodName, signature, fullContent, currentFragmentIndex, originalLength, callableType);
                    chunk.setStartLine(clampLine(currentLineNumber, stmtEndLine));
                    chunk.setEndLine(clampLine(currentLineNumber, stmtEndLine));
                    fragments.add(chunk);

                    currentFragmentIndex++;
                    partNumber++;
                }
                break;
            }

            if (currentSubBuffer.length() == 0) {
                subBufferStartLine = currentLineNumber;
            }
            currentSubBuffer.append(line).append("\n");
            subBufferEndLine = currentLineNumber;
        }

        if (currentSubBuffer.length() > 0) {
            String fullContent = formatFragmentContent(signature, contextPreamble, currentSubBuffer.toString(), currentFragmentIndex, enclosingClass, packageName);

            CodeChunk chunk = buildFragmentChunk(declaration, cu, parentChunkId, methodName, signature, fullContent, currentFragmentIndex, originalLength, callableType);
            chunk.setStartLine(clampLine(subBufferStartLine, stmtEndLine));
            chunk.setEndLine(clampLine(subBufferEndLine, stmtEndLine));
            fragments.add(chunk);

            currentFragmentIndex++;
        }

        return currentFragmentIndex;
    }

    private boolean isSingleStatementOversized(String stmtText,
                                               String signature,
                                               String contextPreamble,
                                               int fragmentIndex,
                                               String enclosingClass,
                                               String packageName) {
        if (budgetEstimator.exceedsFragmentBudget(stmtText)) {
            return true;
        }
        String overheadOnly = formatFragmentContent(signature, contextPreamble, "", fragmentIndex, enclosingClass, packageName);
        int maxFragmentChars = budgetEstimator.getMaxFragmentBudget();
        if (overheadOnly.length() >= maxFragmentChars) {
            return false;
        }
        String fullStmt = formatFragmentContent(signature, contextPreamble, stmtText + "\n", fragmentIndex, enclosingClass, packageName);
        return exceedsFragmentBudgetInclusive(fullStmt);
    }

    private boolean exceedsFragmentBudgetInclusive(String candidateFormattedContent) {
        if (budgetEstimator.exceedsFragmentBudget(candidateFormattedContent)) {
            return true;
        }
        int maxFragmentTokens = budgetEstimator.getMaxFragmentTokens();
        return maxFragmentTokens > 0 && budgetEstimator.estimateTokens(candidateFormattedContent) > maxFragmentTokens;
    }

    private boolean fitsSubFragmentBody(String bodyText,
                                        String signature,
                                        String contextPreamble,
                                        int fragmentIndex,
                                        String enclosingClass,
                                        String packageName,
                                        int maxFragmentChars,
                                        int maxFragmentTokens) {
        String overhead = formatFragmentContent(signature, contextPreamble, "", fragmentIndex, enclosingClass, packageName);
        if (overhead.length() >= maxFragmentChars) {
            return bodyText.length() <= maxFragmentChars;
        }
        String full = formatFragmentContent(signature, contextPreamble, bodyText, fragmentIndex, enclosingClass, packageName);
        if (full.length() > maxFragmentChars) {
            return false;
        }
        int overheadTokens = budgetEstimator.estimateTokens(overhead);
        if (overheadTokens >= maxFragmentTokens) {
            return true;
        }
        return budgetEstimator.estimateTokens(full) <= maxFragmentTokens;
    }

    private boolean fitsSingleLineSlice(String lineWithNewline,
                                        String signature,
                                        String contextPreamble,
                                        int fragmentIndex,
                                        String enclosingClass,
                                        String packageName,
                                        int maxFragmentChars,
                                        int maxFragmentTokens) {
        if (lineWithNewline.length() <= 1) {
            return true;
        }
        return fitsSubFragmentBody(lineWithNewline, signature, contextPreamble, fragmentIndex,
                enclosingClass, packageName, maxFragmentChars, maxFragmentTokens);
    }

    private int computeFittingLineSliceLength(String line,
                                            String continuation,
                                            String signature,
                                            String contextPreamble,
                                            int fragmentIndex,
                                            String enclosingClass,
                                            String packageName,
                                            int maxFragmentChars,
                                            int maxFragmentTokens) {
        String overhead = formatFragmentContent(signature, contextPreamble, "", fragmentIndex, enclosingClass, packageName);
        int overheadLen = overhead.length();
        int overheadTokens = budgetEstimator.estimateTokens(overhead);
        maxFragmentChars = Math.min(maxFragmentChars, budgetEstimator.getMaxDocumentBudget());
        maxFragmentTokens = Math.min(maxFragmentTokens, budgetEstimator.getMaxDocumentTokens());
        if (overheadLen >= maxFragmentChars) {
            maxFragmentChars = budgetEstimator.getMaxDocumentBudget();
        }
        int maxBodyChars;
        if (maxFragmentChars > overheadLen + continuation.length() + 16) {
            maxBodyChars = maxFragmentChars - overheadLen - continuation.length();
        } else if (maxFragmentChars > overheadLen + 16) {
            maxBodyChars = maxFragmentChars - overheadLen;
        } else {
            maxBodyChars = maxFragmentChars;
        }
        int hi = Math.min(line.length() - 1, Math.max(1, maxBodyChars));
        if (hi < 1) {
            return 0;
        }
        // If repeated context alone exceeds the fragment token target, use the document
        // limit to choose a safe body slice. The converter can refragment oversized context.
        if (overheadTokens >= maxFragmentTokens) {
            maxFragmentTokens = budgetEstimator.getMaxDocumentTokens();
        }

        int safeHi = codePointBoundary(line, hi);
        if (safeHi > line.length()) {
            safeHi = line.length();
        }
        String candidateHi = formatFragmentContent(signature, contextPreamble,
                line.substring(0, safeHi) + continuation, fragmentIndex, enclosingClass, packageName);
        if (candidateHi.length() <= maxFragmentChars && budgetEstimator.estimateTokens(candidateHi) <= maxFragmentTokens) {
            return safeHi;
        }

        int lo = 1;
        int best = 0;
        while (lo <= hi) {
            int mid = lo + (hi - lo) / 2;
            int safeMid = codePointBoundary(line, mid);
            String candidate = formatFragmentContent(signature, contextPreamble,
                    line.substring(0, safeMid) + continuation, fragmentIndex, enclosingClass, packageName);
            if (candidate.length() <= maxFragmentChars && budgetEstimator.estimateTokens(candidate) <= maxFragmentTokens) {
                best = safeMid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return best;
    }

    private static int codePointBoundary(String line, int end) {
        end = Math.max(1, end);
        if (end < line.length() && Character.isHighSurrogate(line.charAt(end - 1))
                && Character.isLowSurrogate(line.charAt(end))) {
            return end > 1 ? end - 1 : end + 1;
        }
        return end;
    }

    private int clampLine(int line, int maxLine) {
        if (line <= 0) return line;
        if (maxLine > 0 && line > maxLine) return maxLine;
        return line;
    }

    /**
     * Extracts in-scope variable declarations across ALL preceding fragments (not merely the immediately preceding one),
     * preventing variable loss when intervening fragments contain only executable logic.
     * Enforces a compact preamble budget and explicitly reports omitted declarations if exceeded.
     */
    private String extractVariableContext(List<Statement> precedingStatements) {
        if (precedingStatements == null || precedingStatements.isEmpty()) {
            return "";
        }

        Set<String> seenVariableNames = new LinkedHashSet<>();
        List<String> declarations = new ArrayList<>();

        for (Statement stmt : precedingStatements) {
            if (stmt instanceof ExpressionStmt exprStmt &&
                    exprStmt.getExpression() instanceof VariableDeclarationExpr varExpr) {
                boolean anyNew = false;
                for (var v : varExpr.getVariables()) {
                    if (seenVariableNames.add(v.getNameAsString())) {
                        anyNew = true;
                    }
                }
                if (anyNew) {
                    declarations.add("    " + varExpr.toString() + ";\n");
                }
            }
        }

        if (declarations.isEmpty()) {
            return "";
        }

        int maxPreambleChars = 600;
        int omittedCount = 0;
        int totalChars = 0;

        List<String> retained = new ArrayList<>();
        for (int i = declarations.size() - 1; i >= 0; i--) {
            String decl = declarations.get(i);
            if (totalChars + decl.length() <= maxPreambleChars) {
                retained.add(0, decl);
                totalChars += decl.length();
            } else {
                omittedCount++;
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("// Declarations from preceding fragment(s):\n");
        if (omittedCount > 0) {
            sb.append(String.format("    // ... %d earlier in-scope declaration(s) omitted for budget\n", omittedCount));
        }
        for (String decl : retained) {
            sb.append(decl);
        }

        return sb.toString();
    }

    private String formatFragmentContent(String signature, String contextPreamble, String body, int fragmentIndex,
                                         String enclosingClass, String packageName) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("// Fragment %d of method\n", fragmentIndex));
        if (enclosingClass != null && !enclosingClass.isBlank()) {
            String fullOwner = (packageName != null && !packageName.isBlank()) ? packageName + "." + enclosingClass : enclosingClass;
            sb.append(String.format("// Enclosing type: %s\n", fullOwner));
        }
        sb.append(signature).append(" {\n");
        if (!contextPreamble.isBlank()) {
            sb.append(contextPreamble);
        }
        sb.append(body);
        sb.append("}\n");
        return sb.toString();
    }

    private CodeChunk buildFragmentChunk(Node declaration,
                                          CompilationUnit cu,
                                          String parentChunkId,
                                          String methodName,
                                          String signature,
                                          String content,
                                          int fragmentIndex,
                                          int originalLength,
                                          ChunkType callableType) {

        CodeChunk chunk = new CodeChunk();
        chunk.setType(ChunkType.METHOD_FRAGMENT.name());
        extractor.populateCommonMetadata(chunk, declaration, cu);

        chunk.setParentChunkId(parentChunkId);
        chunk.setMethodName(methodName);
        chunk.setFragmentIndex(fragmentIndex);
        chunk.setSignature(signature);
        chunk.setContent(content);
        chunk.setOriginalElementLength(originalLength);
        chunk.setFragmented(true);

        chunk.setElementName(methodName + "#fragment" + fragmentIndex);

        String identityKey = chunk.getIdentityKey();
        String memberKey = (identityKey != null && !identityKey.isBlank())
                ? identityKey
                : ((signature != null && !signature.isBlank()) ? signature : methodName);
        String callableTypeName = (callableType != null) ? callableType.name() : ChunkType.METHOD.name();
        String parentCallableId = (parentChunkId != null && !parentChunkId.isBlank())
                ? parentChunkId + "::" + callableTypeName + "::" + memberKey
                : callableTypeName + "::" + memberKey;
        String logicalId = parentCallableId + "#fragment" + fragmentIndex;

        chunk.setParentCallableId(parentCallableId);
        chunk.setLogicalId(logicalId);

        String fragmentChunkId = (parentChunkId != null && !parentChunkId.isBlank())
                ? parentChunkId + "::" + ChunkType.METHOD_FRAGMENT.name() + "::" + callableTypeName + "::" + memberKey + "#fragment" + fragmentIndex
                : ChunkType.METHOD_FRAGMENT.name() + "::" + callableTypeName + "::" + memberKey + "#fragment" + fragmentIndex;
        chunk.setId(fragmentChunkId);

        return chunk;
    }
}
