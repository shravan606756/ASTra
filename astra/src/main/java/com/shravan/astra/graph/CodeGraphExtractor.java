package com.shravan.astra.graph;

import com.shravan.astra.model.graph.GraphEdgeKind;
import com.shravan.astra.model.graph.GraphEdgeRecord;
import com.shravan.astra.model.graph.GraphNodeRecord;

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
import com.shravan.astra.model.enrichment.ChunkMetadataView;
import com.shravan.astra.model.ChunkType;
import com.shravan.astra.parser.MetadataExtractor;
import com.shravan.astra.parser.TypeSolverSupport;
import com.shravan.astra.util.DocumentIdGenerator;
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
import java.util.function.Consumer;

/**
 * Extracts generation-scoped code-graph nodes from converted {@link Document}s (reusing their
 * canonical deterministic UUIDs) and resolves AST call, static, chain, {@code var}, overload,
 * inheritance/override, constructor, method-reference, and interface-dispatch fan-out edges.
 */
@Component
public class CodeGraphExtractor {

    private static final Logger log = LoggerFactory.getLogger(CodeGraphExtractor.class);
    private static final int MAX_SNIPPET_LENGTH = 240;

    private static final int MAX_IN_MEMORY_EDGE_DEDUP = 4_096;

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
            List<InvocationObservation> invocations,
            List<OverrideRelationObservation> overrideRelations
    ) {
        public FileObservations(String filePath,
                                List<TypeHierarchyObservation> typeHierarchies,
                                List<CallableModifiersObservation> callableModifiers,
                                List<InvocationObservation> invocations) {
            this(filePath, typeHierarchies, callableModifiers, invocations, List.of());
        }

        public FileObservations {
            typeHierarchies = typeHierarchies != null ? List.copyOf(typeHierarchies) : List.of();
            callableModifiers = callableModifiers != null ? List.copyOf(callableModifiers) : List.of();
            invocations = invocations != null ? List.copyOf(invocations) : List.of();
            overrideRelations = overrideRelations != null ? List.copyOf(overrideRelations) : List.of();
        }
    }

    public record OverrideRelationObservation(
            String subMethodLogicalId,
            String subTypeFqn,
            String ancOwnerFqn,
            String ancIdentityKey,
            String filePath
    ) {
        public OverrideRelationObservation(
                String subMethodLogicalId,
                String subTypeFqn,
                String ancOwnerFqn,
                String ancIdentityKey) {
            this(subMethodLogicalId, subTypeFqn, ancOwnerFqn, ancIdentityKey, null);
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
            boolean isFinal,
            boolean isPackagePrivate,
            String filePath
    ) {
        public CallableModifiersObservation(String logicalChunkId, boolean isStatic, boolean isPrivate, boolean isFinal) {
            this(logicalChunkId, isStatic, isPrivate, isFinal, false, null);
        }

        public CallableModifiersObservation(String logicalChunkId,
                                            boolean isStatic,
                                            boolean isPrivate,
                                            boolean isFinal,
                                            boolean isPackagePrivate) {
            this(logicalChunkId, isStatic, isPrivate, isFinal, isPackagePrivate, null);
        }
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
            String receiverTypeFqn,
            boolean staticCall,
            boolean superCall,
            boolean interfaceOwner,
            boolean privateTarget,
            boolean finalTarget,
            String snippet
    ) {
        public InvocationObservation(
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
                String snippet) {
            this(sourceLogicalChunkId, sourceTypeFqn, filePath, callLine, callColumn, baseKind, resolutionMode,
                    calleeOwnerFqn, calleeIdentityKey, calleeMemberKind, calleeOwnerFqn,
                    staticCall, superCall, interfaceOwner, privateTarget, finalTarget, snippet);
        }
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
        String repo = normalizeRepo(repositoryId);
        String gen = Objects.requireNonNull(generationId, "generationId must not be null");
        List<GraphNodeRecord> nodes = new ArrayList<>(documents.size());
        for (Document doc : documents) {
            if (doc == null || doc.getId() == null || doc.getId().isBlank()) {
                continue;
            }
            nodes.add(toGraphNodeInternal(repo, gen, doc.getId(), doc.getMetadata()));
        }
        return nodes;
    }

    /**
     * Maps a hydrated lightweight {@link ChunkMetadataView} into a {@link GraphNodeRecord} using
     * the exact same metadata field contract and {@code v3} UUID identity as {@link #toGraphNodes}.
     */
    public GraphNodeRecord toGraphNode(String repositoryId,
                                       String generationId,
                                       ChunkMetadataView view) {
        if (view == null || view.id() == null || view.id().isBlank()) {
            return null;
        }
        String repo = normalizeRepo(repositoryId);
        String gen = Objects.requireNonNull(generationId, "generationId must not be null");
        return toGraphNodeInternal(repo, gen, view.id(), view.metadata());
    }

    private GraphNodeRecord toGraphNodeInternal(String repo,
                                                String gen,
                                                String docId,
                                                Map<String, Object> metadata) {
        Map<String, Object> m = metadata != null ? metadata : Map.of();
        String chunkId = firstNonBlank(metaString(m, "chunkId"), docId);
        String parentCallableId = metaString(m, "parentCallableId");
        String logicalId = firstNonBlank(parentCallableId, chunkId);
        String pkg = metaString(m, "packageName");
        String resolvedClassName = resolveEnclosingClassName(
                metaString(m, "className"),
                pkg,
                chunkId,
                metaString(m, "parentChunkId"),
                metaString(m, "outerClassName"));
        return new GraphNodeRecord(
                repo,
                gen,
                docId,
                chunkId,
                logicalId,
                metaString(m, "parentChunkId"),
                firstNonBlank(metaString(m, "type"), "UNKNOWN"),
                pkg,
                resolvedClassName,
                metaString(m, "elementName"),
                metaString(m, "signature"),
                metaString(m, "identityKey"),
                metaString(m, "filePath"),
                metaInt(m, "startLine"),
                metaInt(m, "endLine"),
                metaString(m, "superClass"),
                metaStringList(m, "interfaces"),
                metaStringList(m, "modifiers")
        );
    }

    private static String normalizeRepo(String repositoryId) {
        return (repositoryId == null || repositoryId.isBlank()) ? "default" : repositoryId.trim();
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
        return createContextWithSolver(projectRoot, solver, repositoryId, generationId);
    }

    public ExtractionContext createContextWithSolver(Path projectRoot,
                                                     TypeSolver solver,
                                                     String repositoryId,
                                                     String generationId) {
        return createContextWithParser(projectRoot, solver, null, repositoryId, generationId);
    }

    public ExtractionContext createContextWithParser(Path projectRoot,
                                                     TypeSolver solver,
                                                     JavaParser javaParser,
                                                     String repositoryId,
                                                     String generationId) {
        JavaParser resolvedParser = javaParser != null ? javaParser : TypeSolverSupport.createJavaParser(solver);
        return new ExtractionContext(
                projectRoot,
                resolvedParser,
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
            return extractFromCompilationUnit(ctx, file, cu);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read Java source file for graph extraction: " + file, e);
        } catch (UncheckedIOException e) {
            throw e;
        } catch (StackOverflowError e) {
            throw new IllegalStateException("StackOverflowError during code-graph extraction for " + file, e);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (LinkageError le) {
            log.warn("LinkageError during code-graph extraction in {}; returning partial observations: {}",
                    file, le.toString());
            String relFallback = DocumentIdGenerator.normalizeFilePath(file.toString());
            return new FileObservations(relFallback, List.of(), List.of(), List.of(), List.of());
        } catch (Exception e) {
            throw new IllegalStateException("Code-graph extraction failed for " + file + ": " + e.getMessage(), e);
        }
    }

    /**
     * Extracts graph observations directly from a pre-parsed {@link CompilationUnit} (read-only traversal)
     * so Stage 2 single-parse workers do not parse any source file twice.
     */
    public FileObservations extractFromCompilationUnit(ExtractionContext ctx, Path file, CompilationUnit cu) {
        if (ctx == null || file == null || cu == null) {
            return new FileObservations("", List.of(), List.of(), List.of(), List.of());
        }
        try {
            String relPath = relativizePath(file, ctx.projectRoot, cu);
            String packageName = metadataExtractor.getPackageName(cu);

            List<TypeHierarchyObservation> hierarchies = new ArrayList<>();
            List<CallableModifiersObservation> callableMods = new ArrayList<>();
            List<InvocationObservation> invocations = new ArrayList<>();
            List<OverrideRelationObservation> overrideRelations = new ArrayList<>();

            for (TypeDeclaration<?> type : cu.findAll(TypeDeclaration.class)) {
                if (isLocalOrAnonymous(type)) {
                    continue;
                }
                collectTypeHierarchy(type, packageName, relPath, hierarchies);
                collectCallableModifiersAndOverrides(type, packageName, relPath, callableMods, overrideRelations);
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

            return new FileObservations(relPath, hierarchies, callableMods, invocations, overrideRelations);
        } catch (StackOverflowError e) {
            throw new IllegalStateException("StackOverflowError during code-graph extraction for " + file, e);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (LinkageError le) {
            log.warn("LinkageError during code-graph extraction in {}; returning partial observations: {}",
                    file, le.toString());
            String relFallback = DocumentIdGenerator.normalizeFilePath(file.toString());
            return new FileObservations(relFallback, List.of(), List.of(), List.of(), List.of());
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
        String repo = normalizeRepo(repositoryId);
        String gen = Objects.requireNonNull(generationId, "generationId must not be null");

        SlimNodeCatalog catalog = SlimNodeCatalog.fromNodes(nodes);
        Map<String, Byte> callableFlags = new HashMap<>();
        List<TypeHierarchyObservation> allHierarchies = new ArrayList<>();
        List<InvocationObservation> allInvocations = new ArrayList<>();
        Map<String, List<OverrideRelationObservation>> genericOverridesBySubLogicalId = new HashMap<>();
        Map<String, List<OverrideRelationObservation>> genericOverridesByAncKey = new HashMap<>();

        for (FileObservations obs : fileObservations) {
            if (obs == null) {
                continue;
            }
            allHierarchies.addAll(obs.typeHierarchies());
            String obsPath = DocumentIdGenerator.normalizeFilePath(obs.filePath());
            for (CallableModifiersObservation mod : obs.callableModifiers()) {
                recordCallableFlags(callableFlags, mod, obsPath);
            }
            allInvocations.addAll(obs.invocations());
            for (OverrideRelationObservation rel : obs.overrideRelations()) {
                OverrideRelationObservation scopedRel = normalizeOverrideRelation(rel, obsPath);
                genericOverridesBySubLogicalId
                        .computeIfAbsent(scopedRel.subMethodLogicalId(), k -> new ArrayList<>())
                        .add(scopedRel);
                genericOverridesByAncKey
                        .computeIfAbsent(scopedRel.ancOwnerFqn() + "::" + scopedRel.ancIdentityKey(), k -> new ArrayList<>())
                        .add(scopedRel);
            }
        }

        Map<String, GraphEdgeRecord> edgesById = new LinkedHashMap<>();
        Consumer<GraphEdgeRecord> sink = edge -> edgesById.putIfAbsent(edge.edgeId(), edge);
        resolveEdgesStreaming(
                repo,
                gen,
                catalog,
                allHierarchies,
                callableFlags,
                genericOverridesBySubLogicalId,
                genericOverridesByAncKey,
                invConsumer -> allInvocations.forEach(invConsumer),
                sink);
        return new ArrayList<>(edgesById.values());
    }

    /**
     * Resolves hierarchy, override, and streamed invocation/fan-out edges directly against a compact
     * {@link SlimNodeCatalog} without holding full {@link GraphNodeRecord}s or all {@link GraphEdgeRecord}s
     * in memory simultaneously.
     */
    public void resolveEdgesStreaming(
            String repositoryId,
            String generationId,
            SlimNodeCatalog catalog,
            Collection<TypeHierarchyObservation> allHierarchies,
            Map<String, Byte> callableFlags,
            Map<String, List<OverrideRelationObservation>> genericOverridesBySubLogicalId,
            Map<String, List<OverrideRelationObservation>> genericOverridesByAncKey,
            Consumer<Consumer<InvocationObservation>> invocationStreamer,
            Consumer<GraphEdgeRecord> edgeSink) {
        if (catalog == null || catalog.isEmpty() || edgeSink == null) {
            return;
        }
        String repo = normalizeRepo(repositoryId);
        String gen = Objects.requireNonNull(generationId, "generationId must not be null");
        catalog.finalizeIndex();

        Map<String, Set<SlimNode>> subtypesByAncestorNodeId = new HashMap<>();

        // Phase 1 & 2: EXTENDS / IMPLEMENTS / OVERRIDES deduplicated tightly within this phase
        Set<String> hierarchyAndOverrideSeen = newBoundedEdgeIdSet(MAX_IN_MEMORY_EDGE_DEDUP);
        if (allHierarchies != null && !allHierarchies.isEmpty()) {
            // 1. Type hierarchy edges (EXTENDS, IMPLEMENTS)
            for (TypeHierarchyObservation th : allHierarchies) {
                SlimNode subTypeNode = catalog.findTypeNode(th.typeFqn(), th.filePath());
                if (subTypeNode == null) {
                    continue;
                }
                if (th.directSuperClassFqn() != null) {
                    SlimNode superNode = catalog.findTypeNodeForContext(
                            th.directSuperClassFqn(), th.filePath(), subTypeNode.packageName());
                    if (superNode != null && !superNode.nodeId().equals(subTypeNode.nodeId())) {
                        emitEdge(edgeSink, hierarchyAndOverrideSeen, repo, gen, subTypeNode, superNode,
                                GraphEdgeKind.EXTENDS, "HIERARCHY",
                                th.filePath(), th.startLine(), 0, th.directSuperClassFqn(), null,
                                subTypeNode.elementName() + " extends " + superNode.elementName());
                    }
                }
                for (String ifaceFqn : th.directInterfaceFqns()) {
                    SlimNode ifaceNode = catalog.findTypeNodeForContext(
                            ifaceFqn, th.filePath(), subTypeNode.packageName());
                    if (ifaceNode != null && !ifaceNode.nodeId().equals(subTypeNode.nodeId())) {
                        GraphEdgeKind kind = th.isInterface() ? GraphEdgeKind.EXTENDS : GraphEdgeKind.IMPLEMENTS;
                        emitEdge(edgeSink, hierarchyAndOverrideSeen, repo, gen, subTypeNode, ifaceNode,
                                kind, "HIERARCHY",
                                th.filePath(), th.startLine(), 0, ifaceFqn, null,
                                subTypeNode.elementName() + " " + (th.isInterface() ? "extends" : "implements") + " " + ifaceNode.elementName());
                    }
                }
            }

            // Index hierarchies temporarily to resolve transitive closure (including bridge ancestors across excluded types)
            Map<String, List<TypeHierarchyObservation>> hierarchiesByFqn = new HashMap<>(allHierarchies.size());
            for (TypeHierarchyObservation h : allHierarchies) {
                String hKey = canonicalTypeFqnKey(h.typeFqn());
                if (hKey != null) {
                    hierarchiesByFqn.computeIfAbsent(hKey, k -> new ArrayList<>(1)).add(h);
                }
            }

            // 2. Method OVERRIDES edges & ancestor->subtype index (computed per type and immediately discarded)
            for (TypeHierarchyObservation th : allHierarchies) {
                SlimNode subTypeNode = catalog.findTypeNode(th.typeFqn(), th.filePath());
                if (subTypeNode == null) {
                    continue;
                }
                List<String> ancestors = resolveTransitiveInternalAncestors(th, subTypeNode, hierarchiesByFqn, catalog);
                for (String anc : ancestors) {
                    SlimNode ancNode = catalog.findTypeNodeForContext(
                            anc, th.filePath(), subTypeNode.packageName());
                    if (ancNode != null) {
                        subtypesByAncestorNodeId
                                .computeIfAbsent(ancNode.nodeId(), k -> new LinkedHashSet<>())
                                .add(subTypeNode);
                    }
                }
                String subFqn = th.typeFqn();
                List<SlimNode> subMethods = catalog.findMethodsForTypeNode(subFqn, subTypeNode);
                for (SlimNode subMethod : subMethods) {
                    if (subMethod.identityKey() == null || subMethod.identityKey().isBlank()) {
                        continue;
                    }
                    String logicalId = firstNonBlank(subMethod.logicalId(), subMethod.chunkId());
                    byte subFlags = getCallableFlags(callableFlags, subMethod);
                    if (isStaticOrPrivate(subFlags)) {
                        continue;
                    }
                    Set<String> emittedAncIds = new HashSet<>();
                    for (String ancFqn : ancestors) {
                        SlimNode ancMethod = catalog.findCallableNode(
                                ancFqn, ChunkType.METHOD.name(), subMethod.identityKey(),
                                subMethod.filePath(), subMethod.packageName());
                        if (ancMethod == null || ancMethod.nodeId().equals(subMethod.nodeId())) {
                            continue;
                        }
                        byte ancFlags = getCallableFlags(callableFlags, ancMethod);
                        if (!isOverrideEligible(ancMethod, ancFlags, subMethod, subFlags)) {
                            continue;
                        }
                        if (emittedAncIds.add(ancMethod.nodeId())) {
                            emitEdge(edgeSink, hierarchyAndOverrideSeen, repo, gen, subMethod, ancMethod,
                                    GraphEdgeKind.OVERRIDES, "OVERRIDE",
                                    subMethod.filePath(), subMethod.startLine(), 0, ancFqn, subMethod.identityKey(),
                                    subMethod.className() + "." + subMethod.identityKey() + " overrides " + ancMethod.className());
                        }
                    }
                    if (genericOverridesBySubLogicalId != null) {
                        for (OverrideRelationObservation rel : genericOverridesBySubLogicalId.getOrDefault(logicalId, List.of())) {
                            if (!matchesOverridePath(subMethod, rel)) {
                                continue;
                            }
                            SlimNode ancMethod = catalog.findCallableNode(
                                    rel.ancOwnerFqn(), ChunkType.METHOD.name(), rel.ancIdentityKey(),
                                    subMethod.filePath(), subMethod.packageName());
                            if (ancMethod == null || ancMethod.nodeId().equals(subMethod.nodeId())) {
                                continue;
                            }
                            byte ancFlags = getCallableFlags(callableFlags, ancMethod);
                            if (!isOverrideEligible(ancMethod, ancFlags, subMethod, subFlags)) {
                                continue;
                            }
                            if (emittedAncIds.add(ancMethod.nodeId())) {
                                emitEdge(edgeSink, hierarchyAndOverrideSeen, repo, gen, subMethod, ancMethod,
                                        GraphEdgeKind.OVERRIDES, "OVERRIDE",
                                        subMethod.filePath(), subMethod.startLine(), 0, rel.ancOwnerFqn(), rel.ancIdentityKey(),
                                        subMethod.className() + "." + subMethod.identityKey() + " overrides " + ancMethod.className());
                            }
                        }
                    }
                }
            }
            if (hierarchiesByFqn != null) {
                hierarchiesByFqn.clear();
            }
        }
        hierarchyAndOverrideSeen.clear();

        // 3. Call / constructor / method-ref / static / chain / var / interface dispatch & fan-out edges
        if (invocationStreamer != null) {
            final String[] currentNormFileHolder = { null };
            final Set<String> seenInCurrentFile = newBoundedEdgeIdSet(MAX_IN_MEMORY_EDGE_DEDUP);
            invocationStreamer.accept(inv -> {
                if (inv == null) {
                    return;
                }
                String normInvFile = DocumentIdGenerator.normalizeFilePath(inv.filePath());
                if (!Objects.equals(currentNormFileHolder[0], normInvFile)) {
                    seenInCurrentFile.clear();
                    currentNormFileHolder[0] = normInvFile;
                }
                resolveSingleInvocation(
                        repo, gen, catalog, subtypesByAncestorNodeId,
                        genericOverridesByAncKey, callableFlags,
                        inv, seenInCurrentFile, edgeSink);
            });
        }
    }

    private void resolveSingleInvocation(
            String repo,
            String gen,
            SlimNodeCatalog catalog,
            Map<String, Set<SlimNode>> subtypesByAncestorNodeId,
            Map<String, List<OverrideRelationObservation>> genericOverridesByAncKey,
            Map<String, Byte> callableFlags,
            InvocationObservation inv,
            Set<String> seenInCurrentFile,
            Consumer<GraphEdgeRecord> edgeSink) {
        SlimNode sourceNode = resolveSourceNode(catalog, inv);
        if (sourceNode == null) {
            return;
        }
        SlimNode targetNode = catalog.findCallableNode(
                inv.calleeOwnerFqn(), inv.calleeMemberKind(), inv.calleeIdentityKey(),
                inv.filePath(), sourceNode.packageName());
        if (targetNode == null && (inv.baseKind() == GraphEdgeKind.CONSTRUCTOR_CALL
                || (inv.baseKind() == GraphEdgeKind.METHOD_REF
                && ChunkType.CONSTRUCTOR.name().equals(inv.calleeMemberKind())))) {
            String ownerSimple = simpleTypeName(inv.calleeOwnerFqn());
            if ((ownerSimple + "()").equals(inv.calleeIdentityKey())) {
                targetNode = catalog.findTypeNodeForContext(
                        inv.calleeOwnerFqn(), inv.filePath(), sourceNode.packageName());
            }
        }
        if (targetNode == null) {
            return;
        }

        emitEdge(edgeSink, seenInCurrentFile, repo, gen, sourceNode, targetNode, inv.baseKind(), inv.resolutionMode(),
                inv.filePath(), inv.callLine(), inv.callColumn(),
                inv.calleeOwnerFqn(), inv.calleeIdentityKey(), inv.snippet());

        boolean canPolymorphicallyDispatch = !inv.staticCall()
                && !inv.superCall()
                && !inv.privateTarget()
                && !inv.finalTarget()
                && (inv.baseKind() == GraphEdgeKind.INTERFACE_DISPATCH || inv.baseKind() == GraphEdgeKind.CALLS);
        if (canPolymorphicallyDispatch) {
            String dispatchRootFqn = firstNonBlank(inv.receiverTypeFqn(), inv.calleeOwnerFqn());
            SlimNode dispatchRootNode = catalog.findTypeNodeForContext(
                    dispatchRootFqn, inv.filePath(), sourceNode.packageName());
            if (dispatchRootNode == null && dispatchRootFqn != null && !dispatchRootFqn.equals(inv.calleeOwnerFqn())) {
                dispatchRootNode = catalog.findTypeNodeForContext(
                        inv.calleeOwnerFqn(), inv.filePath(), sourceNode.packageName());
            }

            Set<SlimNode> allowedSubtypeNodes = new LinkedHashSet<>();
            Set<String> allowedReceiverSubtypes = new LinkedHashSet<>();
            if (dispatchRootNode != null) {
                allowedSubtypeNodes.add(dispatchRootNode);
                allowedReceiverSubtypes.add(firstNonBlank(
                        extractOwnerFqnFromChunkId(dispatchRootNode.chunkId()), dispatchRootFqn));
                for (SlimNode subNode : subtypesByAncestorNodeId.getOrDefault(dispatchRootNode.nodeId(), Set.of())) {
                    allowedSubtypeNodes.add(subNode);
                    String subFqn = extractOwnerFqnFromChunkId(subNode.chunkId());
                    if (subFqn != null) {
                        allowedReceiverSubtypes.add(subFqn);
                    }
                }
            }

            byte targetFlags = getCallableFlags(callableFlags, targetNode);
            Map<String, SlimNode> concreteCandidates = new LinkedHashMap<>();
            for (SlimNode subNode : allowedSubtypeNodes) {
                String subTypeFqn = extractOwnerFqnFromChunkId(subNode.chunkId());
                SlimNode exactConcrete = catalog.findCallableNode(
                        subTypeFqn, inv.calleeMemberKind(), inv.calleeIdentityKey(),
                        subNode.filePath(), subNode.packageName());
                if (exactConcrete != null) {
                    concreteCandidates.putIfAbsent(exactConcrete.nodeId(), exactConcrete);
                }
            }
            if (genericOverridesByAncKey != null) {
                for (OverrideRelationObservation rel : genericOverridesByAncKey.getOrDefault(
                        inv.calleeOwnerFqn() + "::" + inv.calleeIdentityKey(), List.of())) {
                    if (allowedReceiverSubtypes.contains(rel.subTypeFqn())) {
                        for (SlimNode candidate : catalog.byLogicalId.getOrDefault(rel.subMethodLogicalId(), List.of())) {
                            if (!ChunkType.METHOD_FRAGMENT.name().equals(candidate.nodeType())
                                    && matchesOverridePath(candidate, rel)
                                    && matchesModuleContext(candidate, targetNode.filePath(), targetNode.packageName())) {
                                concreteCandidates.putIfAbsent(candidate.nodeId(), candidate);
                            }
                        }
                    }
                }
            }

            for (SlimNode concreteTarget : concreteCandidates.values()) {
                if (concreteTarget.nodeId().equals(targetNode.nodeId())) {
                    continue;
                }
                byte subFlags = getCallableFlags(callableFlags, concreteTarget);
                if (!isOverrideEligible(targetNode, targetFlags, concreteTarget, subFlags)) {
                    continue;
                }
                String targetOwnerFqn = firstNonBlank(
                        extractOwnerFqnFromChunkId(concreteTarget.parentChunkId()), inv.calleeOwnerFqn());
                GraphEdgeKind fanKind = inv.interfaceOwner() ? GraphEdgeKind.INTERFACE_DISPATCH : GraphEdgeKind.CALLS;
                String fanMode = inv.interfaceOwner() ? "FAN_OUT" : "OVERRIDE_FAN_OUT";
                emitEdge(edgeSink, seenInCurrentFile, repo, gen, sourceNode, concreteTarget, fanKind, fanMode,
                        inv.filePath(), inv.callLine(), inv.callColumn(),
                        targetOwnerFqn, concreteTarget.identityKey(), inv.snippet());
            }
        }
    }

    static OverrideRelationObservation normalizeOverrideRelation(OverrideRelationObservation rel, String fallbackObsPath) {
        String relPath = firstNonBlank(DocumentIdGenerator.normalizeFilePath(rel.filePath()), fallbackObsPath);
        return (relPath != null && !relPath.equals(rel.filePath()))
                ? new OverrideRelationObservation(
                        rel.subMethodLogicalId(), rel.subTypeFqn(), rel.ancOwnerFqn(), rel.ancIdentityKey(), relPath)
                : rel;
    }

    private static final byte FLAG_STATIC = 1;
    private static final byte FLAG_PRIVATE = 2;
    private static final byte FLAG_FINAL = 4;
    private static final byte FLAG_PACKAGE_PRIVATE = 8;

    static void recordCallableFlags(Map<String, Byte> flagMap, CallableModifiersObservation mod) {
        recordCallableFlags(flagMap, mod, null);
    }

    static void recordCallableFlags(Map<String, Byte> flagMap,
                                    CallableModifiersObservation mod,
                                    String fallbackFilePath) {
        if (flagMap == null || mod == null || mod.logicalChunkId() == null) {
            return;
        }
        byte flags = 0;
        if (mod.isStatic()) flags |= FLAG_STATIC;
        if (mod.isPrivate()) flags |= FLAG_PRIVATE;
        if (mod.isFinal()) flags |= FLAG_FINAL;
        if (mod.isPackagePrivate()) flags |= FLAG_PACKAGE_PRIVATE;
        String normPath = DocumentIdGenerator.normalizeFilePath(firstNonBlank(mod.filePath(), fallbackFilePath));
        String key = callableFlagsKey(normPath, mod.logicalChunkId());
        if (flags == 0) {
            flagMap.remove(key);
        } else {
            flagMap.put(key, flags);
        }
    }

    static String callableFlagsKey(String normalizedPath, String logicalId) {
        if (logicalId == null) {
            return null;
        }
        return (normalizedPath != null && !normalizedPath.isBlank())
                ? normalizedPath + "\u0000" + logicalId
                : logicalId;
    }

    private static byte getCallableFlags(Map<String, Byte> callableFlags, SlimNode node) {
        if (callableFlags == null || callableFlags.isEmpty() || node == null) {
            return 0;
        }
        String logicalId = firstNonBlank(node.logicalId(), node.chunkId());
        if (logicalId == null) {
            return 0;
        }
        String normPath = DocumentIdGenerator.normalizeFilePath(node.filePath());
        String scopedKey = callableFlagsKey(normPath, logicalId);
        return callableFlags.getOrDefault(scopedKey, (byte) 0);
    }

    private static List<String> resolveTransitiveInternalAncestors(
            TypeHierarchyObservation root,
            SlimNode rootTypeNode,
            Map<String, List<TypeHierarchyObservation>> hierarchiesByFqn,
            SlimNodeCatalog catalog) {
        List<String> internalAncestors = new ArrayList<>();
        Set<String> visitedFqns = new HashSet<>();
        String rootKey = canonicalTypeFqnKey(root.typeFqn());
        if (rootKey != null) {
            visitedFqns.add(rootKey);
        }
        ArrayDeque<TypeHierarchyObservation> queue = new ArrayDeque<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            TypeHierarchyObservation current = queue.poll();
            int cap = 1
                    + (current.directInterfaceFqns() != null ? current.directInterfaceFqns().size() : 0)
                    + (current.allAncestorFqns() != null ? current.allAncestorFqns().size() : 0);
            List<String> candidateAncestors = new ArrayList<>(cap);
            if (current.directSuperClassFqn() != null && !current.directSuperClassFqn().isBlank()) {
                candidateAncestors.add(current.directSuperClassFqn());
            }
            if (current.directInterfaceFqns() != null) {
                candidateAncestors.addAll(current.directInterfaceFqns());
            }
            if (current.allAncestorFqns() != null) {
                candidateAncestors.addAll(current.allAncestorFqns());
            }
            for (String parentFqn : candidateAncestors) {
                String canonicalParent = canonicalTypeFqnKey(parentFqn);
                if (canonicalParent == null || !visitedFqns.add(canonicalParent)) {
                    continue;
                }
                if (catalog.typeNodesByFqn.containsKey(canonicalParent)) {
                    internalAncestors.add(canonicalParent);
                }
                if (hierarchiesByFqn != null) {
                    List<TypeHierarchyObservation> candidates = hierarchiesByFqn.get(canonicalParent);
                    if ((candidates == null || candidates.isEmpty()) && !canonicalParent.equals(parentFqn)) {
                        candidates = hierarchiesByFqn.get(parentFqn);
                    }
                    TypeHierarchyObservation parentObs = findScopedHierarchy(
                            candidates, current.filePath(), rootTypeNode.packageName(),
                            catalog, canonicalParent);
                    if (parentObs != null) {
                        queue.add(parentObs);
                    }
                }
            }
        }
        return internalAncestors;
    }

    private static TypeHierarchyObservation findScopedHierarchy(
            List<TypeHierarchyObservation> candidates,
            String referenceFilePath,
            String referencePackage,
            SlimNodeCatalog catalog,
            String parentFqn) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        if (candidates.size() == 1 || referenceFilePath == null || referenceFilePath.isBlank()) {
            return candidates.get(0);
        }
        SlimNode parentNode = catalog.findTypeNodeForContext(parentFqn, referenceFilePath, referencePackage);
        if (parentNode != null && parentNode.filePath() != null) {
            String targetPath = DocumentIdGenerator.normalizeFilePath(parentNode.filePath());
            for (TypeHierarchyObservation cand : candidates) {
                if (Objects.equals(targetPath, DocumentIdGenerator.normalizeFilePath(cand.filePath()))) {
                    return cand;
                }
            }
        }
        String normRefPath = DocumentIdGenerator.normalizeFilePath(referenceFilePath);
        for (TypeHierarchyObservation cand : candidates) {
            if (Objects.equals(normRefPath, DocumentIdGenerator.normalizeFilePath(cand.filePath()))) {
                return cand;
            }
        }
        String refMod = extractModulePrefix(normRefPath, referencePackage);
        if (refMod != null) {
            for (TypeHierarchyObservation cand : candidates) {
                String candMod = extractModulePrefix(DocumentIdGenerator.normalizeFilePath(cand.filePath()), null);
                if (refMod.equals(candMod)) {
                    return cand;
                }
            }
        }
        return null;
    }

    private static boolean isStaticOrPrivate(byte flags) {
        return (flags & (FLAG_STATIC | FLAG_PRIVATE)) != 0;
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
        } catch (Exception | StackOverflowError | LinkageError ex) {
            if (ex instanceof LinkageError) {
                log.warn("LinkageError collecting graph type hierarchy for '{}' in {}: {}", typeFqn, relPath, ex.toString());
            }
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

    private static boolean isOverrideEligible(SlimNode ancMethod,
                                              byte ancFlags,
                                              SlimNode subMethod,
                                              byte subFlags) {
        if (ancMethod == null || subMethod == null || ancMethod.nodeId().equals(subMethod.nodeId())) {
            return false;
        }
        if (isStaticOrPrivate(ancFlags) || isStaticOrPrivate(subFlags)) {
            return false;
        }
        if ((ancFlags & FLAG_PACKAGE_PRIVATE) != 0) {
            String ancPkg = ancMethod.packageName() != null ? ancMethod.packageName().trim() : "";
            String subPkg = subMethod.packageName() != null ? subMethod.packageName().trim() : "";
            return Objects.equals(ancPkg, subPkg);
        }
        return true;
    }

    private void collectCallableModifiersAndOverrides(TypeDeclaration<?> type,
                                                      String packageName,
                                                      String filePath,
                                                      List<CallableModifiersObservation> out,
                                                      List<OverrideRelationObservation> overrideOut) {
        String typeFqn = buildTypeFqn(type, packageName);
        String typeChunkId = buildTypeChunkId(type, packageName);
        boolean inInterface = type instanceof ClassOrInterfaceDeclaration cid && cid.isInterface();

        ResolvedReferenceTypeDeclaration typeResolved = null;
        try {
            typeResolved = type.resolve();
        } catch (Exception | StackOverflowError | LinkageError ignored) {
        }

        String normDeclPath = DocumentIdGenerator.normalizeFilePath(filePath);
        for (MethodDeclaration m : type.getMethods()) {
            String key = metadataExtractor.getMethodIdentityKey(m);
            String logicalId = typeChunkId + "::" + ChunkType.METHOD.name() + "::" + key;
            boolean isPkgPrivate = !inInterface && !m.isPublic() && !m.isProtected() && !m.isPrivate();
            out.add(new CallableModifiersObservation(logicalId, m.isStatic(), m.isPrivate(), m.isFinal(), isPkgPrivate, normDeclPath));

            if (!m.isStatic() && !m.isPrivate() && typeResolved != null) {
                collectGenericOverridesForMethod(m, logicalId, typeFqn, filePath, typeResolved, overrideOut);
            }
        }
        for (ConstructorDeclaration c : type.getConstructors()) {
            String key = metadataExtractor.getConstructorIdentityKey(c);
            String logicalId = typeChunkId + "::" + ChunkType.CONSTRUCTOR.name() + "::" + key;
            boolean isPkgPrivate = !c.isPublic() && !c.isProtected() && !c.isPrivate();
            out.add(new CallableModifiersObservation(logicalId, false, c.isPrivate(), false, isPkgPrivate, normDeclPath));
        }
        if (type instanceof RecordDeclaration rd) {
            for (CompactConstructorDeclaration cc : rd.getCompactConstructors()) {
                String key = metadataExtractor.getCompactConstructorIdentityKey(cc);
                String logicalId = typeChunkId + "::" + ChunkType.CONSTRUCTOR.name() + "::" + key;
                boolean isPkgPrivate = !cc.isPublic() && !cc.isProtected() && !cc.isPrivate();
                out.add(new CallableModifiersObservation(logicalId, false, cc.isPrivate(), false, isPkgPrivate, normDeclPath));
            }
        }
    }

    private void collectGenericOverridesForMethod(MethodDeclaration m,
                                                  String subLogicalId,
                                                  String subTypeFqn,
                                                  String filePath,
                                                  ResolvedReferenceTypeDeclaration subTypeResolved,
                                                  List<OverrideRelationObservation> overrideOut) {
        try {
            ResolvedMethodDeclaration subResolved = m.resolve();
            int paramCount = subResolved.getNumberOfParams();
            List<String> subErasedParams = new ArrayList<>(paramCount);
            for (int i = 0; i < paramCount; i++) {
                subErasedParams.add(eraseResolvedType(subResolved.getParam(i).getType(), new HashSet<>()));
            }
            for (ResolvedReferenceType ancType : subTypeResolved.getAllAncestors()) {
                String ancOwnerFqn = ancType.getQualifiedName();
                if ("java.lang.Object".equals(ancOwnerFqn) || subTypeFqn.equals(ancOwnerFqn)) {
                    continue;
                }
                for (com.github.javaparser.resolution.MethodUsage usage : ancType.getDeclaredMethods()) {
                    if (!usage.getName().equals(m.getNameAsString()) || usage.getNoParams() != paramCount) {
                        continue;
                    }
                    ResolvedMethodDeclaration ancDecl = usage.getDeclaration();
                    boolean paramsMatch = true;
                    for (int i = 0; i < paramCount; i++) {
                        String ancSubParam = eraseSubstitutedParamType(
                                ancDecl.getParam(i).getType(), ancType, new HashSet<>());
                        if (!subErasedParams.get(i).equals(ancSubParam)) {
                            paramsMatch = false;
                            break;
                        }
                    }
                    if (!paramsMatch) {
                        continue;
                    }
                    if (ancDecl.isStatic() || ancDecl.accessSpecifier() == com.github.javaparser.ast.AccessSpecifier.PRIVATE) {
                        continue;
                    }
                    String declOwner = safeQualifiedTypeName(ancDecl.declaringType());
                    if (declOwner == null || declOwner.isBlank()) {
                        declOwner = ancOwnerFqn;
                    }
                    overrideOut.add(new OverrideRelationObservation(
                            subLogicalId, subTypeFqn, declOwner, buildErasedMethodIdentityKey(ancDecl), filePath));
                }
            }
        } catch (Exception | StackOverflowError | LinkageError ignored) {
        }
    }

    private String eraseSubstitutedParamType(ResolvedType type,
                                             ResolvedReferenceType ancType,
                                             Set<String> visitedTypeVars) {
        if (type == null) {
            return "java.lang.Object";
        }
        if (type.isArray()) {
            return eraseSubstitutedParamType(type.asArrayType().getComponentType(), ancType, visitedTypeVars) + "[]";
        }
        if (type.isTypeVariable()) {
            ResolvedTypeParameterDeclaration tp = type.asTypeVariable().asTypeParameter();
            String tpKey = tp.getQualifiedName();
            if (!visitedTypeVars.add(tpKey)) {
                return "java.lang.Object";
            }
            try {
                ResolvedType substituted = ancType.typeParametersMap().getValue(tp);
                if (substituted != null && !substituted.equals(type)) {
                    return eraseSubstitutedParamType(substituted, ancType, visitedTypeVars);
                }
                List<ResolvedTypeParameterDeclaration.Bound> bounds = tp.getBounds();
                if (bounds == null || bounds.isEmpty()) {
                    return "java.lang.Object";
                }
                return eraseResolvedType(bounds.get(0).getType(), visitedTypeVars);
            } finally {
                visitedTypeVars.remove(tpKey);
            }
        }
        return eraseResolvedType(type, visitedTypeVars);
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

            String receiverTypeFqn = isStatic ? ownerFqn
                    : resolveReceiverTypeFqn(scopeOpt.orElse(null), caller.typeFqn, ownerFqn);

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
                    receiverTypeFqn,
                    isStatic,
                    isSuperCall,
                    isInterface,
                    isPrivate,
                    isFinal,
                    snippet
            ));
        } catch (Exception | StackOverflowError | LinkageError ex) {
            if (ex instanceof LinkageError) {
                log.warn("LinkageError resolving graph method call in {}:{}: {}", filePath, line, ex.toString());
            }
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
        } catch (Exception | StackOverflowError | LinkageError ex) {
            if (ex instanceof LinkageError) {
                log.warn("LinkageError resolving graph constructor call in {}:{}: {}", filePath, line, ex.toString());
            }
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
        } catch (Exception | StackOverflowError | LinkageError ignored) {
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
        } catch (Exception | StackOverflowError | LinkageError ex) {
            if (ex instanceof LinkageError) {
                log.warn("LinkageError resolving graph method reference in {}:{}: {}", filePath, line, ex.toString());
            }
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
        } catch (Exception | StackOverflowError | LinkageError ex) {
            if (ex instanceof LinkageError) {
                log.warn("LinkageError resolving graph constructor reference in {}:{}: {}", filePath, line, ex.toString());
            }
            // Unresolvable or ambiguous constructor reference: omit
        }
    }

    private ResolvedConstructorDeclaration disambiguateConstructorRef(
            MethodReferenceExpr ref,
            List<ResolvedConstructorDeclaration> ctors) {
        if (ctors == null || ctors.isEmpty()) {
            return null;
        }
        try {
            ResolvedType refType = ref.calculateResolvedType();
            if (!refType.isReferenceType()) {
                return null;
            }
            ResolvedReferenceType fiRefType = refType.asReferenceType();
            ResolvedReferenceTypeDeclaration fiDecl = fiRefType.getTypeDeclaration().orElse(null);
            if (fiDecl == null || !fiDecl.isInterface()) {
                return null;
            }
            List<com.github.javaparser.resolution.MethodUsage> abstractUsages = fiDecl.getAllMethods().stream()
                    .filter(usage -> {
                        try {
                            ResolvedMethodDeclaration m = usage.getDeclaration();
                            return m.isAbstract() && !"java.lang.Object".equals(safeQualifiedTypeName(m.declaringType()));
                        } catch (Exception | LinkageError e) {
                            return false;
                        }
                    })
                    .toList();
            if (abstractUsages.size() != 1) {
                return null;
            }
            com.github.javaparser.resolution.MethodUsage samUsage = abstractUsages.get(0);
            ResolvedMethodDeclaration samDecl = samUsage.getDeclaration();
            List<ResolvedType> samParamTypes = resolveFunctionalParamTypes(fiRefType, samUsage, samDecl);
            Map<ResolvedTypeParameterDeclaration, ResolvedType> ctorTypeParams =
                    extractTargetConstructorTypeParams(samUsage, fiRefType);

            // Phase 1: strict invocation (no boxing/unboxing, fixed arity including variadic array form)
            List<ResolvedConstructorDeclaration> strictMatches = findApplicableConstructors(
                    ctors, samParamTypes, ctorTypeParams, InvocationPhase.STRICT);
            if (!strictMatches.isEmpty()) {
                return selectMostSpecificConstructor(strictMatches, samParamTypes.size(), InvocationPhase.STRICT, ctorTypeParams);
            }

            // Phase 2: loose invocation (boxing/unboxing allowed, fixed arity including variadic array form)
            List<ResolvedConstructorDeclaration> looseMatches = findApplicableConstructors(
                    ctors, samParamTypes, ctorTypeParams, InvocationPhase.LOOSE);
            if (!looseMatches.isEmpty()) {
                return selectMostSpecificConstructor(looseMatches, samParamTypes.size(), InvocationPhase.LOOSE, ctorTypeParams);
            }

            // Phase 3: variable-arity (varargs component-wise expansion) invocation
            List<ResolvedConstructorDeclaration> varargsMatches = findApplicableConstructors(
                    ctors, samParamTypes, ctorTypeParams, InvocationPhase.VARARGS);
            if (!varargsMatches.isEmpty()) {
                return selectMostSpecificConstructor(varargsMatches, samParamTypes.size(), InvocationPhase.VARARGS, ctorTypeParams);
            }
            return null;
        } catch (Exception | StackOverflowError | LinkageError e) {
            return null;
        }
    }

    private enum InvocationPhase {
        STRICT,
        LOOSE,
        VARARGS
    }

    private static List<ResolvedType> resolveFunctionalParamTypes(
            ResolvedReferenceType fiRefType,
            com.github.javaparser.resolution.MethodUsage samUsage,
            ResolvedMethodDeclaration samDecl) {
        Map<ResolvedTypeParameterDeclaration, ResolvedType> fiMap = new LinkedHashMap<>();
        try {
            ResolvedReferenceTypeDeclaration fiDecl = fiRefType.getTypeDeclaration().orElse(null);
            if (fiDecl != null) {
                List<ResolvedTypeParameterDeclaration> declParams = fiDecl.getTypeParameters();
                List<ResolvedType> typeArgs = fiRefType.typeParametersValues();
                int bound = Math.min(declParams.size(), typeArgs.size());
                for (int i = 0; i < bound; i++) {
                    fiMap.put(declParams.get(i), typeArgs.get(i));
                }
            }
        } catch (Exception | LinkageError ignored) {
        }

        int count = samDecl.getNumberOfParams();
        List<ResolvedType> resolvedParams = new ArrayList<>(count);
        List<ResolvedType> usageParams = samUsage.getParamTypes();
        for (int i = 0; i < count; i++) {
            ResolvedType raw = (usageParams != null && i < usageParams.size())
                    ? usageParams.get(i)
                    : samDecl.getParam(i).getType();
            resolvedParams.add(substituteTypeParams(raw, fiMap));
        }
        return resolvedParams;
    }

    private static Map<ResolvedTypeParameterDeclaration, ResolvedType> extractTargetConstructorTypeParams(
            com.github.javaparser.resolution.MethodUsage samUsage,
            ResolvedReferenceType fiRefType) {
        Map<ResolvedTypeParameterDeclaration, ResolvedType> fiMap = new LinkedHashMap<>();
        try {
            ResolvedReferenceTypeDeclaration fiDecl = fiRefType.getTypeDeclaration().orElse(null);
            if (fiDecl != null) {
                List<ResolvedTypeParameterDeclaration> declParams = fiDecl.getTypeParameters();
                List<ResolvedType> typeArgs = fiRefType.typeParametersValues();
                int bound = Math.min(declParams.size(), typeArgs.size());
                for (int i = 0; i < bound; i++) {
                    fiMap.put(declParams.get(i), typeArgs.get(i));
                }
            }
            ResolvedType returnType = substituteTypeParams(samUsage.returnType(), fiMap);
            if (returnType != null && returnType.isReferenceType()) {
                ResolvedReferenceType refRet = returnType.asReferenceType();
                ResolvedReferenceTypeDeclaration retDecl = refRet.getTypeDeclaration().orElse(null);
                if (retDecl != null) {
                    Map<ResolvedTypeParameterDeclaration, ResolvedType> retMap = new LinkedHashMap<>();
                    List<ResolvedTypeParameterDeclaration> declParams = retDecl.getTypeParameters();
                    List<ResolvedType> typeArgs = refRet.typeParametersValues();
                    int bound = Math.min(declParams.size(), typeArgs.size());
                    for (int i = 0; i < bound; i++) {
                        retMap.put(declParams.get(i), typeArgs.get(i));
                    }
                    return retMap;
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
        return Map.of();
    }

    private static ResolvedType substituteTypeParams(
            ResolvedType type,
            Map<ResolvedTypeParameterDeclaration, ResolvedType> mapping) {
        if (type == null || mapping == null || mapping.isEmpty()) {
            return type;
        }
        try {
            ResolvedType current = type;
            for (Map.Entry<ResolvedTypeParameterDeclaration, ResolvedType> entry : mapping.entrySet()) {
                current = current.replaceTypeVariables(entry.getKey(), entry.getValue());
            }
            return current;
        } catch (Exception | LinkageError ignored) {
            return type;
        }
    }

    private List<ResolvedConstructorDeclaration> findApplicableConstructors(
            List<ResolvedConstructorDeclaration> ctors,
            List<ResolvedType> argTypes,
            Map<ResolvedTypeParameterDeclaration, ResolvedType> ctorTypeParams,
            InvocationPhase phase) {
        List<ResolvedConstructorDeclaration> applicable = new ArrayList<>();
        for (ResolvedConstructorDeclaration ctor : ctors) {
            if (isConstructorApplicable(ctor, argTypes, ctorTypeParams, phase)) {
                applicable.add(ctor);
            }
        }
        return applicable;
    }

    private ResolvedConstructorDeclaration selectMostSpecificConstructor(
            List<ResolvedConstructorDeclaration> applicable,
            int argCount,
            InvocationPhase phase,
            Map<ResolvedTypeParameterDeclaration, ResolvedType> ctorTypeParams) {
        if (applicable.isEmpty()) {
            return null;
        }
        if (applicable.size() == 1) {
            return applicable.get(0);
        }
        List<ResolvedConstructorDeclaration> maximal = new ArrayList<>();
        for (ResolvedConstructorDeclaration candidate : applicable) {
            boolean dominated = false;
            for (ResolvedConstructorDeclaration other : applicable) {
                if (candidate == other) {
                    continue;
                }
                if (isAtLeastAsSpecific(other, candidate, argCount, phase, ctorTypeParams)
                        && !isAtLeastAsSpecific(candidate, other, argCount, phase, ctorTypeParams)) {
                    dominated = true;
                    break;
                }
            }
            if (!dominated) {
                maximal.add(candidate);
            }
        }
        return maximal.size() == 1 ? maximal.get(0) : null;
    }

    private boolean isAtLeastAsSpecific(
            ResolvedConstructorDeclaration candidate,
            ResolvedConstructorDeclaration other,
            int argCount,
            InvocationPhase phase,
            Map<ResolvedTypeParameterDeclaration, ResolvedType> ctorTypeParams) {
        if (phase != InvocationPhase.VARARGS) {
            for (int i = 0; i < argCount; i++) {
                ResolvedType tCand = substituteTypeParams(candidate.getParam(i).getType(), ctorTypeParams);
                ResolvedType tOther = substituteTypeParams(other.getParam(i).getType(), ctorTypeParams);
                if (!isParamCompatible(tOther, tCand, false)) {
                    return false;
                }
            }
            return true;
        }
        int candFixed = candidate.getNumberOfParams() - 1;
        int otherFixed = other.getNumberOfParams() - 1;
        int checkCount = Math.max(argCount, Math.max(candFixed, otherFixed) + 1);
        for (int i = 0; i < checkCount; i++) {
            ResolvedType tCand = effectiveVarargsParamTypeAt(candidate, i, ctorTypeParams);
            ResolvedType tOther = effectiveVarargsParamTypeAt(other, i, ctorTypeParams);
            if (!isParamCompatible(tOther, tCand, false)) {
                return false;
            }
        }
        return true;
    }

    private static ResolvedType effectiveVarargsParamTypeAt(
            ResolvedConstructorDeclaration ctor,
            int index,
            Map<ResolvedTypeParameterDeclaration, ResolvedType> ctorTypeParams) {
        int lastIdx = ctor.getNumberOfParams() - 1;
        if (index < lastIdx) {
            return substituteTypeParams(ctor.getParam(index).getType(), ctorTypeParams);
        }
        ResolvedType varargType = substituteTypeParams(ctor.getParam(lastIdx).getType(), ctorTypeParams);
        return varargType != null && varargType.isArray()
                ? varargType.asArrayType().getComponentType()
                : varargType;
    }

    private boolean isConstructorApplicable(
            ResolvedConstructorDeclaration ctor,
            List<ResolvedType> argTypes,
            Map<ResolvedTypeParameterDeclaration, ResolvedType> ctorTypeParams,
            InvocationPhase phase) {
        int paramCount = ctor.getNumberOfParams();
        int argCount = argTypes.size();
        boolean hasVarargs = paramCount > 0 && isVariadicParam(ctor.getParam(paramCount - 1));

        if (phase != InvocationPhase.VARARGS) {
            if (paramCount != argCount) {
                return false;
            }
            boolean allowBoxing = (phase == InvocationPhase.LOOSE);
            for (int i = 0; i < paramCount; i++) {
                ResolvedType formal = substituteTypeParams(ctor.getParam(i).getType(), ctorTypeParams);
                if (!isParamCompatible(formal, argTypes.get(i), allowBoxing)) {
                    return false;
                }
            }
            return true;
        }

        if (!hasVarargs) {
            return false;
        }
        int fixedCount = paramCount - 1;
        if (argCount < fixedCount) {
            return false;
        }
        for (int i = 0; i < fixedCount; i++) {
            ResolvedType formal = substituteTypeParams(ctor.getParam(i).getType(), ctorTypeParams);
            if (!isParamCompatible(formal, argTypes.get(i), true)) {
                return false;
            }
        }
        ResolvedType varargParamType = substituteTypeParams(ctor.getParam(fixedCount).getType(), ctorTypeParams);
        ResolvedType componentType = varargParamType.isArray()
                ? varargParamType.asArrayType().getComponentType()
                : varargParamType;
        for (int i = fixedCount; i < argCount; i++) {
            if (!isParamCompatible(componentType, argTypes.get(i), true)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isVariadicParam(ResolvedParameterDeclaration param) {
        try {
            return param.isVariadic();
        } catch (Exception | LinkageError e) {
            return false;
        }
    }

    private static boolean isParamCompatible(ResolvedType formal, ResolvedType actual, boolean allowBoxing) {
        if (formal == null || actual == null) {
            return false;
        }
        try {
            if (formal.isPrimitive() && actual.isPrimitive()) {
                return isPrimitiveWideningCompatible(actual.asPrimitive(), formal.asPrimitive());
            }
            if (formal.isPrimitive() != actual.isPrimitive()) {
                if (!allowBoxing) {
                    return false;
                }
                if (actual.isPrimitive()) {
                    ResolvedType boxed = boxPrimitive(actual.asPrimitive(), formal);
                    return boxed != null && isReferenceCompatible(formal, boxed);
                }
                com.github.javaparser.resolution.types.ResolvedPrimitiveType unboxed = unboxReference(actual);
                return unboxed != null && isPrimitiveWideningCompatible(unboxed, formal.asPrimitive());
            }
            return isReferenceCompatible(formal, actual);
        } catch (Exception | StackOverflowError | LinkageError e) {
            return false;
        }
    }

    private static boolean isReferenceCompatible(ResolvedType formal, ResolvedType actual) {
        if (formal.isTypeVariable()) {
            List<ResolvedTypeParameterDeclaration.Bound> bounds = formal.asTypeVariable().asTypeParameter().getBounds();
            if (bounds == null || bounds.isEmpty()) {
                return true;
            }
            for (ResolvedTypeParameterDeclaration.Bound b : bounds) {
                if (!b.getType().isAssignableBy(actual)) {
                    return false;
                }
            }
            return true;
        }
        if (formal.isAssignableBy(actual)) {
            return true;
        }
        if (formal.isReferenceType() && actual.isReferenceType()) {
            String fFqn = formal.asReferenceType().getQualifiedName();
            String aFqn = actual.asReferenceType().getQualifiedName();
            return "java.lang.Object".equals(fFqn) || Objects.equals(fFqn, aFqn);
        }
        return false;
    }

    private static ResolvedType boxPrimitive(
            com.github.javaparser.resolution.types.ResolvedPrimitiveType prim,
            ResolvedType hintFormal) {
        if (hintFormal == null || !hintFormal.isReferenceType()) {
            return null;
        }
        String boxFqn = switch (prim) {
            case BOOLEAN -> "java.lang.Boolean";
            case BYTE -> "java.lang.Byte";
            case SHORT -> "java.lang.Short";
            case CHAR -> "java.lang.Character";
            case INT -> "java.lang.Integer";
            case LONG -> "java.lang.Long";
            case FLOAT -> "java.lang.Float";
            case DOUBLE -> "java.lang.Double";
        };
        String fFqn = hintFormal.asReferenceType().getQualifiedName();
        if (boxFqn.equals(fFqn) || "java.lang.Object".equals(fFqn)
                || "java.io.Serializable".equals(fFqn) || "java.lang.Comparable".equals(fFqn)) {
            return hintFormal;
        }
        if ("java.lang.Number".equals(fFqn) && prim != com.github.javaparser.resolution.types.ResolvedPrimitiveType.BOOLEAN
                && prim != com.github.javaparser.resolution.types.ResolvedPrimitiveType.CHAR) {
            return hintFormal;
        }
        return null;
    }

    private static com.github.javaparser.resolution.types.ResolvedPrimitiveType unboxReference(ResolvedType actual) {
        if (!actual.isReferenceType()) {
            return null;
        }
        return switch (actual.asReferenceType().getQualifiedName()) {
            case "java.lang.Boolean" -> com.github.javaparser.resolution.types.ResolvedPrimitiveType.BOOLEAN;
            case "java.lang.Byte" -> com.github.javaparser.resolution.types.ResolvedPrimitiveType.BYTE;
            case "java.lang.Short" -> com.github.javaparser.resolution.types.ResolvedPrimitiveType.SHORT;
            case "java.lang.Character" -> com.github.javaparser.resolution.types.ResolvedPrimitiveType.CHAR;
            case "java.lang.Integer" -> com.github.javaparser.resolution.types.ResolvedPrimitiveType.INT;
            case "java.lang.Long" -> com.github.javaparser.resolution.types.ResolvedPrimitiveType.LONG;
            case "java.lang.Float" -> com.github.javaparser.resolution.types.ResolvedPrimitiveType.FLOAT;
            case "java.lang.Double" -> com.github.javaparser.resolution.types.ResolvedPrimitiveType.DOUBLE;
            default -> null;
        };
    }

    private static boolean isPrimitiveWideningCompatible(
            com.github.javaparser.resolution.types.ResolvedPrimitiveType from,
            com.github.javaparser.resolution.types.ResolvedPrimitiveType to) {
        if (from == to) {
            return true;
        }
        return switch (from) {
            case BYTE -> to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.SHORT
                    || to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.INT
                    || to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.LONG
                    || to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.FLOAT
                    || to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.DOUBLE;
            case SHORT, CHAR -> to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.INT
                    || to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.LONG
                    || to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.FLOAT
                    || to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.DOUBLE;
            case INT -> to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.LONG
                    || to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.FLOAT
                    || to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.DOUBLE;
            case LONG -> to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.FLOAT
                    || to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.DOUBLE;
            case FLOAT -> to == com.github.javaparser.resolution.types.ResolvedPrimitiveType.DOUBLE;
            default -> false;
        };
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
        } catch (Exception | StackOverflowError | LinkageError ignored) {
        }
        return null;
    }

    private String tryResolveTypeFqn(ClassOrInterfaceType type) {
        try {
            ResolvedType rt = type.resolve();
            if (rt.isReferenceType()) {
                return rt.asReferenceType().getQualifiedName();
            }
        } catch (Exception | StackOverflowError | LinkageError ignored) {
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
        } catch (Exception | StackOverflowError | LinkageError ignored) {
        }
        return false;
    }

    private boolean isPrivateMethod(ResolvedMethodDeclaration resolved) {
        try {
            return resolved.accessSpecifier() == com.github.javaparser.ast.AccessSpecifier.PRIVATE;
        } catch (Exception | StackOverflowError | LinkageError ignored) {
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
        } catch (Exception | StackOverflowError | LinkageError ignored) {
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

    // ── Compact Catalog & Deterministic Edge Construction ────

    private record SlimNode(
            String nodeId,
            String chunkId,
            String logicalId,
            String parentChunkId,
            String nodeType,
            String packageName,
            String className,
            String elementName,
            String identityKey,
            String filePath,
            int startLine,
            int endLine
    ) {
    }

    /**
     * Memory-compact structural node catalog for Stage 2 cross-file edge resolution.
     * Omits heavy metadata ({@code signature}, {@code superClass}, {@code interfaces}, {@code modifiers}),
     * skips non-structural {@code PACKAGE} nodes, retains a minimal {@code FIELD} projection strictly
     * in {@code byChunkId} for field-initializer source lookup, and interns repeated path/package/type strings.
     */
    public static final class SlimNodeCatalog {
        private Map<String, String> stringPool = new HashMap<>();
        final Map<String, List<SlimNode>> byChunkId = new HashMap<>();
        final Map<String, List<SlimNode>> byLogicalId = new HashMap<>();
        final Map<String, List<SlimNode>> typeNodesByFqn = new HashMap<>();
        final Map<String, List<SlimNode>> methodsByOwnerFqn = new HashMap<>();
        final Map<String, List<SlimNode>> callablesByOwnerAndKey = new HashMap<>();
        private int structuralNodeCount = 0;
        private boolean sorted = false;

        public static SlimNodeCatalog fromNodes(Collection<GraphNodeRecord> nodes) {
            SlimNodeCatalog catalog = new SlimNodeCatalog();
            if (nodes != null) {
                for (GraphNodeRecord n : nodes) {
                    catalog.addNode(n);
                }
            }
            catalog.finalizeIndex();
            return catalog;
        }

        public String intern(String value) {
            if (value == null) {
                return null;
            }
            if (stringPool == null) {
                return value;
            }
            return stringPool.computeIfAbsent(value, k -> k);
        }

        public void addNode(GraphNodeRecord node) {
            if (node == null || node.nodeId() == null || node.chunkId() == null) {
                return;
            }
            String type = node.nodeType();
            boolean isField = ChunkType.FIELD.name().equals(type);
            if (isField) {
                SlimNode compactField = new SlimNode(
                        node.nodeId(),
                        node.chunkId(),
                        null,
                        null,
                        intern(type),
                        intern(node.packageName()),
                        null,
                        null,
                        null,
                        intern(node.filePath()),
                        0,
                        0);
                byChunkId.computeIfAbsent(compactField.chunkId(), k -> new ArrayList<>(1)).add(compactField);
                structuralNodeCount++;
                sorted = false;
                return;
            }
            boolean isType = ChunkType.CLASS.name().equals(type)
                    || ChunkType.INTERFACE.name().equals(type)
                    || ChunkType.ENUM.name().equals(type)
                    || ChunkType.RECORD.name().equals(type);
            boolean isCallable = ChunkType.METHOD.name().equals(type)
                    || ChunkType.CONSTRUCTOR.name().equals(type)
                    || ChunkType.METHOD_FRAGMENT.name().equals(type);
            if (!isType && !isCallable) {
                return;
            }

            SlimNode slim = new SlimNode(
                    node.nodeId(),
                    node.chunkId(),
                    node.logicalId(),
                    node.parentChunkId(),
                    intern(type),
                    intern(node.packageName()),
                    intern(node.className()),
                    node.elementName(),
                    node.identityKey(),
                    intern(node.filePath()),
                    node.startLine(),
                    node.endLine());
            byChunkId.computeIfAbsent(slim.chunkId(), k -> new ArrayList<>(1)).add(slim);
            if (slim.logicalId() != null && !slim.logicalId().isBlank()) {
                byLogicalId.computeIfAbsent(slim.logicalId(), k -> new ArrayList<>(1)).add(slim);
            }
            if (isType) {
                String fqn = canonicalTypeFqnKey(extractOwnerFqnFromChunkIdStatic(slim.chunkId()));
                if (fqn != null) {
                    typeNodesByFqn.computeIfAbsent(intern(fqn), k -> new ArrayList<>(1)).add(slim);
                }
            } else {
                String ownerFqn = canonicalTypeFqnKey(extractOwnerFqnFromChunkIdStatic(slim.parentChunkId()));
                if (ownerFqn != null && slim.identityKey() != null && !slim.identityKey().isBlank()) {
                    String internedOwner = intern(ownerFqn);
                    String callableKind = extractCallableKindStatic(slim);
                    callablesByOwnerAndKey
                            .computeIfAbsent(internedOwner + "::" + callableKind + "::" + slim.identityKey(),
                                    k -> new ArrayList<>(1))
                            .add(slim);
                    if (ChunkType.METHOD.name().equals(callableKind)) {
                        methodsByOwnerFqn.computeIfAbsent(internedOwner, k -> new ArrayList<>(2)).add(slim);
                    }
                }
            }
            structuralNodeCount++;
            sorted = false;
        }

        public void finalizeIndex() {
            if (!sorted) {
                Comparator<SlimNode> order = Comparator
                        .comparing(SlimNode::chunkId)
                        .thenComparingInt(SlimNode::startLine);
                sortBuckets(byChunkId, order);
                sortBuckets(byLogicalId, order);
                sortBuckets(typeNodesByFqn, order);
                sortBuckets(methodsByOwnerFqn, order);
                sortBuckets(callablesByOwnerAndKey, order);
                sorted = true;
            }
            if (stringPool != null) {
                stringPool = null;
            }
        }

        public int size() {
            return structuralNodeCount;
        }

        public boolean isEmpty() {
            return structuralNodeCount == 0;
        }

        public void releaseMaps() {
            byChunkId.clear();
            byLogicalId.clear();
            typeNodesByFqn.clear();
            methodsByOwnerFqn.clear();
            callablesByOwnerAndKey.clear();
            stringPool = null;
        }

        private static void sortBuckets(Map<String, List<SlimNode>> map, Comparator<SlimNode> order) {
            for (List<SlimNode> bucket : map.values()) {
                if (bucket.size() > 1) {
                    bucket.sort(order);
                }
            }
        }

        SlimNode findCallableNode(String ownerFqn,
                                  String memberKind,
                                  String identityKey,
                                  String referenceFilePath,
                                  String referencePackage) {
            String canonicalOwner = canonicalTypeFqnKey(ownerFqn);
            if (canonicalOwner == null || identityKey == null) {
                return null;
            }
            List<SlimNode> list = callablesByOwnerAndKey.get(canonicalOwner + "::" + memberKind + "::" + identityKey);
            return pickScopedCandidate(list, referenceFilePath, referencePackage, false);
        }

        List<SlimNode> findMethodsForTypeNode(String ownerFqn, SlimNode ownerTypeNode) {
            String canonicalOwner = canonicalTypeFqnKey(ownerFqn);
            List<SlimNode> all = canonicalOwner == null
                    ? List.of()
                    : methodsByOwnerFqn.getOrDefault(canonicalOwner, List.of());
            if (all.isEmpty() || ownerTypeNode == null) {
                return all;
            }
            List<SlimNode> scoped = new ArrayList<>();
            String ownerChunkId = ownerTypeNode.chunkId();
            String ownerPath = DocumentIdGenerator.normalizeFilePath(ownerTypeNode.filePath());
            for (SlimNode m : all) {
                if (ownerChunkId != null && ownerChunkId.equals(m.parentChunkId())
                        && matchesObservationPath(m, ownerPath)) {
                    scoped.add(m);
                }
            }
            if (!scoped.isEmpty()) {
                return scoped;
            }
            for (SlimNode m : all) {
                if (matchesModuleContext(m, ownerTypeNode.filePath(), ownerTypeNode.packageName())) {
                    scoped.add(m);
                }
            }
            return scoped;
        }

        SlimNode findTypeNode(String fqn, String filePath) {
            String canonicalFqn = canonicalTypeFqnKey(fqn);
            List<SlimNode> list = canonicalFqn == null ? null : typeNodesByFqn.get(canonicalFqn);
            if (list == null || list.isEmpty()) {
                return null;
            }
            if (filePath == null || filePath.isBlank()) {
                return list.get(0);
            }
            String normPath = DocumentIdGenerator.normalizeFilePath(filePath);
            for (SlimNode node : list) {
                if (matchesObservationPath(node, normPath)) {
                    return node;
                }
            }
            return null;
        }

        SlimNode findTypeNodeForContext(String fqn, String referenceFilePath, String referencePackage) {
            String canonicalFqn = canonicalTypeFqnKey(fqn);
            List<SlimNode> list = canonicalFqn == null ? null : typeNodesByFqn.get(canonicalFqn);
            return pickScopedCandidate(list, referenceFilePath, referencePackage, false);
        }

        private static SlimNode pickScopedCandidate(List<SlimNode> list,
                                                    String referenceFilePath,
                                                    String referencePackage,
                                                    boolean allowFallbackAcrossModules) {
            if (list == null || list.isEmpty()) {
                return null;
            }
            if (list.size() == 1 || referenceFilePath == null || referenceFilePath.isBlank()) {
                return list.get(0);
            }
            String normRefPath = DocumentIdGenerator.normalizeFilePath(referenceFilePath);
            for (SlimNode node : list) {
                if (matchesObservationPath(node, normRefPath)) {
                    return node;
                }
            }
            String refModule = extractModulePrefix(normRefPath, referencePackage);
            if (refModule != null) {
                for (SlimNode node : list) {
                    String nodeModule = extractModulePrefix(
                            DocumentIdGenerator.normalizeFilePath(node.filePath()), node.packageName());
                    if (refModule.equals(nodeModule)) {
                        return node;
                    }
                }
            }
            return allowFallbackAcrossModules ? list.get(0) : null;
        }
    }

    private static String extractCallableKindStatic(SlimNode node) {
        String logical = firstNonBlank(node.logicalId(), node.chunkId());
        if (logical != null && logical.contains("::" + ChunkType.CONSTRUCTOR.name() + "::")) {
            return ChunkType.CONSTRUCTOR.name();
        }
        return ChunkType.METHOD.name();
    }

    private String extractOwnerFqnFromChunkId(String chunkId) {
        return extractOwnerFqnFromChunkIdStatic(chunkId);
    }

    private static String canonicalTypeFqnKey(String fqn) {
        if (fqn == null || fqn.isBlank()) {
            return null;
        }
        return fqn.trim().replace('$', '.');
    }

    /**
     * Preserves full {@code $}-delimited enclosing-type chains (e.g. {@code Alpha$Builder}) on
     * {@link GraphNodeRecord#className()} even when Stage 1 chunk metadata carries only the leaf
     * simple class name. Leaves already-qualified names, top-level types, and blank values intact.
     */
    static String resolveEnclosingClassName(String rawClassName,
                                            String packageName,
                                            String chunkId,
                                            String parentChunkId,
                                            String outerClassName) {
        if (rawClassName == null || rawClassName.isBlank()) {
            return rawClassName;
        }
        if (rawClassName.indexOf('$') >= 0) {
            return rawClassName;
        }
        String chunkOwner = firstNonBlank(
                extractOwnerFqnFromChunkIdStatic(chunkId),
                extractOwnerFqnFromChunkIdStatic(parentChunkId));
        if (chunkOwner != null && !chunkOwner.isBlank()) {
            String rel = chunkOwner.replace('$', '.');
            if (packageName != null && !packageName.isBlank() && rel.startsWith(packageName + ".")) {
                rel = rel.substring(packageName.length() + 1);
            }
            if (rel.endsWith("." + rawClassName)) {
                String prefix = rel.substring(0, rel.length() - rawClassName.length() - 1);
                String[] parts = prefix.split("\\.");
                List<String> enclosingTypes = new ArrayList<>();
                for (int i = parts.length - 1; i >= 0; i--) {
                    String part = parts[i];
                    if (part.isEmpty() || Character.isLowerCase(part.charAt(0))) {
                        break;
                    }
                    enclosingTypes.add(0, part);
                }
                if (!enclosingTypes.isEmpty()) {
                    return String.join("$", enclosingTypes) + "$" + rawClassName;
                }
            }
        }
        if (outerClassName != null && !outerClassName.isBlank()
                && !outerClassName.equals(rawClassName)
                && !rawClassName.contains(".")) {
            return outerClassName + "$" + rawClassName;
        }
        return rawClassName;
    }

    private static String extractOwnerFqnFromChunkIdStatic(String chunkId) {
        if (chunkId == null || chunkId.isBlank()) {
            return null;
        }
        int sep = chunkId.indexOf("::");
        return sep > 0 ? chunkId.substring(0, sep) : null;
    }

    private String resolveReceiverTypeFqn(Expression scope, String callerTypeFqn, String ownerFqn) {
        if (scope == null) {
            return firstNonBlank(callerTypeFqn, ownerFqn);
        }
        if (scope instanceof com.github.javaparser.ast.expr.SuperExpr) {
            return ownerFqn;
        }
        if (scope instanceof com.github.javaparser.ast.expr.ThisExpr) {
            return firstNonBlank(callerTypeFqn, ownerFqn);
        }
        try {
            ResolvedType scopeType = scope.calculateResolvedType();
            if (scopeType != null && scopeType.isReferenceType()) {
                return scopeType.asReferenceType().getQualifiedName();
            }
        } catch (Exception | StackOverflowError | LinkageError ignored) {
        }
        return ownerFqn;
    }

    private SlimNode resolveSourceNode(SlimNodeCatalog catalog, InvocationObservation inv) {
        String normInvPath = DocumentIdGenerator.normalizeFilePath(inv.filePath());
        for (SlimNode exact : catalog.byChunkId.getOrDefault(inv.sourceLogicalChunkId(), List.of())) {
            if (matchesObservationPath(exact, normInvPath)) {
                return exact;
            }
        }
        List<SlimNode> sameFileFragments = new ArrayList<>();
        for (SlimNode frag : catalog.byLogicalId.getOrDefault(inv.sourceLogicalChunkId(), List.of())) {
            if (matchesObservationPath(frag, normInvPath)) {
                sameFileFragments.add(frag);
            }
        }
        if (!sameFileFragments.isEmpty()) {
            if (inv.callLine() > 0) {
                for (SlimNode frag : sameFileFragments) {
                    if (frag.startLine() > 0 && frag.endLine() >= frag.startLine()
                            && inv.callLine() >= frag.startLine() && inv.callLine() <= frag.endLine()) {
                        return frag;
                    }
                }
            }
            return sameFileFragments.get(0);
        }
        for (SlimNode typeNode : catalog.typeNodesByFqn.getOrDefault(inv.sourceTypeFqn(), List.of())) {
            if (matchesObservationPath(typeNode, normInvPath)) {
                return typeNode;
            }
        }
        return null;
    }

    private static boolean matchesOverridePath(SlimNode node, OverrideRelationObservation rel) {
        if (rel == null || rel.filePath() == null || rel.filePath().isBlank()) {
            return true;
        }
        return matchesObservationPath(node, DocumentIdGenerator.normalizeFilePath(rel.filePath()));
    }

    private static boolean matchesModuleContext(SlimNode node, String refFilePath, String refPackage) {
        if (node == null) {
            return false;
        }
        if (refFilePath == null || refFilePath.isBlank()) {
            return true;
        }
        String normRefPath = DocumentIdGenerator.normalizeFilePath(refFilePath);
        if (matchesObservationPath(node, normRefPath)) {
            return true;
        }
        String nodePath = DocumentIdGenerator.normalizeFilePath(node.filePath());
        String refMod = extractModulePrefix(normRefPath, refPackage);
        String nodeMod = extractModulePrefix(nodePath, node.packageName());
        if (refMod != null && nodeMod != null) {
            return refMod.equals(nodeMod);
        }
        return false;
    }

    private static String extractModulePrefix(String normPath, String packageName) {
        if (normPath == null || normPath.isBlank()) {
            return null;
        }
        String p = normPath.replace('\\', '/').trim();
        for (String marker : List.of("/src/main/java/", "/src/test/java/", "/src/main/kotlin/", "/src/")) {
            int idx = p.indexOf(marker);
            if (idx >= 0) {
                return p.substring(0, idx);
            }
        }
        if (p.startsWith("src/main/java/") || p.startsWith("src/test/java/") || p.startsWith("src/")) {
            return "";
        }
        if (packageName != null && !packageName.isBlank()) {
            String pkgMarker = "/" + packageName.replace('.', '/') + "/";
            int idx = p.indexOf(pkgMarker);
            if (idx >= 0) {
                return p.substring(0, idx);
            }
            if (p.startsWith(packageName.replace('.', '/') + "/")) {
                return "";
            }
        }
        int lastSlash = p.lastIndexOf('/');
        return lastSlash >= 0 ? p.substring(0, lastSlash) : "";
    }

    private static boolean matchesObservationPath(SlimNode node, String normInvPath) {
        if (node == null) {
            return false;
        }
        String nodePath = DocumentIdGenerator.normalizeFilePath(node.filePath());
        if (normInvPath == null || normInvPath.isBlank()) {
            return nodePath == null || nodePath.isBlank();
        }
        return normInvPath.equals(nodePath);
    }

    private static Set<String> newBoundedEdgeIdSet(int maxCapacity) {
        int cap = Math.max(1, maxCapacity);
        return Collections.newSetFromMap(new LinkedHashMap<>(Math.min(cap, 256), 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > cap;
            }
        });
    }

    private static void emitEdge(Consumer<GraphEdgeRecord> sink,
                                 Set<String> seenEdgeIds,
                                 String repo,
                                 String gen,
                                 SlimNode source,
                                 SlimNode target,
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
        if (seenEdgeIds != null && !seenEdgeIds.add(edgeId)) {
            return;
        }
        sink.accept(new GraphEdgeRecord(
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
        } catch (Exception | StackOverflowError | LinkageError e) {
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
