package com.shravan.jcode_intelligence.parser;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedConstructorDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.shravan.jcode_intelligence.model.ChunkType;
import com.shravan.jcode_intelligence.model.calls.CallKind;
import com.shravan.jcode_intelligence.model.calls.CallSiteRecord;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Extracts call sites, method references, type-hierarchy edges, and Spring/DI usages
 * from Java ASTs during repository ingestion using JavaParser and {@link JavaSymbolSolver}.
 *
 * <p>Declarations, comments, and arbitrary string literals are never indexed as call sites.
 * Invocations inside lambdas and anonymous classes are attributed to their enclosing callable.
 */
@Component
public class CallSiteExtractor {

    private static final Logger log = LoggerFactory.getLogger(CallSiteExtractor.class);
    private static final TypeInfo EMPTY_TYPE_INFO = new TypeInfo(null, null);
    private static final Set<String> SPRING_STEREOTYPE_ANNOTATIONS = Set.of(
            "Component", "Service", "Controller", "RestController", "Repository", "Configuration"
    );
    private static final int MAX_SNIPPET_LENGTH = 240;

    private final MetadataExtractor metadataExtractor;

    public CallSiteExtractor() {
        this(new MetadataExtractor());
    }

    public CallSiteExtractor(MetadataExtractor metadataExtractor) {
        this.metadataExtractor = metadataExtractor != null ? metadataExtractor : new MetadataExtractor();
    }

    /**
     * Per-indexing-run extraction context holding the shared {@link JavaParser} and {@link TypeSolver}.
     */
    public static final class ExtractionContext {
        private final Path projectRoot;
        private final JavaParser javaParser;
        private final TypeSolver typeSolver;
        private final String repositoryId;
        private final String generationId;
        private final String revision;

        private ExtractionContext(Path projectRoot,
                                  JavaParser javaParser,
                                  TypeSolver typeSolver,
                                  String repositoryId,
                                  String generationId,
                                  String revision) {
            this.projectRoot = projectRoot;
            this.javaParser = javaParser;
            this.typeSolver = typeSolver;
            this.repositoryId = repositoryId;
            this.generationId = generationId;
            this.revision = revision;
        }
    }

    /**
     * Creates an {@link ExtractionContext} configured with {@link JavaParserTypeSolver}s inferred
     * from the project's source files plus {@link ReflectionTypeSolver} for JDK and classpath types.
     */
    public ExtractionContext createContext(Path projectRoot,
                                           List<Path> eligibleFiles,
                                           String repositoryId,
                                           String generationId,
                                           String revision) {
        Set<Path> sourceRoots = TypeSolverSupport.inferSourceRoots(projectRoot, eligibleFiles);
        return createContextFromSourceRoots(projectRoot, sourceRoots, repositoryId, generationId, revision);
    }

    private ExtractionContext createContextFromSourceRoots(Path projectRoot,
                                                           Set<Path> sourceRoots,
                                                           String repositoryId,
                                                           String generationId,
                                                           String revision) {
        TypeSolver solver = TypeSolverSupport.createTypeSolver(sourceRoots);
        return createContextWithSolver(projectRoot, solver, repositoryId, generationId, revision);
    }

    public ExtractionContext createContextWithParser(Path projectRoot,
                                                     TypeSolver solver,
                                                     JavaParser javaParser,
                                                     String repositoryId,
                                                     String generationId,
                                                     String revision) {
        JavaParser resolvedParser = javaParser != null ? javaParser : TypeSolverSupport.createJavaParser(solver);
        return new ExtractionContext(
                projectRoot,
                resolvedParser,
                solver,
                repositoryId,
                generationId,
                revision);
    }

    ExtractionContext createContextWithSolver(Path projectRoot,
                                              TypeSolver solver,
                                              String repositoryId,
                                              String generationId,
                                              String revision) {
        return createContextWithParser(projectRoot, solver, null, repositoryId, generationId, revision);
    }

    /**
     * Extracts all call-site, hierarchy, and Spring-usage records across the given files.
     */
    public List<CallSiteRecord> extractAll(Path projectRoot,
                                           List<Path> eligibleFiles,
                                           String repositoryId,
                                           String generationId,
                                           String revision) {
        if (eligibleFiles == null || eligibleFiles.isEmpty()) {
            return List.of();
        }
        Set<Path> sourceRoots = TypeSolverSupport.inferSourceRoots(projectRoot, eligibleFiles);
        List<List<CallSiteRecord>> perFileRecords = TypeSolverSupport.mapFilesWithPerWorkerContext(
                "call-site-extraction",
                repositoryId,
                eligibleFiles,
                TypeSolverSupport.DEFAULT_MAX_WORKERS,
                () -> createContextFromSourceRoots(projectRoot, sourceRoots, repositoryId, generationId, revision),
                this::extractFromFile);
        List<CallSiteRecord> records = new ArrayList<>();
        for (List<CallSiteRecord> fileRecords : perFileRecords) {
            if (fileRecords != null && !fileRecords.isEmpty()) {
                records.addAll(fileRecords);
            }
        }
        return records;
    }

    /**
     * Extracts call-site, hierarchy, and Spring-usage records from a single Java file.
     */
    public List<CallSiteRecord> extractFromFile(ExtractionContext ctx, Path file) {
        if (ctx == null || file == null) {
            return List.of();
        }
        CompilationUnit cu;
        try {
            if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
                throw new UncheckedIOException(
                        new IOException("Java source file is missing or unreadable: " + file));
            }
            ParseResult<CompilationUnit> result = ctx.javaParser.parse(file);
            if (!result.isSuccessful() || result.getResult().isEmpty()) {
                for (com.github.javaparser.Problem problem : result.getProblems()) {
                    if (problem.getCause().map(IOException.class::isInstance).orElse(false)) {
                        throw new UncheckedIOException(new IOException(
                                "Failed to read Java source file for call-site extraction: " + file,
                                problem.getCause().get()));
                    }
                }
                log.debug("Skipping call-site extraction for unparseable file {}: {}", file, result.getProblems());
                return List.of();
            }
            cu = result.getResult().get();
        } catch (IOException e) {
            log.warn("Call-site extraction failed reading {}: {}", file, e.getMessage());
            throw new UncheckedIOException("Failed to read Java source file for call-site extraction: " + file, e);
        } catch (UncheckedIOException e) {
            log.warn("Call-site extraction failed reading {}: {}", file, e.getMessage());
            throw e;
        } catch (StackOverflowError e) {
            log.warn("StackOverflowError during call-site symbol resolution in {}: {}", file, e.getMessage());
            throw new IllegalStateException(
                    "Call-site extraction failed due to stack overflow for " + file, e);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (LinkageError le) {
            log.warn("LinkageError during call-site symbol resolution in {}; returning empty call sites: {}",
                    file, le.toString());
            return List.of();
        } catch (Exception e) {
            log.warn("Call-site extraction failed for {}: {}", file, e.getMessage());
            throw new IllegalStateException("Call-site extraction failed for " + file + ": " + e.getMessage(), e);
        }
        return extractFromCompilationUnit(ctx, file, cu);
    }

