package com.shravan.jcode_intelligence.graph;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.*;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.resolution.types.ResolvedType;
import com.shravan.jcode_intelligence.model.ChunkType;
import com.shravan.jcode_intelligence.parser.MetadataExtractor;
import com.shravan.jcode_intelligence.parser.TypeSolverSupport;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Extracts generation-scoped code-graph nodes from converted {@link Document}s (reusing their
 * canonical deterministic UUIDs) and resolves AST call, static, chain, {@code var}, overload,
 * inheritance/override, constructor, method-reference, and interface-dispatch fan-out edges.
 */
@Component
public class CodeGraphExtractor {

    private static final Logger log = LoggerFactory.getLogger(CodeGraphExtractor.class);
    private static final int MAX_SNIPPET_LENGTH = 240;

    private final MetadataExtractor metadataExtractor;

    public CodeGraphExtractor() {
        this(new MetadataExtractor());
    }

    @Autowired
    public CodeGraphExtractor(@Autowired(required = false) MetadataExtractor metadataExtractor) {
        this.metadataExtractor = metadataExtractor != null ? metadataExtractor : new MetadataExtractor();
    }

    /**
     * Per-indexing-run JavaParser + TypeSolver context shared across files in both pipelines.
     */
    public static final class ExtractionContext {
        private final Path projectRoot;
        private final JavaParser javaParser;
        private final TypeSolver typeSolver;
        private final String repositoryId;
        private final String generationId;

        private ExtractionContext(Path projectRoot,
                                  JavaParser javaParser,
                                  TypeSolver typeSolver,
                                  String repositoryId,
                                  String generationId) {
            this.projectRoot = projectRoot;
            this.javaParser = javaParser;
            this.typeSolver = typeSolver;
            this.repositoryId = repositoryId;
            this.generationId = generationId;
        }
    }

    /**
     * Per-file extracted AST observations collected prior to repository-wide edge resolution.
     */
    public record FileObservations(
            String filePath,
            List<TypeHierarchyObservation> typeHierarchies,
            List<CallableModifiersObservation> callableModifiers,
            List<InvocationObservation> invocations
    ) {
        public FileObservations {
            typeHierarchies = typeHierarchies != null ? List.copyOf(typeHierarchies) : List.of();
            callableModifiers = callableModifiers != null ? List.copyOf(callableModifiers) : List.of();
            invocations = invocations != null ? List.copyOf(invocations) : List.of();
        }
    }

    public record TypeHierarchyObservation(
            String typeFqn,
            boolean isInterface,
            String directSuperClassFqn,
            List<String> directInterfaceFqns,
            List<String> allAncestorFqns,
            String filePath,
            int startLine
    ) {
    }

    public record CallableModifiersObservation(
            String logicalChunkId,
            boolean isStatic,
            boolean isPrivate,
            boolean isFinal
    ) {
    }

    public record InvocationObservation(
            String sourceLogicalChunkId,
            String sourceTypeFqn,
            String filePath,
            int callLine,
            int callColumn,
            GraphEdgeKind baseKind,
            String resolutionMode,
            String calleeOwnerFqn,
            String calleeIdentityKey,
            String calleeMemberKind,
            boolean staticCall,
            boolean superCall,
            boolean interfaceOwner,
            boolean privateTarget,
            boolean finalTarget,
            String snippet
    ) {
    }

    // ── Node Extraction (Directly from Converted Documents) ────

    /**
     * Converts a batch of converted Spring AI {@link Document}s into {@link GraphNodeRecord}s
     * without inventing parallel UUIDs (reusing {@link Document#getId()}).
     */
    public List<GraphNodeRecord> toGraphNodes(String repositoryId,
                                              String generationId,
                                              Collection<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        String repo = (repositoryId == null || repositoryId.isBlank()) ? "default" : repositoryId.trim();
        String gen = Objects.requireNonNull(generationId, "generationId must not be null");
        List<GraphNodeRecord> nodes = new ArrayList<>(documents.size());
        for (Document doc : documents) {
            if (doc == null || doc.getId() == null || doc.getId().isBlank()) {
                continue;
            }
            Map<String, Object> m = doc.getMetadata() != null ? doc.getMetadata() : Map.of();
            String chunkId = firstNonBlank(metaString(m, "chunkId"), doc.getId());
            String parentCallableId = metaString(m, "parentCallableId");
            String logicalId = firstNonBlank(parentCallableId, chunkId);
            nodes.add(new GraphNodeRecord(
                    repo,
                    gen,
                    doc.getId(),
                    chunkId,
                    logicalId,
                    metaString(m, "parentChunkId"),
                    firstNonBlank(metaString(m, "type"), "UNKNOWN"),
                    metaString(m, "packageName"),
                    metaString(m, "className"),
                    metaString(m, "elementName"),
                    metaString(m, "signature"),
                    metaString(m, "identityKey"),
                    metaString(m, "filePath"),
                    metaInt(m, "startLine"),
                    metaInt(m, "endLine"),
                    metaString(m, "superClass"),
                    metaStringList(m, "interfaces"),
                    metaStringList(m, "modifiers")
            ));
        }
        return nodes;
    }

    // ── AST Extraction Context & Per-File Observation ─────────

    public ExtractionContext createContext(Path projectRoot,
                                           List<Path> eligibleFiles,
                                           String repositoryId,
                                           String generationId) {
        Set<Path> sourceRoots = TypeSolverSupport.inferSourceRoots(projectRoot, eligibleFiles);
        return createContextFromSourceRoots(projectRoot, sourceRoots, repositoryId, generationId);
    }

    private ExtractionContext createContextFromSourceRoots(Path projectRoot,
                                                           Set<Path> sourceRoots,
                                                           String repositoryId,
                                                           String generationId) {
        TypeSolver solver = TypeSolverSupport.createTypeSolver(sourceRoots);
        return new ExtractionContext(
                projectRoot,
                TypeSolverSupport.createJavaParser(solver),
                solver,
                repositoryId,
                generationId);
    }