    /**
     * Extracts call-site, hierarchy, and Spring-usage records directly from a pre-parsed
     * {@link CompilationUnit} (read-only AST traversal) so Stage 2 single-parse workers do not
     * parse any source file twice.
     */
    public List<CallSiteRecord> extractFromCompilationUnit(ExtractionContext ctx, Path file, CompilationUnit cu) {
        if (ctx == null || file == null || cu == null) {
            return List.of();
        }
        List<CallSiteRecord> records = new ArrayList<>();
        try {
            String relPath = relativizePath(file, ctx.projectRoot, cu);
            String packageName = metadataExtractor.getPackageName(cu);

            for (TypeDeclaration<?> type : cu.findAll(TypeDeclaration.class)) {
                if (isLocalOrAnonymous(type)) {
                    continue;
                }
                extractTypeHierarchy(ctx, cu, type, relPath, packageName, records);
                extractSpringUsagesForType(ctx, cu, type, relPath, packageName, records);
            }

            for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
                extractMethodCall(ctx, cu, call, relPath, packageName, records);
            }
            for (ObjectCreationExpr creation : cu.findAll(ObjectCreationExpr.class)) {
                extractObjectCreation(ctx, cu, creation, relPath, packageName, records);
            }
            for (ExplicitConstructorInvocationStmt explicitCtor : cu.findAll(ExplicitConstructorInvocationStmt.class)) {
                extractExplicitConstructorInvocation(ctx, cu, explicitCtor, relPath, packageName, records);
            }
            for (MethodReferenceExpr methodRef : cu.findAll(MethodReferenceExpr.class)) {
                extractMethodReference(ctx, cu, methodRef, relPath, packageName, records);
            }

            return records;
        } catch (StackOverflowError e) {
            log.warn("StackOverflowError during call-site symbol resolution in {} after collecting {} record(s)",
                    file, records.size());
            throw new IllegalStateException(
                    "Call-site extraction failed due to stack overflow for " + file
                            + " after collecting " + records.size() + " record(s)",
                    e);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (LinkageError le) {
            log.warn("LinkageError during call-site symbol resolution in {} after collecting {} record(s); returning partial call sites: {}",
                    file, records.size(), le.toString());
            return records;
        } catch (Exception e) {
            log.warn("Call-site extraction failed for {}: {}", file, e.getMessage());
            throw new IllegalStateException("Call-site extraction failed for " + file + ": " + e.getMessage(), e);
        }
    }

    // ── Call Extraction ───────────────────────────────────────

    private void extractMethodCall(ExtractionContext ctx,
                                   CompilationUnit cu,
                                   MethodCallExpr call,
                                   String filePath,
                                   String packageName,
                                   List<CallSiteRecord> out) {
        EnclosingCaller caller = resolveEnclosingCaller(cu, call, filePath, packageName);
        if (caller == null) {
            return;
        }

        int line = call.getBegin().map(p -> p.line).orElse(-1);
        boolean inLambda = call.findAncestor(LambdaExpr.class).isPresent();
        String snippet = buildSnippet(call);
        Expression scope = call.getScope().orElse(null);
        String receiverExpr = scope != null ? scope.toString() : null;
        boolean cheapScope = scope == null || isCheapScopeExpression(scope);
        TypeInfo receiverType = (scope == null)
                ? EMPTY_TYPE_INFO
                : (cheapScope ? resolveScopeType(scope) : EMPTY_TYPE_INFO);

        try {
            ResolvedMethodDeclaration resolved = call.resolve();
            String ownerFqn = safeQualifiedTypeName(resolved.declaringType());
            String ownerSimple = simpleTypeName(ownerFqn);
            if (!cheapScope) {
                receiverType = resolveScopeType(scope);
            }
            boolean isInterface = isInterfaceOrAbstractOwner(resolved);

            List<String> paramSimple = new ArrayList<>();
            List<String> paramFqn = new ArrayList<>();
            for (int i = 0; i < resolved.getNumberOfParams(); i++) {
                String pFqn = safeDescribeType(resolved.getParam(i).getType());
                paramFqn.add(pFqn);
                paramSimple.add(simplifyTypeName(pFqn));
            }
            String signature = resolved.getName() + "(" + String.join(", ", paramSimple) + ")";
            boolean recursive = isRecursiveMethodCall(caller, ownerFqn, resolved.getName(), paramSimple.size());

            CallKind kind = isInterface ? CallKind.INTERFACE_CALL : CallKind.METHOD_CALL;
            String note = isInterface
                    ? "Interface dispatch target " + ownerSimple + "." + resolved.getName()
                    : null;

            out.add(new CallSiteRecord(
                    CallSiteRecord.ENTRY_CALL_SITE,
                    kind,
                    ctx.repositoryId,
                    ctx.generationId,
                    ctx.revision,
                    filePath,
                    line,
                    caller.startLine,
                    caller.endLine,
                    packageName,
                    caller.className,
                    caller.methodName,
                    caller.signature,
                    caller.chunkId,
                    inLambda,
                    recursive,
                    snippet,
                    resolved.getName(),
                    ownerFqn,
                    ownerSimple,
                    signature,
                    List.copyOf(paramSimple),
                    List.copyOf(paramFqn),
                    call.getArguments().size(),
                    isInterface,
                    true,
                    note,
                    receiverExpr,
                    receiverType.simple,
                    receiverType.fqn,
                    null,
                    null,
                    false,
                    List.of(),
                    List.of()
            ));
        } catch (Exception | StackOverflowError | LinkageError ex) {
            if (ex instanceof LinkageError) {
                log.warn("LinkageError resolving method call '{}' in {}:{}; downgrading to UNRESOLVED_CALL: {}",
                        call.getNameAsString(), filePath, line, ex.toString());
            }
            if (!cheapScope) {
                receiverType = resolveScopeType(scope);
            }
            String note = "Unresolved invocation: " + sanitizeError(ex.getMessage());
            out.add(new CallSiteRecord(
                    CallSiteRecord.ENTRY_CALL_SITE,
                    CallKind.UNRESOLVED_CALL,
                    ctx.repositoryId,
                    ctx.generationId,
                    ctx.revision,
                    filePath,
                    line,
                    caller.startLine,
                    caller.endLine,
                    packageName,
                    caller.className,
                    caller.methodName,
                    caller.signature,
                    caller.chunkId,
                    inLambda,
                    false,
                    snippet,
                    call.getNameAsString(),
                    receiverType.fqn,
                    receiverType.simple,
                    null,
                    List.of(),
                    List.of(),
                    call.getArguments().size(),
                    false,
                    false,
                    note,
                    receiverExpr,
                    receiverType.simple,
                    receiverType.fqn,
                    null,
                    null,
                    false,
                    List.of(),
                    List.of()
            ));
        }
    }

    private static boolean isCheapScopeExpression(Expression scope) {
        while (scope instanceof EnclosedExpr enclosed) {
            scope = enclosed.getInner();
        }
        return scope instanceof NameExpr
                || scope instanceof ThisExpr
                || scope instanceof SuperExpr
                || scope instanceof FieldAccessExpr
                || scope instanceof ArrayAccessExpr
                || scope instanceof CastExpr
                || scope instanceof ObjectCreationExpr;
    }

    private void extractObjectCreation(ExtractionContext ctx,
                                       CompilationUnit cu,
                                       ObjectCreationExpr creation,
                                       String filePath,
                                       String packageName,
                                       List<CallSiteRecord> out) {
        EnclosingCaller caller = resolveEnclosingCaller(cu, creation, filePath, packageName);
        if (caller == null) {
            return;
        }
        int line = creation.getBegin().map(p -> p.line).orElse(-1);
        boolean inLambda = creation.findAncestor(LambdaExpr.class).isPresent();
        String snippet = buildSnippet(creation);
        String declaredSimple = creation.getType().getNameAsString();

        try {
            ResolvedConstructorDeclaration resolved = creation.resolve();
            String ownerFqn = safeQualifiedTypeName(resolved.declaringType());
            String ownerSimple = simpleTypeName(ownerFqn);

            List<String> paramSimple = new ArrayList<>();
            List<String> paramFqn = new ArrayList<>();
            for (int i = 0; i < resolved.getNumberOfParams(); i++) {
                String pFqn = safeDescribeType(resolved.getParam(i).getType());
                paramFqn.add(pFqn);
                paramSimple.add(simplifyTypeName(pFqn));
            }
            String signature = ownerSimple + "(" + String.join(", ", paramSimple) + ")";

            out.add(new CallSiteRecord(
                    CallSiteRecord.ENTRY_CALL_SITE,
                    CallKind.CONSTRUCTOR_CALL,
                    ctx.repositoryId,
                    ctx.generationId,
                    ctx.revision,
                    filePath,
                    line,
                    caller.startLine,
                    caller.endLine,
                    packageName,
                    caller.className,
                    caller.methodName,
                    caller.signature,
                    caller.chunkId,
                    inLambda,
                    false,
                    snippet,
                    ownerSimple,
                    ownerFqn,
                    ownerSimple,
                    signature,
                    List.copyOf(paramSimple),
                    List.copyOf(paramFqn),
                    creation.getArguments().size(),
                    false,
                    true,
                    null,
                    null,
                    ownerSimple,
                    ownerFqn,
                    null,
                    null,
                    false,
                    List.of(),
                    List.of()
            ));
        } catch (Exception | StackOverflowError | LinkageError ex) {
            if (ex instanceof LinkageError) {
                log.warn("LinkageError resolving constructor call '{}' in {}:{}; downgrading to UNRESOLVED_CALL: {}",
                        declaredSimple, filePath, line, ex.toString());
            }
            TypeInfo typeFallback = resolveTypeNode(creation.getType());
            String ownerSimple = typeFallback.simple != null ? typeFallback.simple : declaredSimple;
            out.add(new CallSiteRecord(
                    CallSiteRecord.ENTRY_CALL_SITE,
                    CallKind.UNRESOLVED_CALL,
                    ctx.repositoryId,
                    ctx.generationId,
                    ctx.revision,
                    filePath,
                    line,
                    caller.startLine,
                    caller.endLine,
                    packageName,
                    caller.className,
                    caller.methodName,
                    caller.signature,
                    caller.chunkId,
                    inLambda,
                    false,
                    snippet,
                    ownerSimple,
                    typeFallback.fqn,
                    ownerSimple,
                    null,
                    List.of(),
                    List.of(),
                    creation.getArguments().size(),
                    false,
                    false,
                    "Unresolved constructor invocation: " + sanitizeError(ex.getMessage()),
                    null,
                    ownerSimple,
                    typeFallback.fqn,
                    null,
                    null,
                    false,
                    List.of(),
                    List.of()
            ));
        }
    }

    private void extractExplicitConstructorInvocation(ExtractionContext ctx,
                                                    CompilationUnit cu,
                                                    ExplicitConstructorInvocationStmt stmt,
                                                    String filePath,
                                                    String packageName,
                                                    List<CallSiteRecord> out) {
        EnclosingCaller caller = resolveEnclosingCaller(cu, stmt, filePath, packageName);
        if (caller == null) {
            return;
        }
        int line = stmt.getBegin().map(p -> p.line).orElse(-1);
        String snippet = buildSnippet(stmt);
        try {
            ResolvedConstructorDeclaration resolved = stmt.resolve();
            String ownerFqn = safeQualifiedTypeName(resolved.declaringType());
            String ownerSimple = simpleTypeName(ownerFqn);
            List<String> paramSimple = new ArrayList<>();
            List<String> paramFqn = new ArrayList<>();
            for (int i = 0; i < resolved.getNumberOfParams(); i++) {
                String pFqn = safeDescribeType(resolved.getParam(i).getType());
                paramFqn.add(pFqn);
                paramSimple.add(simplifyTypeName(pFqn));
            }
            out.add(new CallSiteRecord(
                    CallSiteRecord.ENTRY_CALL_SITE,
                    CallKind.CONSTRUCTOR_CALL,
                    ctx.repositoryId,
                    ctx.generationId,
                    ctx.revision,
                    filePath,
                    line,
                    caller.startLine,
                    caller.endLine,
                    packageName,
                    caller.className,
                    caller.methodName,
                    caller.signature,
                    caller.chunkId,
                    false,
                    stmt.isThis(),
                    snippet,
                    ownerSimple,
                    ownerFqn,
                    ownerSimple,
                    ownerSimple + "(" + String.join(", ", paramSimple) + ")",
                    List.copyOf(paramSimple),
                    List.copyOf(paramFqn),
                    stmt.getArguments().size(),
                    false,
                    true,
                    null,
                    stmt.isThis() ? "this" : "super",
                    ownerSimple,
                    ownerFqn,
                    null,
                    null,
                    false,
                    List.of(),
                    List.of()
            ));
        } catch (Exception | LinkageError ex) {
            if (ex instanceof LinkageError) {
                log.warn("LinkageError resolving explicit constructor call in {}:{}: {}",
                        filePath, line, ex.toString());
            }
            // Unresolved this()/super() is only emitted if a constructor name is meaningful; omit noisy super() errors
        }
    }

    private void extractMethodReference(ExtractionContext ctx,
                                        CompilationUnit cu,
                                        MethodReferenceExpr ref,
                                        String filePath,
                                        String packageName,
                                        List<CallSiteRecord> out) {
        EnclosingCaller caller = resolveEnclosingCaller(cu, ref, filePath, packageName);
        if (caller == null) {
            return;
        }
        int line = ref.getBegin().map(p -> p.line).orElse(-1);
        boolean inLambda = ref.findAncestor(LambdaExpr.class).isPresent();
        String snippet = buildSnippet(ref);
        String rawMember = ref.getIdentifier();
        boolean isCtorRef = "new".equals(rawMember);
        String scopeExpr = ref.getScope() != null ? ref.getScope().toString() : null;
        TypeInfo scopeType = resolveMethodRefScopeType(ref.getScope());

        if (isCtorRef) {
            boolean resolvedOk = scopeType.fqn != null;
            String ownerSimple = scopeType.simple != null ? scopeType.simple : scopeExpr;
            out.add(new CallSiteRecord(
                    CallSiteRecord.ENTRY_CALL_SITE,
                    resolvedOk ? CallKind.METHOD_REFERENCE : CallKind.UNRESOLVED_METHOD_REFERENCE,
                    ctx.repositoryId,
                    ctx.generationId,
                    ctx.revision,
                    filePath,
                    line,
                    caller.startLine,
                    caller.endLine,
                    packageName,
                    caller.className,
                    caller.methodName,
                    caller.signature,
                    caller.chunkId,
                    inLambda,
                    false,
                    snippet,
                    "<init>",
                    scopeType.fqn,
                    ownerSimple,
                    ownerSimple != null ? ownerSimple + "::new" : "::new",
                    List.of(),
                    List.of(),
                    -1,
                    false,
                    resolvedOk,
                    resolvedOk ? "Constructor reference" : "Unresolved constructor reference",
                    scopeExpr,
                    ownerSimple,
                    scopeType.fqn,
                    null,
                    null,
                    false,
                    List.of(),
                    List.of()
            ));
            return;
        }

        try {
            ResolvedMethodDeclaration resolved = ref.resolve();
            String ownerFqn = safeQualifiedTypeName(resolved.declaringType());
            String ownerSimple = simpleTypeName(ownerFqn);
            boolean isInterface = isInterfaceOrAbstractOwner(resolved);
            List<String> paramSimple = new ArrayList<>();
            List<String> paramFqn = new ArrayList<>();
            for (int i = 0; i < resolved.getNumberOfParams(); i++) {
                String pFqn = safeDescribeType(resolved.getParam(i).getType());
                paramFqn.add(pFqn);
                paramSimple.add(simplifyTypeName(pFqn));
            }
            out.add(new CallSiteRecord(
                    CallSiteRecord.ENTRY_CALL_SITE,
                    CallKind.METHOD_REFERENCE,
                    ctx.repositoryId,
                    ctx.generationId,
                    ctx.revision,
                    filePath,
                    line,
                    caller.startLine,
                    caller.endLine,
                    packageName,
                    caller.className,
                    caller.methodName,
                    caller.signature,
                    caller.chunkId,
                    inLambda,
                    isRecursiveMethodCall(caller, ownerFqn, resolved.getName(), paramSimple.size()),
                    snippet,
                    resolved.getName(),
                    ownerFqn,
                    ownerSimple,
                    resolved.getName() + "(" + String.join(", ", paramSimple) + ")",
                    List.copyOf(paramSimple),
                    List.copyOf(paramFqn),
                    paramSimple.size(),
                    isInterface,
                    true,
                    "Method reference",
                    scopeExpr,
                    scopeType.simple,
                    scopeType.fqn,
                    null,
                    null,
                    false,
                    List.of(),
                    List.of()
            ));
        } catch (Exception | StackOverflowError | LinkageError ex) {
            if (ex instanceof LinkageError) {
                log.warn("LinkageError resolving method reference '{}::{}' in {}:{}; falling back / downgrading to UNRESOLVED_METHOD_REFERENCE: {}",
                        scopeExpr, rawMember, filePath, line, ex.toString());
            }
            CallSiteRecord fallbackResolved = tryFallbackResolveMethodReference(
                    ctx, ref, caller, filePath, line, packageName, inLambda, snippet, rawMember, scopeExpr, scopeType);
            if (fallbackResolved != null) {
                out.add(fallbackResolved);
                return;
            }
            out.add(new CallSiteRecord(
                    CallSiteRecord.ENTRY_CALL_SITE,
                    CallKind.UNRESOLVED_METHOD_REFERENCE,
                    ctx.repositoryId,
                    ctx.generationId,
                    ctx.revision,
                    filePath,
                    line,
                    caller.startLine,
                    caller.endLine,
                    packageName,
                    caller.className,
                    caller.methodName,
                    caller.signature,
                    caller.chunkId,
                    inLambda,
                    false,
                    snippet,
                    rawMember,
                    scopeType.fqn,
                    scopeType.simple,
                    null,
                    List.of(),
                    List.of(),
                    -1,
                    false,
                    false,
                    "Unresolved method reference: " + sanitizeError(ex.getMessage()),
                    scopeExpr,
                    scopeType.simple,
                    scopeType.fqn,
                    null,
                    null,
                    false,
                    List.of(),
                    List.of()
            ));
        }
    }