    /**
     * Extracts per-file graph AST observations across {@code sourceFiles} in deterministic input
     * order, parallelized across isolated per-worker parser/solver instances when beneficial.
     */
    public List<FileObservations> extractObservationsAll(Path projectRoot,
                                                         List<Path> sourceFiles,
                                                         String repositoryId,
                                                         String generationId) {
        if (sourceFiles == null || sourceFiles.isEmpty()) {
            return List.of();
        }
        Set<Path> sourceRoots = TypeSolverSupport.inferSourceRoots(projectRoot, sourceFiles);
        return TypeSolverSupport.mapFilesWithPerWorkerContext(
                "code-graph-extraction",
                repositoryId,
                sourceFiles,
                TypeSolverSupport.DEFAULT_MAX_WORKERS,
                () -> createContextFromSourceRoots(projectRoot, sourceRoots, repositoryId, generationId),
                this::extractFromFile);
    }

    public FileObservations extractFromFile(ExtractionContext ctx, Path file) {
        if (ctx == null || file == null) {
            return new FileObservations("", List.of(), List.of(), List.of());
        }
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
                                "Failed to read Java source file for graph extraction: " + file,
                                problem.getCause().get()));
                    }
                }
                throw new IllegalStateException("Unparseable Java source file for graph extraction: " + file);
            }
            CompilationUnit cu = result.getResult().get();
            String relPath = relativizePath(file, ctx.projectRoot, cu);
            String packageName = metadataExtractor.getPackageName(cu);

            List<TypeHierarchyObservation> hierarchies = new ArrayList<>();
            List<CallableModifiersObservation> callableMods = new ArrayList<>();
            List<InvocationObservation> invocations = new ArrayList<>();

            for (TypeDeclaration<?> type : cu.findAll(TypeDeclaration.class)) {
                if (isLocalOrAnonymous(type)) {
                    continue;
                }
                collectTypeHierarchy(type, packageName, relPath, hierarchies);
                collectCallableModifiers(type, packageName, callableMods);
            }

            for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
                collectMethodCall(cu, call, relPath, packageName, invocations);
            }
            for (ObjectCreationExpr creation : cu.findAll(ObjectCreationExpr.class)) {
                collectObjectCreation(cu, creation, relPath, packageName, invocations);
            }
            for (ExplicitConstructorInvocationStmt explicitCtor : cu.findAll(ExplicitConstructorInvocationStmt.class)) {
                collectExplicitConstructorInvocation(cu, explicitCtor, relPath, packageName, invocations);
            }
            for (MethodReferenceExpr methodRef : cu.findAll(MethodReferenceExpr.class)) {
                collectMethodReference(ctx, cu, methodRef, relPath, packageName, invocations);
            }

            return new FileObservations(relPath, hierarchies, callableMods, invocations);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read Java source file for graph extraction: " + file, e);
        } catch (UncheckedIOException e) {
            throw e;
        } catch (StackOverflowError e) {
            throw new IllegalStateException("StackOverflowError during code-graph extraction for " + file, e);
        } catch (Exception e) {
            throw new IllegalStateException("Code-graph extraction failed for " + file + ": " + e.getMessage(), e);
        }
    }

    // ── Cross-File Edge Materialization ───────────────────────

    /**
     * Resolves all AST observations against the repository generation's complete node set,
     * materializing deterministic hierarchy, override, call, static, chain, {@code var},
     * constructor, method-reference, and interface/inheritance fan-out edges while excluding
     * external or ambiguous non-matches.
     */
    public List<GraphEdgeRecord> resolveEdges(String repositoryId,
                                              String generationId,
                                              Collection<GraphNodeRecord> nodes,
                                              Collection<FileObservations> fileObservations) {
        if (nodes == null || nodes.isEmpty() || fileObservations == null || fileObservations.isEmpty()) {
            return List.of();
        }
        String repo = (repositoryId == null || repositoryId.isBlank()) ? "default" : repositoryId.trim();
        String gen = Objects.requireNonNull(generationId, "generationId must not be null");

        NodeCatalog catalog = buildCatalog(nodes);
        Map<String, CallableModifiersObservation> callableModMap = new HashMap<>();
        List<TypeHierarchyObservation> allHierarchies = new ArrayList<>();
        List<InvocationObservation> allInvocations = new ArrayList<>();

        for (FileObservations obs : fileObservations) {
            if (obs == null) {
                continue;
            }
            allHierarchies.addAll(obs.typeHierarchies());
            for (CallableModifiersObservation mod : obs.callableModifiers()) {
                callableModMap.put(mod.logicalChunkId(), mod);
            }
            allInvocations.addAll(obs.invocations());
        }

        // Build internal subtype map: ancestorFqn -> ordered set of direct/transitive internal subtype FQNs
        Map<String, Set<String>> directSuperClassByType = new HashMap<>();
        Map<String, Set<String>> directInterfacesByType = new HashMap<>();
        Map<String, Set<String>> transitiveSubtypesByAncestor = new HashMap<>();
        Map<String, List<String>> orderedAncestorsByType = new LinkedHashMap<>();

        for (TypeHierarchyObservation th : allHierarchies) {
            if (!catalog.typeNodesByFqn.containsKey(th.typeFqn())) {
                continue;
            }
            if (th.directSuperClassFqn() != null && catalog.typeNodesByFqn.containsKey(th.directSuperClassFqn())) {
                directSuperClassByType.computeIfAbsent(th.typeFqn(), k -> new LinkedHashSet<>()).add(th.directSuperClassFqn());
            }
            for (String iface : th.directInterfaceFqns()) {
                if (catalog.typeNodesByFqn.containsKey(iface)) {
                    directInterfacesByType.computeIfAbsent(th.typeFqn(), k -> new LinkedHashSet<>()).add(iface);
                }
            }
            List<String> internalAncestors = new ArrayList<>();
            for (String anc : th.allAncestorFqns()) {
                if (!anc.equals(th.typeFqn()) && catalog.typeNodesByFqn.containsKey(anc)) {
                    internalAncestors.add(anc);
                    transitiveSubtypesByAncestor
                            .computeIfAbsent(anc, k -> new TreeSet<>())
                            .add(th.typeFqn());
                }
            }
            orderedAncestorsByType.put(th.typeFqn(), internalAncestors);
        }

        Map<String, GraphEdgeRecord> edgesById = new LinkedHashMap<>();

        // 1. Type hierarchy edges (EXTENDS, IMPLEMENTS)
        for (TypeHierarchyObservation th : allHierarchies) {
            GraphNodeRecord subTypeNode = catalog.typeNodesByFqn.get(th.typeFqn());
            if (subTypeNode == null) {
                continue;
            }
            if (th.directSuperClassFqn() != null) {
                GraphNodeRecord superNode = catalog.typeNodesByFqn.get(th.directSuperClassFqn());
                if (superNode != null && !superNode.nodeId().equals(subTypeNode.nodeId())) {
                    addEdge(edgesById, repo, gen, subTypeNode, superNode, GraphEdgeKind.EXTENDS, "HIERARCHY",
                            th.filePath(), th.startLine(), 0, th.directSuperClassFqn(), null,
                            subTypeNode.elementName() + " extends " + superNode.elementName());
                }
            }
            for (String ifaceFqn : th.directInterfaceFqns()) {
                GraphNodeRecord ifaceNode = catalog.typeNodesByFqn.get(ifaceFqn);
                if (ifaceNode != null && !ifaceNode.nodeId().equals(subTypeNode.nodeId())) {
                    GraphEdgeKind kind = th.isInterface() ? GraphEdgeKind.EXTENDS : GraphEdgeKind.IMPLEMENTS;
                    addEdge(edgesById, repo, gen, subTypeNode, ifaceNode, kind, "HIERARCHY",
                            th.filePath(), th.startLine(), 0, ifaceFqn, null,
                            subTypeNode.elementName() + " " + (th.isInterface() ? "extends" : "implements") + " " + ifaceNode.elementName());
                }
            }
        }

        // 2. Method OVERRIDES edges (walk ancestors for matching erased identityKey)
        for (Map.Entry<String, List<String>> entry : orderedAncestorsByType.entrySet()) {
            String subFqn = entry.getKey();
            List<String> ancestors = entry.getValue();
            List<GraphNodeRecord> subMethods = catalog.methodsByOwnerFqn.getOrDefault(subFqn, List.of());
            for (GraphNodeRecord subMethod : subMethods) {
                if (subMethod.identityKey() == null || subMethod.identityKey().isBlank()) {
                    continue;
                }
                String logicalId = firstNonBlank(subMethod.logicalId(), subMethod.chunkId());
                CallableModifiersObservation subMod = callableModMap.get(logicalId);
                if (subMod != null && (subMod.isStatic() || subMod.isPrivate())) {
                    continue;
                }
                for (String ancFqn : ancestors) {
                    GraphNodeRecord ancMethod = catalog.findCallableNode(ancFqn, ChunkType.METHOD.name(), subMethod.identityKey());
                    if (ancMethod == null || ancMethod.nodeId().equals(subMethod.nodeId())) {
                        continue;
                    }
                    CallableModifiersObservation ancMod = callableModMap.get(firstNonBlank(ancMethod.logicalId(), ancMethod.chunkId()));
                    if (ancMod != null && (ancMod.isStatic() || ancMod.isPrivate())) {
                        continue;
                    }
                    addEdge(edgesById, repo, gen, subMethod, ancMethod, GraphEdgeKind.OVERRIDES, "OVERRIDE",
                            subMethod.filePath(), subMethod.startLine(), 0, ancFqn, subMethod.identityKey(),
                            subMethod.className() + "." + subMethod.identityKey() + " overrides " + ancMethod.className());
                }
            }
        }

        // 3. Call / constructor / method-ref / static / chain / var / interface dispatch & fan-out edges
        for (InvocationObservation inv : allInvocations) {
            GraphNodeRecord sourceNode = resolveSourceNode(catalog, inv);
            if (sourceNode == null) {
                continue;
            }
            GraphNodeRecord targetNode = catalog.findCallableNode(
                    inv.calleeOwnerFqn(), inv.calleeMemberKind(), inv.calleeIdentityKey());
            if (targetNode == null && (inv.baseKind() == GraphEdgeKind.CONSTRUCTOR_CALL
                    || (inv.baseKind() == GraphEdgeKind.METHOD_REF
                    && ChunkType.CONSTRUCTOR.name().equals(inv.calleeMemberKind())))) {
                String ownerSimple = simpleTypeName(inv.calleeOwnerFqn());
                if ((ownerSimple + "()").equals(inv.calleeIdentityKey())) {
                    targetNode = catalog.typeNodesByFqn.get(inv.calleeOwnerFqn());
                }
            }
            if (targetNode == null) {
                // External or unresolved non-match: never link to unrelated internal nodes
                continue;
            }

            addEdge(edgesById, repo, gen, sourceNode, targetNode, inv.baseKind(), inv.resolutionMode(),
                    inv.filePath(), inv.callLine(), inv.callColumn(),
                    inv.calleeOwnerFqn(), inv.calleeIdentityKey(), inv.snippet());

            // Virtual dispatch & interface fan-out across repository subtypes
            boolean canPolymorphicallyDispatch = !inv.staticCall()
                    && !inv.superCall()
                    && !inv.privateTarget()
                    && !inv.finalTarget()
                    && (inv.baseKind() == GraphEdgeKind.INTERFACE_DISPATCH || inv.baseKind() == GraphEdgeKind.CALLS);
            if (canPolymorphicallyDispatch) {
                Set<String> subtypes = transitiveSubtypesByAncestor.getOrDefault(inv.calleeOwnerFqn(), Set.of());
                for (String subTypeFqn : subtypes) {
                    GraphNodeRecord concreteTarget = catalog.findCallableNode(
                            subTypeFqn, inv.calleeMemberKind(), inv.calleeIdentityKey());
                    if (concreteTarget == null || concreteTarget.nodeId().equals(targetNode.nodeId())) {
                        continue;
                    }
                    CallableModifiersObservation subMod = callableModMap.get(
                            firstNonBlank(concreteTarget.logicalId(), concreteTarget.chunkId()));
                    if (subMod != null && (subMod.isStatic() || subMod.isPrivate())) {
                        continue;
                    }
                    GraphEdgeKind fanKind = inv.interfaceOwner() ? GraphEdgeKind.INTERFACE_DISPATCH : GraphEdgeKind.CALLS;
                    String fanMode = inv.interfaceOwner() ? "FAN_OUT" : "OVERRIDE_FAN_OUT";
                    addEdge(edgesById, repo, gen, sourceNode, concreteTarget, fanKind, fanMode,
                            inv.filePath(), inv.callLine(), inv.callColumn(),
                            subTypeFqn, inv.calleeIdentityKey(), inv.snippet());
                }
            }
        }

        return new ArrayList<>(edgesById.values());
    }

    // ── AST Observation Collectors ────────────────────────────

    private void collectTypeHierarchy(TypeDeclaration<?> type,
                                      String packageName,
                                      String relPath,
                                      List<TypeHierarchyObservation> out) {
        String typeFqn = buildTypeFqn(type, packageName);
        boolean isInterface = type instanceof ClassOrInterfaceDeclaration cid && cid.isInterface();
        String directSuperClass = null;
        Set<String> directInterfaces = new LinkedHashSet<>();
        Set<String> allAncestors = new LinkedHashSet<>();

        try {
            ResolvedReferenceTypeDeclaration resolved = type.resolve();
            for (ResolvedReferenceType anc : resolved.getAncestors(true)) {
                String qName = anc.getQualifiedName();
                if ("java.lang.Object".equals(qName) || typeFqn.equals(qName)) {
                    continue;
                }
                if (anc.getTypeDeclaration().map(ResolvedReferenceTypeDeclaration::isInterface).orElse(false)) {
                    directInterfaces.add(qName);
                } else if (directSuperClass == null && !isInterface) {
                    directSuperClass = qName;
                }
            }
            for (ResolvedReferenceType anc : resolved.getAllAncestors()) {
                String qName = anc.getQualifiedName();
                if (!"java.lang.Object".equals(qName) && !typeFqn.equals(qName)) {
                    allAncestors.add(qName);
                }
            }
        } catch (Exception | StackOverflowError ignored) {
            if (type instanceof ClassOrInterfaceDeclaration cid) {
                for (ClassOrInterfaceType ext : cid.getExtendedTypes()) {
                    String qName = tryResolveTypeFqn(ext);
                    if (qName != null && !"java.lang.Object".equals(qName)) {
                        if (isInterface) {
                            directInterfaces.add(qName);
                        } else if (directSuperClass == null) {
                            directSuperClass = qName;
                        }
                        allAncestors.add(qName);
                    }
                }
                for (ClassOrInterfaceType impl : cid.getImplementedTypes()) {
                    String qName = tryResolveTypeFqn(impl);
                    if (qName != null) {
                        directInterfaces.add(qName);
                        allAncestors.add(qName);
                    }
                }
            } else if (type instanceof RecordDeclaration rd) {
                for (ClassOrInterfaceType impl : rd.getImplementedTypes()) {
                    String qName = tryResolveTypeFqn(impl);
                    if (qName != null) {
                        directInterfaces.add(qName);
                        allAncestors.add(qName);
                    }
                }
            }
        }

        out.add(new TypeHierarchyObservation(
                typeFqn,
                isInterface,
                directSuperClass,
                List.copyOf(directInterfaces),
                List.copyOf(allAncestors),
                relPath,
                metadataExtractor.getStartLine(type)
        ));
    }

    private void collectCallableModifiers(TypeDeclaration<?> type,
                                          String packageName,
                                          List<CallableModifiersObservation> out) {
        String typeChunkId = buildTypeChunkId(type, packageName);
        for (MethodDeclaration m : type.getMethods()) {
            String key = metadataExtractor.getMethodIdentityKey(m);
            String logicalId = typeChunkId + "::" + ChunkType.METHOD.name() + "::" + key;
            out.add(new CallableModifiersObservation(logicalId, m.isStatic(), m.isPrivate(), m.isFinal()));
        }
        for (ConstructorDeclaration c : type.getConstructors()) {
            String key = metadataExtractor.getConstructorIdentityKey(c);
            String logicalId = typeChunkId + "::" + ChunkType.CONSTRUCTOR.name() + "::" + key;
            out.add(new CallableModifiersObservation(logicalId, false, c.isPrivate(), false));
        }
        if (type instanceof RecordDeclaration rd) {
            for (CompactConstructorDeclaration cc : rd.getCompactConstructors()) {
                String key = metadataExtractor.getCompactConstructorIdentityKey(cc);
                String logicalId = typeChunkId + "::" + ChunkType.CONSTRUCTOR.name() + "::" + key;
                out.add(new CallableModifiersObservation(logicalId, false, cc.isPrivate(), false));
            }
        }
    }

    private void collectMethodCall(CompilationUnit cu,
                                   MethodCallExpr call,
                                   String filePath,
                                   String packageName,
                                   List<InvocationObservation> out) {
        CallerAnchor caller = resolveCallerAnchor(call, packageName);
        if (caller == null) {
            return;
        }
        int line = call.getName().getBegin().map(p -> p.line).orElseGet(() -> call.getBegin().map(p -> p.line).orElse(-1));
        int col = call.getName().getBegin().map(p -> p.column).orElseGet(() -> call.getBegin().map(p -> p.column).orElse(0));
        String snippet = buildSnippet(call);
        Optional<Expression> scopeOpt = call.getScope();
        boolean isSuperCall = scopeOpt.filter(SuperExpr.class::isInstance).isPresent();
        boolean isChained = scopeOpt.filter(MethodCallExpr.class::isInstance).isPresent();
        boolean isVarScope = isVarDeclaredScope(scopeOpt.orElse(null));

        try {
            ResolvedMethodDeclaration resolved = call.resolve();
            String ownerFqn = safeQualifiedTypeName(resolved.declaringType());
            if (ownerFqn == null || ownerFqn.isBlank()) {
                return;
            }
            String identityKey = buildErasedMethodIdentityKey(resolved);
            boolean isStatic = resolved.isStatic();
            boolean isInterface = resolved.declaringType().isInterface();
            boolean isPrivate = isPrivateMethod(resolved);
            boolean isFinal = isFinalMethod(resolved);
            boolean isOverloaded = false;
            GraphEdgeKind edgeKind = isStatic
                    ? GraphEdgeKind.STATIC_CALL
                    : (isInterface ? GraphEdgeKind.INTERFACE_DISPATCH : GraphEdgeKind.CALLS);
            String resolutionMode;
            if (isStatic) {
                resolutionMode = "STATIC";
            } else if (isSuperCall) {
                resolutionMode = "SUPER_CALL";
            } else if (isChained) {
                resolutionMode = "CHAIN";
            } else if (isVarScope) {
                resolutionMode = "VAR";
            } else if (isInterface) {
                resolutionMode = "INTERFACE_DISPATCH";
            } else {
                String scopeTypeFqn = resolveScopeFqn(scopeOpt.orElse(null));
                if (scopeTypeFqn != null && !scopeTypeFqn.equals(ownerFqn)) {
                    resolutionMode = "INHERITED";
                } else {
                    isOverloaded = hasOverloads(resolved.declaringType(), resolved.getName());
                    resolutionMode = isOverloaded ? "OVERLOAD" : "DIRECT";
                }
            }

            out.add(new InvocationObservation(
                    caller.logicalChunkId,
                    caller.typeFqn,
                    filePath,
                    line,
                    col,
                    edgeKind,
                    resolutionMode,
                    ownerFqn,
                    identityKey,
                    ChunkType.METHOD.name(),
                    isStatic,
                    isSuperCall,
                    isInterface,
                    isPrivate,
                    isFinal,
                    snippet
            ));
        } catch (Exception | StackOverflowError ignored) {
            // Unresolved / ambiguous / external call: intentionally produce NO edge
        }
    }

    private void collectObjectCreation(CompilationUnit cu,
                                       ObjectCreationExpr creation,
                                       String filePath,
                                       String packageName,
                                       List<InvocationObservation> out) {
        if (creation.getAnonymousClassBody().isPresent()) {
            // Anonymous class instance creation does not resolve to an indexed class constructor unless named base class
            return;
        }
        CallerAnchor caller = resolveCallerAnchor(creation, packageName);
        if (caller == null) {
            return;
        }
        int line = creation.getBegin().map(p -> p.line).orElse(-1);
        int col = creation.getBegin().map(p -> p.column).orElse(0);
        try {
            ResolvedConstructorDeclaration resolved = creation.resolve();
            String ownerFqn = safeQualifiedTypeName(resolved.declaringType());
            if (ownerFqn == null || ownerFqn.isBlank()) {
                return;
            }
            String simpleName = simpleTypeName(ownerFqn);
            String identityKey = buildErasedConstructorIdentityKey(resolved, simpleName);
            out.add(new InvocationObservation(
                    caller.logicalChunkId,
                    caller.typeFqn,
                    filePath,
                    line,
                    col,
                    GraphEdgeKind.CONSTRUCTOR_CALL,
                    "CONSTRUCTOR",
                    ownerFqn,
                    identityKey,
                    ChunkType.CONSTRUCTOR.name(),
                    false,
                    false,
                    false,
                    false,
                    false,
                    buildSnippet(creation)
            ));
        } catch (Exception | StackOverflowError ignored) {
            // External or unresolvable constructor: non-match
        }
    }

    private void collectExplicitConstructorInvocation(CompilationUnit cu,
                                                    ExplicitConstructorInvocationStmt stmt,
                                                    String filePath,
                                                    String packageName,
                                                    List<InvocationObservation> out) {
        CallerAnchor caller = resolveCallerAnchor(stmt, packageName);
        if (caller == null) {
            return;
        }
        int line = stmt.getBegin().map(p -> p.line).orElse(-1);
        int col = stmt.getBegin().map(p -> p.column).orElse(0);
        try {
            ResolvedConstructorDeclaration resolved = stmt.resolve();
            String ownerFqn = safeQualifiedTypeName(resolved.declaringType());
            if (ownerFqn == null || ownerFqn.isBlank()) {
                return;
            }
            String simpleName = simpleTypeName(ownerFqn);
            String identityKey = buildErasedConstructorIdentityKey(resolved, simpleName);
            out.add(new InvocationObservation(
                    caller.logicalChunkId,
                    caller.typeFqn,
                    filePath,
                    line,
                    col,
                    GraphEdgeKind.CONSTRUCTOR_CALL,
                    stmt.isThis() ? "THIS_CONSTRUCTOR" : "SUPER_CONSTRUCTOR",
                    ownerFqn,
                    identityKey,
                    ChunkType.CONSTRUCTOR.name(),
                    false,
                    !stmt.isThis(),
                    false,
                    false,
                    false,
                    buildSnippet(stmt)
            ));
        } catch (Exception | StackOverflowError ignored) {
        }
    }

    private void collectMethodReference(ExtractionContext ctx,
                                        CompilationUnit cu,
                                        MethodReferenceExpr ref,
                                        String filePath,
                                        String packageName,
                                        List<InvocationObservation> out) {
        CallerAnchor caller = resolveCallerAnchor(ref, packageName);
        if (caller == null) {
            return;
        }
        int line = ref.getBegin().map(p -> p.line).orElse(-1);
        int col = ref.getBegin().map(p -> p.column).orElse(0);
        if ("new".equals(ref.getIdentifier())) {
            collectConstructorMethodReference(ref, caller, filePath, line, col, out);
            return;
        }
        try {
            ResolvedMethodDeclaration resolved = ref.resolve();
            String ownerFqn = safeQualifiedTypeName(resolved.declaringType());
            if (ownerFqn == null || ownerFqn.isBlank()) {
                return;
            }
            String identityKey = buildErasedMethodIdentityKey(resolved);
            out.add(new InvocationObservation(
                    caller.logicalChunkId,
                    caller.typeFqn,
                    filePath,
                    line,
                    col,
                    GraphEdgeKind.METHOD_REF,
                    "METHOD_REF",
                    ownerFqn,
                    identityKey,
                    ChunkType.METHOD.name(),
                    resolved.isStatic(),
                    false,
                    resolved.declaringType().isInterface(),
                    isPrivateMethod(resolved),
                    isFinalMethod(resolved),
                    buildSnippet(ref)
            ));
        } catch (Exception | StackOverflowError ignored) {
            // Ambiguous overloaded or unresolvable method references are omitted
        }
    }

    private void collectConstructorMethodReference(MethodReferenceExpr ref,
                                                   CallerAnchor caller,
                                                   String filePath,
                                                   int line,
                                                   int col,
                                                   List<InvocationObservation> out) {
        try {
            if (ref.getScope() == null) {
                return;
            }
            ResolvedType scopeType = ref.getScope().calculateResolvedType();
            if (!scopeType.isReferenceType()) {
                return;
            }
            ResolvedReferenceTypeDeclaration ownerDecl = scopeType.asReferenceType().getTypeDeclaration().orElse(null);
            String ownerFqn = ownerDecl != null
                    ? safeQualifiedTypeName(ownerDecl)
                    : scopeType.asReferenceType().getQualifiedName();
            if (ownerDecl == null || ownerFqn == null || ownerFqn.isBlank()) {
                return;
            }

            String simpleName = simpleTypeName(ownerFqn);
            List<ResolvedConstructorDeclaration> ctors = ownerDecl.getConstructors();
            String identityKey = null;
            boolean isPrivate = false;

            if (ctors == null || ctors.isEmpty()) {
                identityKey = simpleName + "()";
            } else if (ctors.size() == 1) {
                ResolvedConstructorDeclaration ctor = ctors.get(0);
                identityKey = buildErasedConstructorIdentityKey(ctor, simpleName);
                isPrivate = ctor.accessSpecifier() == com.github.javaparser.ast.AccessSpecifier.PRIVATE;
            } else {
                ResolvedConstructorDeclaration disambiguated = disambiguateConstructorRef(ref, ctors);
                if (disambiguated == null) {
                    return;
                }
                identityKey = buildErasedConstructorIdentityKey(disambiguated, simpleName);
                isPrivate = disambiguated.accessSpecifier() == com.github.javaparser.ast.AccessSpecifier.PRIVATE;
            }

            out.add(new InvocationObservation(
                    caller.logicalChunkId,
                    caller.typeFqn,
                    filePath,
                    line,
                    col,
                    GraphEdgeKind.METHOD_REF,
                    "METHOD_REF",
                    ownerFqn,
                    identityKey,
                    ChunkType.CONSTRUCTOR.name(),
                    false,
                    false,
                    false,
                    isPrivate,
                    false,
                    buildSnippet(ref)
            ));
        } catch (Exception | StackOverflowError ignored) {
            // Unresolvable or ambiguous constructor reference: omit
        }
    }

    private ResolvedConstructorDeclaration disambiguateConstructorRef(
            MethodReferenceExpr ref,
            List<ResolvedConstructorDeclaration> ctors) {
        try {
            ResolvedType refType = ref.calculateResolvedType();
            if (!refType.isReferenceType()) {
                return null;
            }
            ResolvedReferenceTypeDeclaration fiDecl = refType.asReferenceType().getTypeDeclaration().orElse(null);
            if (fiDecl == null || !fiDecl.isInterface()) {
                return null;
            }
            List<ResolvedMethodDeclaration> abstractMethods = fiDecl.getAllMethods().stream()
                    .map(com.github.javaparser.resolution.MethodUsage::getDeclaration)
                    .filter(m -> {
                        try {
                            return m.isAbstract() && !"java.lang.Object".equals(safeQualifiedTypeName(m.declaringType()));
                        } catch (Exception e) {
                            return false;
                        }
                    })
                    .toList();
            if (abstractMethods.size() != 1) {
                return null;
            }
            int samArity = abstractMethods.get(0).getNumberOfParams();
            List<ResolvedConstructorDeclaration> byArity = ctors.stream()
                    .filter(c -> c.getNumberOfParams() == samArity)
                    .toList();
            return byArity.size() == 1 ? byArity.get(0) : null;
        } catch (Exception | StackOverflowError e) {
            return null;
        }
    }

    // ── Erased Parameter & Type Resolution Helpers ────────────

    private String buildErasedMethodIdentityKey(ResolvedMethodDeclaration resolved) {
        if (resolved instanceof com.github.javaparser.symbolsolver.javaparsermodel.declarations.JavaParserMethodDeclaration jpm) {
            return metadataExtractor.getMethodIdentityKey(jpm.getWrappedNode());
        }
        return resolved.getName() + "(" + joinErasedParams(resolved) + ")";
    }

    private String buildErasedConstructorIdentityKey(ResolvedConstructorDeclaration resolved, String simpleName) {
        if (resolved instanceof com.github.javaparser.symbolsolver.javaparsermodel.declarations.JavaParserConstructorDeclaration jpc) {
            return metadataExtractor.getConstructorIdentityKey(jpc.getWrappedNode());
        }
        return simpleName + "(" + joinErasedParams(resolved) + ")";
    }

    private String joinErasedParams(ResolvedMethodLikeDeclaration resolved) {
        int count = resolved.getNumberOfParams();
        if (count == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(',');
            }
            ResolvedParameterDeclaration param = resolved.getParam(i);
            String erased = eraseResolvedType(param.getType(), new HashSet<>());
            if (param.isVariadic() && !erased.endsWith("[]")) {
                erased = erased + "[]";
            }
            sb.append(erased);
        }
        return sb.toString();
    }

    String eraseResolvedType(ResolvedType type, Set<String> visitedTypeVars) {
        if (type == null) {
            return "java.lang.Object";
        }
        if (type.isPrimitive()) {
            return type.asPrimitive().describe();
        }
        if (type.isVoid()) {
            return "void";
        }
        if (type.isArray()) {
            return eraseResolvedType(type.asArrayType().getComponentType(), visitedTypeVars) + "[]";
        }
        if (type.isReferenceType()) {
            return type.asReferenceType().getQualifiedName();
        }
        if (type.isTypeVariable()) {
            ResolvedTypeParameterDeclaration tp = type.asTypeVariable().asTypeParameter();
            String tpKey = tp.getQualifiedName();
            if (!visitedTypeVars.add(tpKey)) {
                return "java.lang.Object";
            }
            try {
                List<ResolvedTypeParameterDeclaration.Bound> bounds = tp.getBounds();
                if (bounds == null || bounds.isEmpty()) {
                    return "java.lang.Object";
                }
                return eraseResolvedType(bounds.get(0).getType(), visitedTypeVars);
            } finally {
                visitedTypeVars.remove(tpKey);
            }
        }
        if (type.isWildcard()) {
            var wc = type.asWildcard();
            if (wc.isExtends()) {
                return eraseResolvedType(wc.getBoundedType(), visitedTypeVars);
            }
            return "java.lang.Object";
        }
        return "java.lang.Object";
    }

    private boolean isVarDeclaredScope(Expression scope) {
        if (!(scope instanceof NameExpr ne)) {
            return false;
        }
        String name = ne.getNameAsString();
        Node cursor = scope.getParentNode().orElse(null);
        while (cursor != null) {
            for (VariableDeclarator vd : cursor.findAll(VariableDeclarator.class, v -> v.getNameAsString().equals(name))) {
                if (vd.getType() != null && vd.getType().isVarType()) {
                    return true;
                }
            }
            if (cursor instanceof ForEachStmt fe && fe.getVariable() != null) {
                for (VariableDeclarator vd : fe.getVariable().getVariables()) {
                    if (vd.getNameAsString().equals(name) && vd.getType() != null && vd.getType().isVarType()) {
                        return true;
                    }
                }
            }
            if (cursor instanceof CallableDeclaration<?>) {
                break;
            }
            cursor = cursor.getParentNode().orElse(null);
        }
        return false;
    }

    private String resolveScopeFqn(Expression scope) {
        if (scope == null) {
            return null;
        }
        try {
            ResolvedType rt = scope.calculateResolvedType();
            if (rt.isReferenceType()) {
                return rt.asReferenceType().getQualifiedName();
            }
        } catch (Exception | StackOverflowError ignored) {
        }
        return null;
    }

    private String tryResolveTypeFqn(ClassOrInterfaceType type) {
        try {
            ResolvedType rt = type.resolve();
            if (rt.isReferenceType()) {
                return rt.asReferenceType().getQualifiedName();
            }
        } catch (Exception | StackOverflowError ignored) {
        }
        return null;
    }

    private boolean hasOverloads(ResolvedReferenceTypeDeclaration owner, String methodName) {
        try {
            int count = 0;
            for (ResolvedMethodDeclaration md : owner.getDeclaredMethods()) {
                if (methodName.equals(md.getName())) {
                    count++;
                    if (count > 1) {
                        return true;
                    }
                }
            }
        } catch (Exception | StackOverflowError ignored) {
        }
        return false;
    }

    private boolean isPrivateMethod(ResolvedMethodDeclaration resolved) {
        try {
            return resolved.accessSpecifier() == com.github.javaparser.ast.AccessSpecifier.PRIVATE;
        } catch (Exception | StackOverflowError ignored) {
            return false;
        }
    }

    private boolean isFinalMethod(ResolvedMethodDeclaration resolved) {
        try {
            if (resolved instanceof HasAccessSpecifier) {
                // Check AST node if backed by JavaParser
            }
            if (resolved instanceof com.github.javaparser.symbolsolver.javaparsermodel.declarations.JavaParserMethodDeclaration jpm) {
                return jpm.getWrappedNode().isFinal();
            }
        } catch (Exception | StackOverflowError ignored) {
        }
        return false;
    }

    // ── Enclosing Caller Anchoring ────────────────────────────

    private record CallerAnchor(String logicalChunkId, String typeFqn) {}

    private CallerAnchor resolveCallerAnchor(Node node, String packageName) {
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
                if (localOrAnon) {
                    CallerAnchor enclosing = findIndexedEnclosingAnchor(current, packageName);
                    if (enclosing != null) {
                        return enclosing;
                    }
                }
                String typeFqn = buildTypeFqn(owner, packageName);
                String memberChunkId = buildMemberChunkId(current, owner, packageName);
                return new CallerAnchor(memberChunkId, typeFqn);
            }
            current = current.getParentNode().orElse(null);
        }
        return null;
    }

    private CallerAnchor findIndexedEnclosingAnchor(Node fromLocalMember, String packageName) {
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
                        return new CallerAnchor(buildMemberChunkId(cursor, owner, packageName),
                                buildTypeFqn(owner, packageName));
                    }
                }
            }
            if (cursor instanceof TypeDeclaration<?> td && !isLocalOrAnonymous(td)) {
                return new CallerAnchor(buildTypeChunkId(td, packageName), buildTypeFqn(td, packageName));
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

    // ── Catalog & Deterministic Edge Construction ─────────────

    private static final class NodeCatalog {
        final Map<String, GraphNodeRecord> byChunkId = new HashMap<>();
        final Map<String, List<GraphNodeRecord>> byLogicalId = new HashMap<>();
        final Map<String, GraphNodeRecord> typeNodesByFqn = new HashMap<>();
        final Map<String, List<GraphNodeRecord>> methodsByOwnerFqn = new HashMap<>();
        final Map<String, GraphNodeRecord> callablesByOwnerAndKey = new HashMap<>();

        GraphNodeRecord findCallableNode(String ownerFqn, String memberKind, String identityKey) {
            if (ownerFqn == null || identityKey == null) {
                return null;
            }
            return callablesByOwnerAndKey.get(ownerFqn + "::" + memberKind + "::" + identityKey);
        }
    }

    private NodeCatalog buildCatalog(Collection<GraphNodeRecord> nodes) {
        NodeCatalog catalog = new NodeCatalog();
        List<GraphNodeRecord> sorted = new ArrayList<>(nodes);
        sorted.sort(Comparator.comparing(GraphNodeRecord::chunkId).thenComparing(GraphNodeRecord::startLine));

        for (GraphNodeRecord node : sorted) {
            catalog.byChunkId.putIfAbsent(node.chunkId(), node);
            if (node.logicalId() != null && !node.logicalId().isBlank()) {
                catalog.byLogicalId.computeIfAbsent(node.logicalId(), k -> new ArrayList<>()).add(node);
            }
            String type = node.nodeType();
            if (ChunkType.CLASS.name().equals(type)
                    || ChunkType.INTERFACE.name().equals(type)
                    || ChunkType.ENUM.name().equals(type)
                    || ChunkType.RECORD.name().equals(type)) {
                String fqn = extractOwnerFqnFromChunkId(node.chunkId());
                if (fqn != null) {
                    catalog.typeNodesByFqn.putIfAbsent(fqn, node);
                }
            } else if (ChunkType.METHOD.name().equals(type)
                    || ChunkType.CONSTRUCTOR.name().equals(type)
                    || ChunkType.METHOD_FRAGMENT.name().equals(type)) {
                String ownerFqn = extractOwnerFqnFromChunkId(node.parentChunkId());
                if (ownerFqn != null && node.identityKey() != null && !node.identityKey().isBlank()) {
                    String callableKind = extractCallableKind(node);
                    catalog.callablesByOwnerAndKey.putIfAbsent(
                            ownerFqn + "::" + callableKind + "::" + node.identityKey(), node);
                    if (ChunkType.METHOD.name().equals(callableKind)) {
                        catalog.methodsByOwnerFqn.computeIfAbsent(ownerFqn, k -> new ArrayList<>())
                                .add(node);
                    }
                }
            }
        }
        return catalog;
    }

    private String extractCallableKind(GraphNodeRecord node) {
        String logical = firstNonBlank(node.logicalId(), node.chunkId());
        if (logical != null && logical.contains("::" + ChunkType.CONSTRUCTOR.name() + "::")) {
            return ChunkType.CONSTRUCTOR.name();
        }
        return ChunkType.METHOD.name();
    }

    private String extractOwnerFqnFromChunkId(String chunkId) {
        if (chunkId == null || chunkId.isBlank()) {
            return null;
        }
        int sep = chunkId.indexOf("::");
        return sep > 0 ? chunkId.substring(0, sep) : null;
    }

    private GraphNodeRecord resolveSourceNode(NodeCatalog catalog, InvocationObservation inv) {
        GraphNodeRecord exact = catalog.byChunkId.get(inv.sourceLogicalChunkId());
        if (exact != null) {
            return exact;
        }
        List<GraphNodeRecord> fragments = catalog.byLogicalId.get(inv.sourceLogicalChunkId());
        if (fragments != null && !fragments.isEmpty()) {
            if (inv.callLine() > 0) {
                for (GraphNodeRecord frag : fragments) {
                    if (frag.startLine() > 0 && frag.endLine() >= frag.startLine()
                            && inv.callLine() >= frag.startLine() && inv.callLine() <= frag.endLine()) {
                        return frag;
                    }
                }
            }
            return fragments.get(0);
        }
        return catalog.typeNodesByFqn.get(inv.sourceTypeFqn());
    }

    private void addEdge(Map<String, GraphEdgeRecord> edgesById,
                         String repo,
                         String gen,
                         GraphNodeRecord source,
                         GraphNodeRecord target,
                         GraphEdgeKind edgeKind,
                         String resolutionMode,
                         String filePath,
                         int callLine,
                         int callColumn,
                         String calleeOwnerFqn,
                         String calleeIdentityKey,
                         String snippet) {
        String normFile = DocumentIdGenerator.normalizeFilePath(filePath);
        String seed = repo + "|" + source.nodeId() + "|" + target.nodeId() + "|" + edgeKind.name()
                + "|" + resolutionMode + "|" + normFile + "|" + callLine + "|" + callColumn;
        String edgeId = UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
        edgesById.putIfAbsent(edgeId, new GraphEdgeRecord(
                repo,
                gen,
                edgeId,
                source.nodeId(),
                target.nodeId(),
                edgeKind,
                resolutionMode,
                source.chunkId(),
                target.chunkId(),
                normFile,
                callLine,
                callColumn,
                calleeOwnerFqn,
                calleeIdentityKey,
                snippet
        ));
    }

    // ── Path & Utility Helpers ────────────────────────────────

    private String safeQualifiedTypeName(ResolvedReferenceTypeDeclaration decl) {
        try {
            return decl.getQualifiedName();
        } catch (Exception | StackOverflowError e) {
            return decl.getName();
        }
    }

    private String relativizePath(Path file, Path projectRoot, CompilationUnit cu) {
        if (projectRoot != null && file != null) {
            try {
                Path absFile = file.toAbsolutePath().normalize();
                Path absRoot = projectRoot.toAbsolutePath().normalize();
                if (absFile.startsWith(absRoot)) {
                    String rel = absRoot.relativize(absFile).toString().replace('\\', '/').trim();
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

    private String buildSnippet(Node node) {
        String raw = node.toString().replaceAll("\\s+", " ").trim();
        if (raw.length() > MAX_SNIPPET_LENGTH) {
            return raw.substring(0, MAX_SNIPPET_LENGTH - 3) + "...";
        }
        return raw;
    }

    private static String simpleTypeName(String fqn) {
        if (fqn == null) {
            return "";
        }
        int lastDot = fqn.lastIndexOf('.');
        return lastDot >= 0 ? fqn.substring(lastDot + 1) : fqn;
    }

    private static String firstNonBlank(String a, String b) {
        return (a != null && !a.isBlank()) ? a : b;
    }

    private static String metaString(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? null : v.toString();
    }

    private static int metaInt(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v == null) {
            return 0;
        }
        try {
            return Integer.parseInt(v.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> metaStringList(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof Collection<?> coll) {
            List<String> out = new ArrayList<>(coll.size());
            for (Object item : coll) {
                if (item != null) {
                    out.add(item.toString());
                }
            }
            return out;
        }
        return List.of();
    }
}