    private CallSiteRecord tryFallbackResolveMethodReference(ExtractionContext ctx,
                                                             MethodReferenceExpr ref,
                                                             EnclosingCaller caller,
                                                             String filePath,
                                                             int line,
                                                             String packageName,
                                                             boolean inLambda,
                                                             String snippet,
                                                             String rawMember,
                                                             String scopeExpr,
                                                             TypeInfo scopeType) {
        if (ctx.typeSolver == null || scopeType == null || scopeType.fqn == null || scopeType.fqn.isBlank()) {
            return null;
        }
        try {
            var typeRef = ctx.typeSolver.tryToSolveType(scopeType.fqn);
            if (!typeRef.isSolved()) {
                return null;
            }
            ResolvedReferenceTypeDeclaration ownerDecl = typeRef.getCorrespondingDeclaration();
            List<ResolvedMethodDeclaration> matches = ownerDecl.getDeclaredMethods().stream()
                    .filter(m -> rawMember.equals(m.getName()))
                    .toList();
            if (matches.isEmpty()) {
                return null;
            }
            String ownerFqn = safeQualifiedTypeName(ownerDecl);
            String ownerSimple = simpleTypeName(ownerFqn);
            boolean isInterface = ownerDecl.isInterface();

            ResolvedMethodDeclaration selected = null;
            String ambiguityNote = null;
            if (matches.size() == 1) {
                selected = matches.get(0);
            } else {
                DisambiguationResult disambiguated = disambiguateOverloadedMethodRef(ref, matches);
                if (disambiguated.selected != null) {
                    selected = disambiguated.selected;
                } else {
                    ambiguityNote = disambiguated.note != null
                            ? disambiguated.note
                            : "Ambiguous overloaded method reference (" + matches.size() + " overloads for "
                            + ownerSimple + "::" + rawMember + ")";
                }
            }

            if (selected == null) {
                return new CallSiteRecord(
                        CallSiteRecord.ENTRY_CALL_SITE,
                        CallKind.UNRESOLVED_METHOD_REFERENCE,
                        ctx.repositoryId,
                        ctx.generationId,
                        ctx.revision,
                        filePath,
                        line,
                        caller.startLine,
                        caller.endLine,
                        packageName,
                        caller.className,
                        caller.methodName,
                        caller.signature,
                        caller.chunkId,
                        inLambda,
                        false,
                        snippet,
                        rawMember,
                        ownerFqn,
                        ownerSimple,
                        ownerSimple + "::" + rawMember,
                        List.of(),
                        List.of(),
                        -1,
                        isInterface,
                        false,
                        ambiguityNote,
                        scopeExpr,
                        ownerSimple,
                        ownerFqn,
                        null,
                        null,
                        false,
                        List.of(),
                        List.of()
                );
            }

            List<String> paramSimple = new ArrayList<>();
            List<String> paramFqn = new ArrayList<>();
            for (int i = 0; i < selected.getNumberOfParams(); i++) {
                String pFqn = safeDescribeType(selected.getParam(i).getType());
                paramFqn.add(pFqn);
                paramSimple.add(simplifyTypeName(pFqn));
            }
            return new CallSiteRecord(
                    CallSiteRecord.ENTRY_CALL_SITE,
                    CallKind.METHOD_REFERENCE,
                    ctx.repositoryId,
                    ctx.generationId,
                    ctx.revision,
                    filePath,
                    line,
                    caller.startLine,
                    caller.endLine,
                    packageName,
                    caller.className,
                    caller.methodName,
                    caller.signature,
                    caller.chunkId,
                    inLambda,
                    isRecursiveMethodCall(caller, ownerFqn, rawMember, paramSimple.size()),
                    snippet,
                    rawMember,
                    ownerFqn,
                    ownerSimple,
                    rawMember + "(" + String.join(", ", paramSimple) + ")",
                    List.copyOf(paramSimple),
                    List.copyOf(paramFqn),
                    paramSimple.size(),
                    isInterface,
                    true,
                    "Method reference (type-resolved)",
                    scopeExpr,
                    ownerSimple,
                    ownerFqn,
                    null,
                    null,
                    false,
                    List.of(),
                    List.of()
            );
        } catch (Exception | StackOverflowError | LinkageError ignored) {
            return null;
        }
    }

    private record DisambiguationResult(ResolvedMethodDeclaration selected, String note) {}

    private record SamTarget(ResolvedReferenceType declaringType, ResolvedMethodDeclaration method) {}

    private DisambiguationResult disambiguateOverloadedMethodRef(MethodReferenceExpr ref,
                                                                 List<ResolvedMethodDeclaration> overloads) {
        SamTarget sam = resolveFunctionalInterfaceSam(ref);
        if (sam == null) {
            return new DisambiguationResult(null,
                    "Ambiguous overloaded method reference (" + overloads.size()
                            + " overloads): functional-interface target unavailable");
        }
        int samParamCount = sam.method().getNumberOfParams();
        boolean isTypeScope = ref.getScope() instanceof TypeExpr;

        List<ResolvedMethodDeclaration> candidates = new ArrayList<>();
        for (ResolvedMethodDeclaration candidate : overloads) {
            boolean expectsUnboundReceiver = isTypeScope && !candidate.isStatic();
            int expectedSamParams = expectsUnboundReceiver
                    ? candidate.getNumberOfParams() + 1
                    : candidate.getNumberOfParams();
            if (expectedSamParams != samParamCount) {
                continue;
            }
            int samOffset = expectsUnboundReceiver ? 1 : 0;
            boolean compatible = true;
            for (int i = 0; i < candidate.getNumberOfParams(); i++) {
                ResolvedType candParamType = candidate.getParam(i).getType();
                ResolvedType samParamType = resolveSubstitutedSamParamType(sam, i + samOffset);
                if (!isMethodRefParamCompatible(candParamType, samParamType)) {
                    compatible = false;
                    break;
                }
            }
            if (compatible) {
                candidates.add(candidate);
            }
        }
        if (candidates.size() == 1) {
            return new DisambiguationResult(candidates.get(0), null);
        }
        return new DisambiguationResult(null,
                "Ambiguous overloaded method reference (" + overloads.size()
                        + " overloads matched " + candidates.size() + " candidate(s) for functional interface)");
    }

    private ResolvedType resolveSubstitutedSamParamType(SamTarget sam, int paramIndex) {
        ResolvedType rawType = sam.method().getParam(paramIndex).getType();
        if (sam.declaringType() == null || rawType == null) {
            return rawType;
        }
        try {
            return sam.declaringType().typeParametersMap().replaceAll(rawType);
        } catch (Exception | StackOverflowError | LinkageError ignored) {
            return rawType;
        }
    }

    private boolean isMethodRefParamCompatible(ResolvedType candidateParamType, ResolvedType samParamType) {
        if (candidateParamType == null || samParamType == null) {
            return true;
        }
        try {
            if (candidateParamType.isAssignableBy(samParamType)) {
                return true;
            }
            // Keep Object exemption strictly for java.lang.Object receiving any non-void value (e.g. primitive boxing)
            return isJavaLangObject(candidateParamType) && !samParamType.isVoid();
        } catch (Exception | StackOverflowError | LinkageError ignored) {
            String candFqn = safeDescribeType(candidateParamType);
            String samFqn = safeDescribeType(samParamType);
            if ("java.lang.Object".equals(candFqn) && !"void".equals(samFqn)) {
                return true;
            }
            String candSimple = simplifyTypeName(candFqn);
            String samSimple = simplifyTypeName(samFqn);
            return candSimple != null && candSimple.equals(samSimple);
        }
    }

    private static boolean isJavaLangObject(ResolvedType type) {
        return type.isReferenceType()
                && "java.lang.Object".equals(type.asReferenceType().getQualifiedName());
    }

    private SamTarget resolveFunctionalInterfaceSam(MethodReferenceExpr ref) {
        try {
            ResolvedType targetType = ref.calculateResolvedType();
            if (!targetType.isReferenceType()) {
                return null;
            }
            ResolvedReferenceType refType = targetType.asReferenceType();
            ResolvedReferenceTypeDeclaration decl = refType.getTypeDeclaration().orElse(null);
            if (decl == null || !decl.isInterface()) {
                return null;
            }
            List<ResolvedMethodDeclaration> abstractMethods = new ArrayList<>();
            for (ResolvedMethodDeclaration md : refType.getAllMethods()) {
                if (md.isAbstract() && !md.isStatic()) {
                    String qName = safeQualifiedTypeName(md.declaringType());
                    if (!"java.lang.Object".equals(qName)) {
                        abstractMethods.add(md);
                    }
                }
            }
            if (abstractMethods.size() != 1) {
                return null;
            }
            ResolvedMethodDeclaration samMethod = abstractMethods.get(0);
            ResolvedReferenceType declaringRef = findDeclaringInterfaceType(refType, samMethod);
            return new SamTarget(declaringRef, samMethod);
        } catch (Exception | StackOverflowError | LinkageError ignored) {
            return null;
        }
    }

    private ResolvedReferenceType findDeclaringInterfaceType(ResolvedReferenceType refType,
                                                             ResolvedMethodDeclaration samMethod) {
        String samDeclQName = safeQualifiedTypeName(samMethod.declaringType());
        if (samDeclQName != null && samDeclQName.equals(refType.getQualifiedName())) {
            return refType;
        }
        try {
            for (ResolvedReferenceType ancestor : refType.getAllInterfacesAncestors()) {
                if (samDeclQName != null && samDeclQName.equals(ancestor.getQualifiedName())) {
                    return ancestor;
                }
            }
        } catch (Exception | StackOverflowError | LinkageError ignored) {
        }
        return refType;
    }

    // ── Type Hierarchy & Spring Usage Extraction ──────────────

    private void extractTypeHierarchy(ExtractionContext ctx,
                                      CompilationUnit cu,
                                      TypeDeclaration<?> type,
                                      String filePath,
                                      String packageName,
                                      List<CallSiteRecord> out) {
        String typeSimple = type.getNameAsString();
        String typeFqn = buildTypeFqn(type, packageName);
        Set<String> superSimple = new LinkedHashSet<>();
        Set<String> superFqn = new LinkedHashSet<>();

        try {
            ResolvedReferenceTypeDeclaration resolvedType = type.resolve();
            for (ResolvedReferenceType anc : resolvedType.getAllAncestors()) {
                String qName = anc.getQualifiedName();
                if (!"java.lang.Object".equals(qName)) {
                    superFqn.add(qName);
                    superSimple.add(simpleTypeName(qName));
                }
            }
        } catch (Exception | StackOverflowError | LinkageError ex) {
            if (ex instanceof LinkageError) {
                log.warn("LinkageError extracting type hierarchy for '{}' in {}: {}", typeSimple, filePath, ex.toString());
            }
            if (type instanceof ClassOrInterfaceDeclaration cid) {
                for (ClassOrInterfaceType ext : cid.getExtendedTypes()) {
                    TypeInfo ti = resolveTypeNode(ext);
                    if (ti.simple != null) superSimple.add(ti.simple);
                    if (ti.fqn != null) superFqn.add(ti.fqn);
                }
                for (ClassOrInterfaceType impl : cid.getImplementedTypes()) {
                    TypeInfo ti = resolveTypeNode(impl);
                    if (ti.simple != null) superSimple.add(ti.simple);
                    if (ti.fqn != null) superFqn.add(ti.fqn);
                }
            }
        }

        if (superSimple.isEmpty() && superFqn.isEmpty()) {
            return;
        }

        int startLine = metadataExtractor.getStartLine(type);
        int endLine = metadataExtractor.getEndLine(type);
        String chunkId = buildTypeChunkId(type, packageName);

        out.add(new CallSiteRecord(
                CallSiteRecord.ENTRY_TYPE_HIERARCHY,
                CallKind.TYPE_HIERARCHY,
                ctx.repositoryId,
                ctx.generationId,
                ctx.revision,
                filePath,
                startLine,
                startLine,
                endLine,
                packageName,
                typeSimple,
                typeSimple,
                typeSimple,
                chunkId,
                false,
                false,
                typeSimple + " -> " + String.join(", ", superSimple),
                typeSimple,
                typeFqn,
                typeSimple,
                null,
                List.of(),
                List.of(),
                0,
                type instanceof ClassOrInterfaceDeclaration c && c.isInterface(),
                true,
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                List.copyOf(superSimple),
                List.copyOf(superFqn)
        ));
    }

    private void extractSpringUsagesForType(ExtractionContext ctx,
                                            CompilationUnit cu,
                                            TypeDeclaration<?> type,
                                            String filePath,
                                            String packageName,
                                            List<CallSiteRecord> out) {
        String className = type.getNameAsString();
        String typeChunkId = buildTypeChunkId(type, packageName);
        boolean isSpringComponent = hasAnyAnnotation(type, SPRING_STEREOTYPE_ANNOTATIONS);

        // Class-level @Async("beanName")
        extractAsyncAnnotation(ctx, type, className, className, typeChunkId, filePath, packageName,
                metadataExtractor.getStartLine(type), metadataExtractor.getEndLine(type), out);

        // Fields: @Autowired / @Inject / @Resource / @Qualifier or final fields on Spring stereotypes
        for (FieldDeclaration field : type.getFields()) {
            boolean hasDiAnnotation = hasAnyAnnotation(field, Set.of("Autowired", "Inject", "Resource", "Qualifier"));
            boolean isFinalInjected = isSpringComponent && field.isFinal() && !field.isStatic();
            if (!hasDiAnnotation && !isFinalInjected) {
                continue;
            }
            TypeInfo fieldType = resolveTypeNode(field.getElementType());
            String qualifier = extractAnnotationNameArg(field, "Qualifier", "Resource");
            String mechanism = hasAnyAnnotation(field, Set.of("Autowired", "Inject", "Resource"))
                    ? "Field injection (@Autowired/@Resource)"
                    : "Injected final field";
            int line = metadataExtractor.getStartLine(field);
            int endLine = metadataExtractor.getEndLine(field);
            String fieldName = metadataExtractor.getFieldName(field);
            String fieldChunkId = typeChunkId + "::" + ChunkType.FIELD.name() + "::" + fieldName;

            for (VariableDeclarator var : field.getVariables()) {
                String beanName = qualifier != null ? qualifier : var.getNameAsString();
                out.add(buildSpringUsageRecord(
                        ctx, CallKind.DI_INJECTION, filePath, line, line, endLine, packageName,
                        className, var.getNameAsString(), metadataExtractor.getFieldDeclaration(field),
                        fieldChunkId, buildSnippet(field),
                        var.getNameAsString(), fieldType.fqn, fieldType.simple,
                        beanName, mechanism, "Static DI field analysis (runtime Spring wiring not verified)"
                ));
            }
        }

        // Constructors: constructor parameters on Spring components or @Autowired constructors
        for (ConstructorDeclaration ctor : type.getConstructors()) {
            boolean springCtor = isSpringComponent || hasAnyAnnotation(ctor, Set.of("Autowired", "Inject"));
            if (!springCtor || ctor.getParameters().isEmpty()) {
                continue;
            }
            int ctorStart = metadataExtractor.getStartLine(ctor);
            int ctorEnd = metadataExtractor.getEndLine(ctor);
            String ctorSig = metadataExtractor.getConstructorSignature(ctor);
            String ctorChunkId = typeChunkId + "::" + ChunkType.CONSTRUCTOR.name() + "::"
                    + metadataExtractor.getConstructorIdentityKey(ctor);

            for (Parameter param : ctor.getParameters()) {
                TypeInfo paramType = resolveTypeNode(param.getType());
                String qualifier = extractAnnotationNameArg(param, "Qualifier");
                String beanName = qualifier != null ? qualifier : param.getNameAsString();
                out.add(buildSpringUsageRecord(
                        ctx, CallKind.DI_INJECTION, filePath,
                        param.getBegin().map(p -> p.line).orElse(ctorStart), ctorStart, ctorEnd,
                        packageName, className, ctor.getNameAsString(), ctorSig, ctorChunkId,
                        ctor.getDeclarationAsString(true, true, true),
                        param.getNameAsString(), paramType.fqn, paramType.simple,
                        beanName, "Constructor injection",
                        "Constructor parameter injection (runtime Spring wiring not verified)"
                ));
            }
        }

        // Methods: @Bean factory definitions & @Async("beanName") references
        for (MethodDeclaration method : type.getMethods()) {
            int startLine = metadataExtractor.getStartLine(method);
            int endLine = metadataExtractor.getEndLine(method);
            String methodSig = metadataExtractor.getMethodSignature(method);
            String methodChunkId = typeChunkId + "::" + ChunkType.METHOD.name() + "::"
                    + metadataExtractor.getMethodIdentityKey(method);

            if (hasAnyAnnotation(method, Set.of("Bean"))) {
                TypeInfo returnType = resolveTypeNode(method.getType());
                List<String> beanNames = extractBeanAnnotationNames(method);
                if (beanNames.isEmpty()) {
                    beanNames = List.of(method.getNameAsString());
                }
                for (String beanName : beanNames) {
                    out.add(buildSpringUsageRecord(
                            ctx, CallKind.BEAN_FACTORY_DEFINITION, filePath, startLine, startLine, endLine,
                            packageName, className, method.getNameAsString(), methodSig, methodChunkId,
                            "@Bean " + method.getDeclarationAsString(true, true, true),
                            method.getNameAsString(), returnType.fqn, returnType.simple,
                            beanName, "@Bean",
                            "Spring @Bean factory method definition (not a direct Java call site)"
                    ));
                }
            }

            extractAsyncAnnotation(ctx, method, className, method.getNameAsString(), methodChunkId,
                    filePath, packageName, startLine, endLine, out);
        }
    }

    private void extractAsyncAnnotation(ExtractionContext ctx,
                                        Node annotatedNode,
                                        String className,
                                        String methodOrTypeName,
                                        String chunkId,
                                        String filePath,
                                        String packageName,
                                        int startLine,
                                        int endLine,
                                        List<CallSiteRecord> out) {
        if (!(annotatedNode instanceof BodyDeclaration<?> body)) {
            return;
        }
        for (AnnotationExpr ann : body.getAnnotations()) {
            String annSimple = simpleTypeName(ann.getNameAsString());
            if (!"Async".equals(annSimple)) {
                continue;
            }
            String beanName = extractSingleStringAnnotationValue(ann);
            int annLine = ann.getBegin().map(p -> p.line).orElse(startLine);
            out.add(buildSpringUsageRecord(
                    ctx, CallKind.ASYNC_ANNOTATION_REFERENCE, filePath, annLine, startLine, endLine,
                    packageName, className, methodOrTypeName, ann.toString().trim(), chunkId,
                    ann.toString().trim() + " on " + className + "." + methodOrTypeName,
                    beanName != null ? beanName : "taskExecutor",
                    "org.springframework.scheduling.annotation.Async",
                    "Async",
                    beanName,
                    "@Async",
                    beanName != null
                            ? "Spring @Async(\"" + beanName + "\") bean-name reference (static annotation; runtime Spring proxy/wiring not verified)"
                            : "Spring @Async default executor reference (static annotation; runtime Spring proxy/wiring not verified)"
            ));
        }
    }

    private CallSiteRecord buildSpringUsageRecord(ExtractionContext ctx,
                                                  CallKind kind,
                                                  String filePath,
                                                  int line,
                                                  int startLine,
                                                  int endLine,
                                                  String packageName,
                                                  String callerClass,
                                                  String callerMethod,
                                                  String callerSignature,
                                                  String callerChunkId,
                                                  String snippet,
                                                  String targetName,
                                                  String targetTypeFqn,
                                                  String targetTypeSimple,
                                                  String springBeanName,
                                                  String springAnnotation,
                                                  String note) {
        return new CallSiteRecord(
                CallSiteRecord.ENTRY_SPRING_USAGE,
                kind,
                ctx.repositoryId,
                ctx.generationId,
                ctx.revision,
                filePath,
                line,
                startLine,
                endLine,
                packageName,
                callerClass,
                callerMethod,
                callerSignature,
                callerChunkId,
                false,
                false,
                snippet,
                targetName,
                targetTypeFqn,
                targetTypeSimple,
                null,
                List.of(),
                List.of(),
                0,
                false,
                true,
                note,
                springBeanName,
                targetTypeSimple,
                targetTypeFqn,
                springBeanName,
                springAnnotation,
                false,
                List.of(),
                List.of()
        );
    }

    // ── Enclosing Caller & Helpers ────────────────────────────

    private record EnclosingCaller(
            String className,
            String classFqn,
            String methodName,
            String signature,
            String chunkId,
            int startLine,
            int endLine
    ) {}

    private record TypeInfo(String simple, String fqn) {}

    private EnclosingCaller resolveEnclosingCaller(CompilationUnit cu, Node node, String filePath, String packageName) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof MethodDeclaration
                    || current instanceof ConstructorDeclaration
                    || current instanceof CompactConstructorDeclaration
                    || current instanceof FieldDeclaration
                    || current instanceof InitializerDeclaration) {
                Optional<TypeDeclaration> ownerOpt = findNamedEnclosingType(current);
                if (ownerOpt.isEmpty()) {
                    return null;
                }
                TypeDeclaration<?> owner = ownerOpt.get();
                boolean localOrAnon = isLocalOrAnonymous(owner) || hasEnclosingObjectCreationBefore(current, owner);
                String indexedChunkId = localOrAnon
                        ? findIndexedEnclosingChunkId(current, packageName)
                        : buildMemberChunkId(current, owner, packageName);
                if (indexedChunkId == null || indexedChunkId.isBlank()) {
                    indexedChunkId = buildMemberChunkId(current, owner, packageName);
                }
                return buildEnclosingCallerRecord(current, owner, packageName, indexedChunkId);
            }
            current = current.getParentNode().orElse(null);
        }
        return null;
    }

    private EnclosingCaller buildEnclosingCallerRecord(Node member,
                                                       TypeDeclaration<?> owner,
                                                       String packageName,
                                                       String chunkId) {
        String ownerSimple = owner.getNameAsString();
        String ownerFqn = buildTypeFqn(owner, packageName);
        if (member instanceof MethodDeclaration method) {
            return new EnclosingCaller(
                    ownerSimple, ownerFqn, method.getNameAsString(),
                    metadataExtractor.getMethodSignature(method),
                    chunkId, metadataExtractor.getStartLine(method), metadataExtractor.getEndLine(method));
        }
        if (member instanceof ConstructorDeclaration ctor) {
            return new EnclosingCaller(
                    ownerSimple, ownerFqn, ctor.getNameAsString(),
                    metadataExtractor.getConstructorSignature(ctor),
                    chunkId, metadataExtractor.getStartLine(ctor), metadataExtractor.getEndLine(ctor));
        }
        if (member instanceof CompactConstructorDeclaration compactCtor) {
            String idKey = metadataExtractor.getCompactConstructorIdentityKey(compactCtor);
            return new EnclosingCaller(
                    ownerSimple, ownerFqn, compactCtor.getNameAsString(),
                    idKey, chunkId, metadataExtractor.getStartLine(compactCtor), metadataExtractor.getEndLine(compactCtor));
        }
        if (member instanceof FieldDeclaration field) {
            return new EnclosingCaller(
                    ownerSimple, ownerFqn, metadataExtractor.getFieldName(field),
                    metadataExtractor.getFieldDeclaration(field),
                    chunkId, metadataExtractor.getStartLine(field), metadataExtractor.getEndLine(field));
        }
        if (member instanceof InitializerDeclaration init) {
            return new EnclosingCaller(
                    ownerSimple, ownerFqn, init.isStatic() ? "<clinit>" : "<init>",
                    init.isStatic() ? "static {}" : "{}",
                    chunkId, metadataExtractor.getStartLine(init), metadataExtractor.getEndLine(init));
        }
        return null;
    }

    private String findIndexedEnclosingChunkId(Node fromLocalMember, String packageName) {
        Node cursor = fromLocalMember.getParentNode().orElse(null);
        while (cursor != null) {
            if (cursor instanceof MethodDeclaration
                    || cursor instanceof ConstructorDeclaration
                    || cursor instanceof CompactConstructorDeclaration
                    || cursor instanceof FieldDeclaration
                    || cursor instanceof InitializerDeclaration) {
                Optional<TypeDeclaration> ownerOpt = findNamedEnclosingType(cursor);
                if (ownerOpt.isPresent()) {
                    TypeDeclaration<?> owner = ownerOpt.get();
                    if (!isLocalOrAnonymous(owner) && !hasEnclosingObjectCreationBefore(cursor, owner)) {
                        return buildMemberChunkId(cursor, owner, packageName);
                    }
                }
            }
            if (cursor instanceof TypeDeclaration<?> td && !isLocalOrAnonymous(td)) {
                return buildTypeChunkId(td, packageName);
            }
            cursor = cursor.getParentNode().orElse(null);
        }
        return null;
    }

    private boolean hasEnclosingObjectCreationBefore(Node member, TypeDeclaration<?> owner) {
        Node cursor = member.getParentNode().orElse(null);
        while (cursor != null && cursor != owner) {
            if (cursor instanceof ObjectCreationExpr) {
                return true;
            }
            cursor = cursor.getParentNode().orElse(null);
        }
        return false;
    }

    private String buildMemberChunkId(Node member, TypeDeclaration<?> owner, String packageName) {
        String ownerChunkId = buildTypeChunkId(owner, packageName);
        if (member instanceof MethodDeclaration method) {
            return ownerChunkId + "::" + ChunkType.METHOD.name() + "::"
                    + metadataExtractor.getMethodIdentityKey(method);
        }
        if (member instanceof ConstructorDeclaration ctor) {
            return ownerChunkId + "::" + ChunkType.CONSTRUCTOR.name() + "::"
                    + metadataExtractor.getConstructorIdentityKey(ctor);
        }
        if (member instanceof CompactConstructorDeclaration compactCtor) {
            return ownerChunkId + "::" + ChunkType.CONSTRUCTOR.name() + "::"
                    + metadataExtractor.getCompactConstructorIdentityKey(compactCtor);
        }
        if (member instanceof FieldDeclaration field) {
            return ownerChunkId + "::" + ChunkType.FIELD.name() + "::"
                    + metadataExtractor.getFieldName(field);
        }
        return ownerChunkId;
    }

    private Optional<TypeDeclaration> findNamedEnclosingType(Node node) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof TypeDeclaration<?> td) {
                return Optional.of(td);
            }
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    private boolean isLocalOrAnonymous(TypeDeclaration<?> type) {
        return type.findAncestor(CallableDeclaration.class).isPresent()
                || type.findAncestor(CompactConstructorDeclaration.class).isPresent()
                || type.findAncestor(InitializerDeclaration.class).isPresent()
                || type.findAncestor(ObjectCreationExpr.class).isPresent();
    }

    private String buildTypeChunkId(TypeDeclaration<?> type, String packageName) {
        ChunkType chunkType;
        if (type instanceof EnumDeclaration) {
            chunkType = ChunkType.ENUM;
        } else if (type instanceof RecordDeclaration) {
            chunkType = ChunkType.RECORD;
        } else if (type instanceof ClassOrInterfaceDeclaration cid && cid.isInterface()) {
            chunkType = ChunkType.INTERFACE;
        } else {
            chunkType = ChunkType.CLASS;
        }
        return buildTypeFqn(type, packageName) + "::" + chunkType.name();
    }

    private String buildTypeFqn(TypeDeclaration<?> type, String packageName) {
        List<String> chain = new ArrayList<>();
        chain.add(type.getNameAsString());
        Node current = type.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof TypeDeclaration<?> parentType) {
                chain.add(0, parentType.getNameAsString());
            }
            current = current.getParentNode().orElse(null);
        }
        String joined = String.join(".", chain);
        return (packageName == null || packageName.isBlank()) ? joined : packageName + "." + joined;
    }

    private boolean isRecursiveMethodCall(EnclosingCaller caller, String calleeOwnerFqn, String calleeName, int paramCount) {
        if (caller == null || calleeOwnerFqn == null || calleeName == null) {
            return false;
        }
        if (!caller.classFqn.equals(calleeOwnerFqn) || !caller.methodName.equals(calleeName)) {
            return false;
        }
        // Check same arity when signature has parentheses
        int open = caller.signature != null ? caller.signature.indexOf('(') : -1;
        int close = caller.signature != null ? caller.signature.lastIndexOf(')') : -1;
        if (open >= 0 && close > open) {
            String params = caller.signature.substring(open + 1, close).trim();
            int callerArity = params.isEmpty() ? 0 : params.split(",").length;
            return callerArity == paramCount;
        }
        return true;
    }

    private TypeInfo resolveScopeType(Expression scope) {
        if (scope == null) {
            return new TypeInfo(null, null);
        }
        try {
            ResolvedType rt = scope.calculateResolvedType();
            String fqn = safeDescribeType(rt);
            return new TypeInfo(simplifyTypeName(fqn), fqn);
        } catch (Exception | StackOverflowError | LinkageError ignored) {
            return new TypeInfo(null, null);
        }
    }

    private TypeInfo resolveMethodRefScopeType(Expression scope) {
        if (scope == null) {
            return new TypeInfo(null, null);
        }
        if (scope instanceof TypeExpr te) {
            return resolveTypeNode(te.getType());
        }
        return resolveScopeType(scope);
    }

    private TypeInfo resolveTypeNode(com.github.javaparser.ast.type.Type typeNode) {
        if (typeNode == null) {
            return new TypeInfo(null, null);
        }
        String fallbackSimple = simplifyTypeName(typeNode.asString());
        try {
            ResolvedType rt = typeNode.resolve();
            String fqn = safeDescribeType(rt);
            return new TypeInfo(simplifyTypeName(fqn), fqn);
        } catch (Exception | StackOverflowError | LinkageError ignored) {
            return new TypeInfo(fallbackSimple, null);
        }
    }

    private boolean isInterfaceOrAbstractOwner(ResolvedMethodDeclaration resolved) {
        try {
            return resolved.declaringType().isInterface();
        } catch (Exception | StackOverflowError | LinkageError ignored) {
            return false;
        }
    }

    private String safeQualifiedTypeName(ResolvedReferenceTypeDeclaration decl) {
        try {
            return decl.getQualifiedName();
        } catch (Exception | StackOverflowError | LinkageError e) {
            return decl.getName();
        }
    }

    private String safeDescribeType(ResolvedType type) {
        if (type == null) {
            return "Object";
        }
        try {
            return type.describe();
        } catch (Exception | StackOverflowError | LinkageError e) {
            return type.toString();
        }
    }

    static String simpleTypeName(String fqnOrType) {
        return simplifyTypeName(fqnOrType);
    }

    private static String simplifyTypeName(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return null;
        }
        String clean = rawType.trim();
        int genericIdx = clean.indexOf('<');
        String suffix = "";
        if (genericIdx >= 0) {
            suffix = clean.substring(genericIdx);
            clean = clean.substring(0, genericIdx);
        }
        boolean isVarArgs = clean.endsWith("...");
        if (isVarArgs) {
            clean = clean.substring(0, clean.length() - 3);
        }
        int arrayCount = 0;
        while (clean.endsWith("[]")) {
            arrayCount++;
            clean = clean.substring(0, clean.length() - 2);
        }
        int lastDot = clean.lastIndexOf('.');
        String simple = lastDot >= 0 ? clean.substring(lastDot + 1) : clean;
        if (!suffix.isEmpty()) {
            // Keep simple type name without complex nested generic qualifications unless small
            simple = simple + simplifyGenerics(suffix);
        }
        simple = simple + "[]".repeat(arrayCount) + (isVarArgs ? "..." : "");
        return simple;
    }

    private static String simplifyGenerics(String generics) {
        // Replace package prefixes inside <...> with simple names while preserving structure
        return generics.replaceAll("(?:[a-z_][a-zA-Z0-9_]*\\.)+([A-Z][a-zA-Z0-9_$]*)", "$1");
    }

    private String relativizePath(Path file, Path projectRoot, CompilationUnit cu) {
        if (projectRoot != null && file != null) {
            try {
                Path absFile = file.toAbsolutePath().normalize();
                Path absRoot = projectRoot.toAbsolutePath().normalize();
                if (absFile.startsWith(absRoot)) {
                    String rel = absRoot.relativize(absFile).toString().replace('\\', '/').trim();
                    while (rel.startsWith("/")) {
                        rel = rel.substring(1);
                    }
                    return DocumentIdGenerator.normalizeFilePath(rel, projectRoot);
                }
            } catch (Exception ignored) {
            }
        }
        return metadataExtractor.getFilePath(cu, projectRoot);
    }

    private Set<Path> inferSourceRoots(Path projectRoot, List<Path> eligibleFiles) {
        return TypeSolverSupport.inferSourceRoots(projectRoot, eligibleFiles);
    }

    private boolean hasAnyAnnotation(Node node, Set<String> targetSimpleNames) {
        if (!(node instanceof BodyDeclaration<?> body)) {
            if (node instanceof Parameter param) {
                return param.getAnnotations().stream()
                        .map(a -> simpleTypeName(a.getNameAsString()))
                        .anyMatch(targetSimpleNames::contains);
            }
            return false;
        }
        return body.getAnnotations().stream()
                .map(a -> simpleTypeName(a.getNameAsString()))
                .anyMatch(targetSimpleNames::contains);
    }

    private String extractAnnotationNameArg(Node node, String... annSimpleNames) {
        List<AnnotationExpr> anns;
        if (node instanceof BodyDeclaration<?> body) {
            anns = body.getAnnotations();
        } else if (node instanceof Parameter param) {
            anns = param.getAnnotations();
        } else {
            return null;
        }
        Set<String> targets = Set.of(annSimpleNames);
        for (AnnotationExpr ann : anns) {
            if (targets.contains(simpleTypeName(ann.getNameAsString()))) {
                String val = extractSingleStringAnnotationValue(ann);
                if (val != null && !val.isBlank()) {
                    return val;
                }
            }
        }
        return null;
    }

    private String extractSingleStringAnnotationValue(AnnotationExpr ann) {
        if (ann instanceof SingleMemberAnnotationExpr sm && sm.getMemberValue() instanceof StringLiteralExpr sl) {
            return sl.getValue();
        }
        if (ann instanceof NormalAnnotationExpr na) {
            for (MemberValuePair pair : na.getPairs()) {
                String name = pair.getNameAsString();
                if (("value".equals(name) || "name".equals(name)) && pair.getValue() instanceof StringLiteralExpr sl) {
                    return sl.getValue();
                }
            }
        }
        return null;
    }

    private List<String> extractBeanAnnotationNames(MethodDeclaration method) {
        List<String> names = new ArrayList<>();
        for (AnnotationExpr ann : method.getAnnotations()) {
            if (!"Bean".equals(simpleTypeName(ann.getNameAsString()))) {
                continue;
            }
            if (ann instanceof SingleMemberAnnotationExpr sm) {
                collectStringLiterals(sm.getMemberValue(), names);
            } else if (ann instanceof NormalAnnotationExpr na) {
                for (MemberValuePair pair : na.getPairs()) {
                    String key = pair.getNameAsString();
                    if ("name".equals(key) || "value".equals(key)) {
                        collectStringLiterals(pair.getValue(), names);
                    }
                }
            }
        }
        return names;
    }

    private void collectStringLiterals(Expression expr, List<String> out) {
        if (expr instanceof StringLiteralExpr sl && !sl.getValue().isBlank()) {
            out.add(sl.getValue());
        } else if (expr instanceof ArrayInitializerExpr arr) {
            for (Expression val : arr.getValues()) {
                if (val instanceof StringLiteralExpr sl && !sl.getValue().isBlank()) {
                    out.add(sl.getValue());
                }
            }
        }
    }

    private String buildSnippet(Node node) {
        String raw = node.toString().replaceAll("\\s+", " ").trim();
        if (raw.length() > MAX_SNIPPET_LENGTH) {
            return raw.substring(0, MAX_SNIPPET_LENGTH - 3) + "...";
        }
        return raw;
    }

    private String sanitizeError(String msg) {
        if (msg == null || msg.isBlank()) {
            return "symbol could not be resolved against project source and classpath";
        }
        String singleLine = msg.replaceAll("\\s+", " ").trim();
        return singleLine.length() > 160 ? singleLine.substring(0, 157) + "..." : singleLine;
    }
}
