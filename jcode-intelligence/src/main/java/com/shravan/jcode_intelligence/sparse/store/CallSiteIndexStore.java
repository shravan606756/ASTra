package com.shravan.jcode_intelligence.sparse.store;

import com.shravan.jcode_intelligence.model.calls.CallKind;
import com.shravan.jcode_intelligence.model.calls.CallSiteRecord;
import com.shravan.jcode_intelligence.model.calls.CallTarget;
import jakarta.annotation.PreDestroy;
import org.apache.lucene.analysis.core.KeywordAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Versioned, generation-locked Lucene store for indexed Java call sites, method references,
 * type hierarchies, and static Spring/DI usages.
 *
 * <p>Storage layout mirrors {@link LuceneGenerationStore}:
 * <pre>
 * &lt;baseDir&gt;/&lt;repositoryId&gt;/
 *   CURRENT                       (pointer to current gen-&lt;uuid&gt;)
 *   gen-&lt;uuid&gt;/                   (Lucene index + manifest.properties)
 *   stage-&lt;uuid&gt;/                 (temporary staging directory)
 * </pre>
 */
@Component
public class CallSiteIndexStore implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CallSiteIndexStore.class);

    public static final int SCHEMA_VERSION = 1;
    public static final int DEFAULT_MAX_RESULTS = 100;
    private static final int RETAINED_GENERATIONS = 2;
    private static final long CRASH_REMNANT_SWEEP_THRESHOLD_MS = 300_000L;
    private static final String CURRENT_FILE = "CURRENT";
    private static final String MANIFEST_FILE = "manifest.properties";
    private static final String LIST_DELIMITER = "\u001F";

    // Indexed exact-match Lucene field names
    private static final String F_ENTRY_TYPE = "entryType";
    private static final String F_KIND = "kind";
    private static final String F_REPO_ID = "repositoryId";
    private static final String F_GEN_ID = "generationId";
    private static final String F_REVISION = "revision";
    private static final String F_CALLER_FILE = "callerFilePath";
    private static final String F_CALL_LINE = "callLine";
    private static final String F_CALLER_START = "callerStartLine";
    private static final String F_CALLER_END = "callerEndLine";
    private static final String F_CALLER_PKG = "callerPackage";
    private static final String F_CALLER_CLASS = "callerClass";
    private static final String F_CALLER_METHOD = "callerMethod";
    private static final String F_CALLER_SIG = "callerSignature";
    private static final String F_CALLER_CHUNK_ID = "callerChunkId";
    private static final String F_IN_LAMBDA = "inLambda";
    private static final String F_RECURSIVE = "recursive";
    private static final String F_SNIPPET = "snippet";
    private static final String F_CALLEE_NAME = "calleeName";
    private static final String F_CALLEE_NAME_LOWER = "calleeNameLower";
    private static final String F_CALLEE_OWNER_FQN = "calleeOwnerFqn";
    private static final String F_CALLEE_OWNER_FQN_LOWER = "calleeOwnerFqnLower";
    private static final String F_CALLEE_OWNER_SIMPLE = "calleeOwnerSimple";
    private static final String F_CALLEE_OWNER_SIMPLE_LOWER = "calleeOwnerSimpleLower";
    private static final String F_CALLEE_SIG = "calleeSignature";
    private static final String F_CALLEE_PARAMS_SIMPLE = "calleeParamTypesSimple";
    private static final String F_CALLEE_PARAMS_FQN = "calleeParamTypesFqn";
    private static final String F_ARG_COUNT = "argCount";
    private static final String F_INTERFACE_TARGET = "interfaceTarget";
    private static final String F_RESOLVED = "resolved";
    private static final String F_RESOLUTION_NOTE = "resolutionNote";
    private static final String F_RECEIVER_EXPR = "receiverExpression";
    private static final String F_RECEIVER_EXPR_LOWER = "receiverExpressionLower";
    private static final String F_RECEIVER_TYPE_SIMPLE = "receiverTypeSimple";
    private static final String F_RECEIVER_TYPE_SIMPLE_LOWER = "receiverTypeSimpleLower";
    private static final String F_RECEIVER_TYPE_FQN = "receiverTypeFqn";
    private static final String F_RECEIVER_TYPE_FQN_LOWER = "receiverTypeFqnLower";
    private static final String F_SPRING_BEAN = "springBeanName";
    private static final String F_SPRING_BEAN_LOWER = "springBeanNameLower";
    private static final String F_SPRING_ANNOTATION = "springAnnotation";
    private static final String F_SPRING_VERIFIED = "springWiringVerified";
    private static final String F_SUPER_SIMPLE = "superTypeSimple";
    private static final String F_SUPER_SIMPLE_LOWER = "superTypeSimpleLower";
    private static final String F_SUPER_FQN = "superTypeFqn";
    private static final String F_SUPER_FQN_LOWER = "superTypeFqnLower";
    private static final String F_SUPER_SIMPLE_ALL = "superTypesSimpleAll";
    private static final String F_SUPER_FQN_ALL = "superTypesFqnAll";

    private final Path baseDir;
    private final LuceneGenerationStore luceneGenerationStore;
    private final ConcurrentMap<String, SearcherHolder> searcherCache = new ConcurrentHashMap<>();
    private final Set<StagingSession> activeStagingSessions = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, List<String>> publishedHistory = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Object> repoLocks = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    @Autowired
    public CallSiteIndexStore(
            @Value("${astra.indexing.call-sites.dir:data/call-sites}") String indexDir,
            @Autowired(required = false) LuceneGenerationStore luceneGenerationStore) {
        this(Path.of(indexDir), luceneGenerationStore);
    }

    public CallSiteIndexStore(Path baseDir) {
        this(baseDir, null);
    }

    public CallSiteIndexStore(Path baseDir, LuceneGenerationStore luceneGenerationStore) {
        this.baseDir = Objects.requireNonNull(baseDir, "baseDir must not be null");
        this.luceneGenerationStore = luceneGenerationStore;
    }

    public Path getBaseDir() {
        return baseDir;
    }

    public boolean hasIndex(String repositoryId) {
        if (!LuceneGenerationStore.isValidRepositoryId(repositoryId)) {
            return false;
        }
        String safeRepo = LuceneGenerationStore.validateRepositoryId(repositoryId);
        Path repoDir = baseDir.resolve(safeRepo);
        return Files.exists(repoDir.resolve(CURRENT_FILE));
    }

    // ── Lifecycle: Stage / Add / Publish / Discard / Delete ──

    public StagingSession stageGeneration(String repositoryId,
                                          String generationId,
                                          String sparseGenerationId,
                                          String revision) throws IOException {
        ensureOpen();
        String safeRepo = LuceneGenerationStore.validateRepositoryId(repositoryId);
        Path repoDir = baseDir.resolve(safeRepo);
        Files.createDirectories(repoDir);

        String resolvedGenId = (generationId == null || generationId.isBlank())
                ? UUID.randomUUID().toString()
                : generationId.trim();
        sweepOrphanStagingDirs(repoDir);

        Path stagingDir = repoDir.resolve("stage-" + resolvedGenId);
        if (Files.exists(stagingDir)) {
            deleteDirectoryRecursively(stagingDir);
        }
        Files.createDirectories(stagingDir);

        Directory dir = FSDirectory.open(stagingDir);
        IndexWriterConfig writerConfig = new IndexWriterConfig(new KeywordAnalyzer());
        writerConfig.setOpenMode(IndexWriterConfig.OpenMode.CREATE);
        IndexWriter writer = new IndexWriter(dir, writerConfig);

        StagingSession session = new StagingSession(
                safeRepo, resolvedGenId, sparseGenerationId, revision, repoDir, stagingDir, dir, writer);
        activeStagingSessions.add(session);
        return session;
    }

    public void addRecords(StagingSession session, List<CallSiteRecord> records) throws IOException {
        if (session == null || records == null || records.isEmpty()) {
            return;
        }
        ensureOpen();
        if (session.closed.get()) {
            throw new IllegalStateException("Call-site staging session already closed for " + session.repositoryId);
        }
        for (CallSiteRecord record : records) {
            if (record == null) {
                continue;
            }
            session.writer.addDocument(toDocument(record));
            session.recordCount.incrementAndGet();
        }
    }

    public void publishGeneration(StagingSession session) throws IOException {
        if (session == null) {
            return;
        }
        ensureOpen();
        if (!session.closed.compareAndSet(false, true)) {
            return;
        }
        try {
            Object lock = lockForRepo(session.repositoryId);
            synchronized (lock) {
                session.writer.commit();
                session.writer.close();
                session.directory.close();

                String targetGenDirName = "gen-" + session.generationId;
                Path targetGenDir = session.repoDir.resolve(targetGenDirName);
                if (Files.exists(targetGenDir)) {
                    deleteDirectoryRecursively(targetGenDir);
                }

                writeManifest(session.stagingDir, session);
                moveDirectory(session.stagingDir, targetGenDir);
                writeCurrentPointer(session.repoDir, targetGenDirName);
                invalidateSearcher(session.repositoryId);

                List<String> history = publishedHistory.computeIfAbsent(session.repositoryId, k -> new ArrayList<>());
                history.add(targetGenDirName);
                cleanupOldGenerations(session.repoDir, targetGenDirName, history);

                log.info("Published call-site generation {} for repo='{}' (records={}, schema={})",
                        session.generationId, session.repositoryId, session.recordCount.get(), SCHEMA_VERSION);
            }
        } finally {
            activeStagingSessions.remove(session);
        }
    }

    public void discardGeneration(StagingSession session) {
        if (session == null) {
            return;
        }
        activeStagingSessions.remove(session);
        session.closed.set(true);
        try {
            session.writer.close();
        } catch (Exception ignored) {
        }
        try {
            session.directory.close();
        } catch (Exception ignored) {
        }
        try {
            deleteDirectoryRecursively(session.stagingDir);
        } catch (IOException e) {
            log.warn("Failed to delete call-site staging dir {}: {}", session.stagingDir, e.getMessage());
        }
    }

    public boolean deleteRepositoryIndex(String repositoryId) {
        String safeRepo = LuceneGenerationStore.validateRepositoryId(repositoryId);
        Object lock = lockForRepo(safeRepo);
        synchronized (lock) {
            invalidateSearcher(safeRepo);
            publishedHistory.remove(safeRepo);
            Path repoDir = baseDir.resolve(safeRepo);
            boolean existed = Files.exists(repoDir);
            if (existed) {
                try {
                    deleteDirectoryRecursively(repoDir);
                } catch (IOException e) {
                    log.warn("Failed to delete call-site index for '{}': {}", safeRepo, e.getMessage());
                    return false;
                }
            }
            return existed;
        }
    }

    // ── Inspection & Generation Locking ──────────────────────

    public IndexInspection inspectRepository(String repositoryId) {
        return inspectRepository(repositoryId, null);
    }

    public IndexInspection inspectRepository(String repositoryId, Boolean knownInVectorStore) {
        if (closed.get()) {
            return new IndexInspection(IndexStatus.LOOKUP_FAILED, repositoryId, null, null, 0, null, 0,
                    "Call-site store is closed.");
        }
        String safeRepo;
        try {
            safeRepo = LuceneGenerationStore.validateRepositoryId(repositoryId);
        } catch (IllegalArgumentException e) {
            return new IndexInspection(IndexStatus.NOT_INDEXED, repositoryId, null, null, 0, null, 0, e.getMessage());
        }

        Path repoDir = baseDir.resolve(safeRepo);
        Path currentFile = repoDir.resolve(CURRENT_FILE);
        String liveSparseGen = safeGetSparseGeneration(safeRepo);
        boolean sparseExists = safeHasSparseIndex(safeRepo);
        boolean legacyHint = Boolean.TRUE.equals(knownInVectorStore) || sparseExists;

        if (!Files.exists(currentFile)) {
            if (legacyHint) {
                return new IndexInspection(
                        IndexStatus.LEGACY_INDEX,
                        safeRepo,
                        null,
                        liveSparseGen,
                        0,
                        null,
                        0,
                        "Repository '" + safeRepo + "' was indexed with a legacy schema before call-site indexing was added. Reindex the repository to build schema v" + SCHEMA_VERSION + " call sites."
                );
            }
            return new IndexInspection(
                    IndexStatus.NOT_INDEXED,
                    safeRepo,
                    null,
                    liveSparseGen,
                    0,
                    null,
                    0,
                    "Repository '" + safeRepo + "' is not indexed."
            );
        }

        try {
            String currentGenDirName = Files.readString(currentFile, StandardCharsets.UTF_8).trim();
            if (currentGenDirName.isEmpty()) {
                return legacyHint
                        ? new IndexInspection(IndexStatus.LEGACY_INDEX, safeRepo, null, liveSparseGen, 0, null, 0,
                        "Call-site index pointer is empty for '" + safeRepo + "'. Reindex the repository.")
                        : new IndexInspection(IndexStatus.NOT_INDEXED, safeRepo, null, liveSparseGen, 0, null, 0,
                        "Repository '" + safeRepo + "' has no active call-site generation.");
            }
            Path genDir = repoDir.resolve(currentGenDirName);
            Path manifestFile = genDir.resolve(MANIFEST_FILE);
            if (!Files.isDirectory(genDir) || !Files.exists(manifestFile)) {
                return new IndexInspection(
                        IndexStatus.LOOKUP_FAILED,
                        safeRepo,
                        currentGenDirName,
                        liveSparseGen,
                        0,
                        null,
                        0,
                        "Call-site index generation directory or manifest is missing for '" + safeRepo + "'."
                );
            }

            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(manifestFile)) {
                props.load(in);
            }
            int schemaVersion = Integer.parseInt(props.getProperty("schemaVersion", "0"));
            String generationId = props.getProperty("generationId", "");
            String manifestSparseGen = props.getProperty("sparseGenerationId", "");
            String revision = props.getProperty("revision", "");
            int recordCount = Integer.parseInt(props.getProperty("recordCount", "0"));

            if (schemaVersion != SCHEMA_VERSION) {
                return new IndexInspection(
                        IndexStatus.LEGACY_INDEX,
                        safeRepo,
                        generationId,
                        manifestSparseGen,
                        schemaVersion,
                        revision,
                        recordCount,
                        "Call-site index schema v" + schemaVersion + " for '" + safeRepo + "' does not match required schema v"
                                + SCHEMA_VERSION + ". Reindex the repository."
                );
            }

            if (luceneGenerationStore != null
                    && liveSparseGen != null
                    && !manifestSparseGen.isBlank()
                    && !liveSparseGen.equals(manifestSparseGen)) {
                return new IndexInspection(
                        IndexStatus.GENERATION_MISMATCH,
                        safeRepo,
                        generationId,
                        manifestSparseGen,
                        schemaVersion,
                        revision,
                        recordCount,
                        "Call-site index generation (" + manifestSparseGen + ") is out of sync with sparse index generation ("
                                + liveSparseGen + ") for '" + safeRepo + "'. Reindex the repository."
                );
            }

            // Verify searcher opens cleanly
            getOrOpenSearcher(safeRepo, currentGenDirName, genDir);

            return new IndexInspection(
                    IndexStatus.READY,
                    safeRepo,
                    generationId,
                    manifestSparseGen.isBlank() ? null : manifestSparseGen,
                    schemaVersion,
                    revision.isBlank() ? null : revision,
                    recordCount,
                    "Call-site index ready (schema v" + schemaVersion + ", generation " + generationId + ")."
            );
        } catch (Exception e) {
            log.warn("Call-site index inspection failed for '{}': {}", safeRepo, e.getMessage());
            return new IndexInspection(
                    IndexStatus.LOOKUP_FAILED,
                    safeRepo,
                    null,
                    liveSparseGen,
                    0,
                    null,
                    0,
                    "Call-site index lookup failed for '" + safeRepo + "': " + e.getMessage()
            );
        }
    }

    // ── Bounded Structured Lookup ─────────────────────────────

    public SearchResult search(String repositoryId, CallTarget target, int maxResults) {
        return search(repositoryId, target, maxResults, null);
    }

    public SearchResult search(String repositoryId, CallTarget target, int maxResults, Boolean knownInVectorStore) {
        Objects.requireNonNull(target, "target must not be null");
        int bound = maxResults > 0 ? Math.min(maxResults, 500) : DEFAULT_MAX_RESULTS;
        IndexInspection inspection = inspectRepository(repositoryId, knownInVectorStore);
        if (inspection.status() != IndexStatus.READY) {
            return SearchResult.unavailable(target, inspection);
        }

        try {
            String safeRepo = inspection.repositoryId();
            Path repoDir = baseDir.resolve(safeRepo);
            String currentGenDirName = Files.readString(repoDir.resolve(CURRENT_FILE), StandardCharsets.UTF_8).trim();
            SearcherHolder holder = getOrOpenSearcher(safeRepo, currentGenDirName, repoDir.resolve(currentGenDirName));
            holder.acquire();
            try {
                return executeSearch(holder.searcher, inspection, target, bound);
            } finally {
                holder.release();
            }
        } catch (Exception e) {
            log.warn("Call-site search failed for repo='{}', target='{}': {}", repositoryId, target.displayTarget(), e.getMessage());
            IndexInspection failed = new IndexInspection(
                    IndexStatus.LOOKUP_FAILED,
                    inspection.repositoryId(),
                    inspection.generationId(),
                    inspection.sparseGenerationId(),
                    inspection.schemaVersion(),
                    inspection.revision(),
                    inspection.recordCount(),
                    "Call-site lookup error: " + e.getMessage()
            );
            return SearchResult.unavailable(target, failed);
        }
    }

    private SearchResult executeSearch(IndexSearcher searcher,
                                       IndexInspection inspection,
                                       CallTarget target,
                                       int bound) throws IOException {
        int rawLimit = Math.max(bound * 4, 200);
        List<CallSiteRecord> rawCallCandidates = new ArrayList<>();
        List<CallSiteRecord> interfaceCandidates = new ArrayList<>();
        List<CallSiteRecord> methodReferences = new ArrayList<>();
        List<CallSiteRecord> unresolvedCandidates = new ArrayList<>();
        List<CallSiteRecord> springUsages = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();

        switch (target.kind()) {
            case METHOD -> searchMethodTarget(searcher, target, rawLimit, rawCallCandidates, springUsages);
            case QUALIFIED_METHOD -> searchQualifiedMethodTarget(
                    searcher, target, rawLimit, rawCallCandidates, interfaceCandidates, springUsages);
            case METHOD_REFERENCE -> searchMethodRefTarget(searcher, target, rawLimit, rawCallCandidates);
            case TYPE -> searchTypeTarget(searcher, target, rawLimit, rawCallCandidates, springUsages);
        }

        List<CallSiteRecord> confirmedCalls = new ArrayList<>();
        for (CallSiteRecord rec : rawCallCandidates) {
            if (!matchesCallTarget(rec, target, false)) {
                continue;
            }
            if (!seenKeys.add(dedupKey(rec))) {
                continue;
            }
            categorizeCallRecord(rec, target, confirmedCalls, interfaceCandidates, methodReferences, unresolvedCandidates);
        }

        // Also match declared Spring usages for unqualified/type/qualified targets
        List<CallSiteRecord> matchedSpring = new ArrayList<>();
        Set<String> springSeen = new HashSet<>();
        for (CallSiteRecord rec : springUsages) {
            if (!matchesSpringTarget(rec, target)) {
                continue;
            }
            if (springSeen.add(dedupKey(rec))) {
                matchedSpring.add(rec);
            }
        }

        // For lowercase bean identifiers (e.g. backupTaskExecutor), also surface calls on that injected bean receiver
        if (target.kind() == CallTarget.TargetKind.METHOD && !target.hasExplicitSignature() && !matchedSpring.isEmpty()) {
            Query beanReceiverCalls = new BooleanQuery.Builder()
                    .add(new TermQuery(new Term(F_ENTRY_TYPE, CallSiteRecord.ENTRY_CALL_SITE)), BooleanClause.Occur.MUST)
                    .add(new TermQuery(new Term(F_RECEIVER_EXPR_LOWER, target.methodName().toLowerCase(Locale.ROOT))), BooleanClause.Occur.MUST)
                    .build();
            for (CallSiteRecord rec : runQuery(searcher, beanReceiverCalls, rawLimit)) {
                if (springSeen.add(dedupKey(rec))) {
                    matchedSpring.add(withResolutionNote(rec,
                            "Call on bean/receiver expression '" + target.methodName() + "' (static inference)"));
                }
            }
        }

        // Deduplicate interface dispatch candidates separately (e.g. supertype queries)
        List<CallSiteRecord> finalInterface = new ArrayList<>();
        Set<String> ifaceSeen = new HashSet<>(seenKeys);
        for (CallSiteRecord rec : interfaceCandidates) {
            if (!ifaceSeen.add(dedupKey(rec))) {
                // Allow records already partitioned directly from rawCallCandidates if added to interfaceCandidates
                if (!confirmedCalls.contains(rec) && !methodReferences.contains(rec) && !unresolvedCandidates.contains(rec)) {
                    finalInterface.add(rec);
                }
            } else {
                finalInterface.add(rec);
            }
        }

        sortRecords(confirmedCalls);
        sortRecords(finalInterface);
        sortRecords(methodReferences);
        sortRecords(unresolvedCandidates);
        sortRecords(matchedSpring);

        int totalBeforeTruncation = confirmedCalls.size() + finalInterface.size()
                + methodReferences.size() + unresolvedCandidates.size() + matchedSpring.size();

        boolean truncated = false;
        if (confirmedCalls.size() > bound) {
            confirmedCalls = new ArrayList<>(confirmedCalls.subList(0, bound));
            truncated = true;
        }
        if (finalInterface.size() > bound) {
            finalInterface = new ArrayList<>(finalInterface.subList(0, bound));
            truncated = true;
        }
        if (methodReferences.size() > bound) {
            methodReferences = new ArrayList<>(methodReferences.subList(0, bound));
            truncated = true;
        }
        if (unresolvedCandidates.size() > bound) {
            unresolvedCandidates = new ArrayList<>(unresolvedCandidates.subList(0, bound));
            truncated = true;
        }
        if (matchedSpring.size() > bound) {
            matchedSpring = new ArrayList<>(matchedSpring.subList(0, bound));
            truncated = true;
        }

        return new SearchResult(
                inspection,
                target,
                List.copyOf(confirmedCalls),
                List.copyOf(finalInterface),
                List.copyOf(methodReferences),
                List.copyOf(unresolvedCandidates),
                List.copyOf(matchedSpring),
                totalBeforeTruncation,
                truncated
        );
    }

    private void searchMethodTarget(IndexSearcher searcher,
                                    CallTarget target,
                                    int rawLimit,
                                    List<CallSiteRecord> rawCallCandidates,
                                    List<CallSiteRecord> springUsages) throws IOException {
        String methodLower = target.methodName().toLowerCase(Locale.ROOT);
        Query callQuery = new BooleanQuery.Builder()
                .add(new TermQuery(new Term(F_ENTRY_TYPE, CallSiteRecord.ENTRY_CALL_SITE)), BooleanClause.Occur.MUST)
                .add(new TermQuery(new Term(F_CALLEE_NAME_LOWER, methodLower)), BooleanClause.Occur.MUST)
                .build();
        rawCallCandidates.addAll(runQuery(searcher, callQuery, rawLimit));

        Query springQuery = new BooleanQuery.Builder()
                .add(new TermQuery(new Term(F_ENTRY_TYPE, CallSiteRecord.ENTRY_SPRING_USAGE)), BooleanClause.Occur.MUST)
                .add(new BooleanQuery.Builder()
                        .add(new TermQuery(new Term(F_SPRING_BEAN_LOWER, methodLower)), BooleanClause.Occur.SHOULD)
                        .add(new TermQuery(new Term(F_CALLEE_NAME_LOWER, methodLower)), BooleanClause.Occur.SHOULD)
                        .build(), BooleanClause.Occur.MUST)
                .build();
        springUsages.addAll(runQuery(searcher, springQuery, rawLimit));
    }

    private void searchQualifiedMethodTarget(IndexSearcher searcher,
                                             CallTarget target,
                                             int rawLimit,
                                             List<CallSiteRecord> rawCallCandidates,
                                             List<CallSiteRecord> interfaceCandidates,
                                             List<CallSiteRecord> springUsages) throws IOException {
        String methodLower = target.methodName().toLowerCase(Locale.ROOT);
        String ownerLower = target.ownerType().toLowerCase(Locale.ROOT);
        String ownerSimpleLower = simpleTypeLower(ownerLower);
        boolean exactFqnRequested = target.ownerType().contains(".");

        // Direct calls matching method name (resolved and unresolved)
        Query callQuery = new BooleanQuery.Builder()
                .add(new TermQuery(new Term(F_ENTRY_TYPE, CallSiteRecord.ENTRY_CALL_SITE)), BooleanClause.Occur.MUST)
                .add(new TermQuery(new Term(F_CALLEE_NAME_LOWER, methodLower)), BooleanClause.Occur.MUST)
                .build();
        rawCallCandidates.addAll(runQuery(searcher, callQuery, rawLimit));

        // Hierarchy expansion: if searching ConcreteImpl.method, find calls via supertype/interface (Interface.method)
        Set<String> superTypes = findSupertypesFor(searcher, ownerLower, ownerSimpleLower, exactFqnRequested);
        if (!superTypes.isEmpty()) {
            for (CallSiteRecord rec : rawCallCandidates) {
                if (!rec.resolved() || !rec.interfaceTarget()) {
                    continue;
                }
                String recOwnerFqn = lower(rec.calleeOwnerFqn());
                String recOwnerSimple = lower(rec.calleeOwnerSimple());
                if ((superTypes.contains(recOwnerFqn) || superTypes.contains(recOwnerSimple))
                        && matchesSignature(rec, target)) {
                    interfaceCandidates.add(withResolutionNote(rec,
                            "Polymorphic/interface dispatch candidate via supertype " + rec.calleeOwnerSimple()
                                    + "." + rec.calleeName()));
                }
            }
        }

        // Also check subtype expansion when target is an interface/supertype and calls target a concrete subtype or vice versa
        Query springQuery = new BooleanQuery.Builder()
                .add(new TermQuery(new Term(F_ENTRY_TYPE, CallSiteRecord.ENTRY_SPRING_USAGE)), BooleanClause.Occur.MUST)
                .add(new TermQuery(new Term(F_CALLEE_NAME_LOWER, methodLower)), BooleanClause.Occur.MUST)
                .build();
        springUsages.addAll(runQuery(searcher, springQuery, rawLimit));
    }

    private void searchMethodRefTarget(IndexSearcher searcher,
                                       CallTarget target,
                                       int rawLimit,
                                       List<CallSiteRecord> rawCallCandidates) throws IOException {
        String methodLower = target.methodName().toLowerCase(Locale.ROOT);
        Query refQuery = new BooleanQuery.Builder()
                .add(new TermQuery(new Term(F_ENTRY_TYPE, CallSiteRecord.ENTRY_CALL_SITE)), BooleanClause.Occur.MUST)
                .add(new TermQuery(new Term(F_CALLEE_NAME_LOWER, methodLower)), BooleanClause.Occur.MUST)
                .add(new BooleanQuery.Builder()
                        .add(new TermQuery(new Term(F_KIND, CallKind.METHOD_REFERENCE.name())), BooleanClause.Occur.SHOULD)
                        .add(new TermQuery(new Term(F_KIND, CallKind.UNRESOLVED_METHOD_REFERENCE.name())), BooleanClause.Occur.SHOULD)
                        .build(), BooleanClause.Occur.MUST)
                .build();
        rawCallCandidates.addAll(runQuery(searcher, refQuery, rawLimit));
    }

    private void searchTypeTarget(IndexSearcher searcher,
                                  CallTarget target,
                                  int rawLimit,
                                  List<CallSiteRecord> rawCallCandidates,
                                  List<CallSiteRecord> springUsages) throws IOException {
        String ownerLower = target.ownerType().toLowerCase(Locale.ROOT);
        boolean exactFqn = target.ownerType().contains(".");
        String ownerField = exactFqn ? F_CALLEE_OWNER_FQN_LOWER : F_CALLEE_OWNER_SIMPLE_LOWER;
        String receiverField = exactFqn ? F_RECEIVER_TYPE_FQN_LOWER : F_RECEIVER_TYPE_SIMPLE_LOWER;

        Query callQuery = new BooleanQuery.Builder()
                .add(new TermQuery(new Term(F_ENTRY_TYPE, CallSiteRecord.ENTRY_CALL_SITE)), BooleanClause.Occur.MUST)
                .add(new BooleanQuery.Builder()
                        .add(new TermQuery(new Term(ownerField, ownerLower)), BooleanClause.Occur.SHOULD)
                        .add(new TermQuery(new Term(receiverField, ownerLower)), BooleanClause.Occur.SHOULD)
                        .build(), BooleanClause.Occur.MUST)
                .build();
        rawCallCandidates.addAll(runQuery(searcher, callQuery, rawLimit));

        Query springQuery = new BooleanQuery.Builder()
                .add(new TermQuery(new Term(F_ENTRY_TYPE, CallSiteRecord.ENTRY_SPRING_USAGE)), BooleanClause.Occur.MUST)
                .add(new BooleanQuery.Builder()
                        .add(new TermQuery(new Term(ownerField, ownerLower)), BooleanClause.Occur.SHOULD)
                        .add(new TermQuery(new Term(receiverField, ownerLower)), BooleanClause.Occur.SHOULD)
                        .add(new TermQuery(new Term(F_SPRING_BEAN_LOWER, ownerLower)), BooleanClause.Occur.SHOULD)
                        .build(), BooleanClause.Occur.MUST)
                .build();
        springUsages.addAll(runQuery(searcher, springQuery, rawLimit));
    }

    private Set<String> findSupertypesFor(IndexSearcher searcher,
                                          String ownerLower,
                                          String ownerSimpleLower,
                                          boolean exactFqn) throws IOException {
        String lookupField = exactFqn ? F_CALLEE_OWNER_FQN_LOWER : F_CALLEE_OWNER_SIMPLE_LOWER;
        String lookupVal = exactFqn ? ownerLower : ownerSimpleLower;
        Query q = new BooleanQuery.Builder()
                .add(new TermQuery(new Term(F_ENTRY_TYPE, CallSiteRecord.ENTRY_TYPE_HIERARCHY)), BooleanClause.Occur.MUST)
                .add(new TermQuery(new Term(lookupField, lookupVal)), BooleanClause.Occur.MUST)
                .build();
        Set<String> supers = new LinkedHashSet<>();
        for (CallSiteRecord rec : runQuery(searcher, q, 50)) {
            for (String s : rec.superTypesSimple()) {
                if (s != null && !s.isBlank()) {
                    supers.add(s.toLowerCase(Locale.ROOT));
                }
            }
            for (String f : rec.superTypesFqn()) {
                if (f != null && !f.isBlank()) {
                    supers.add(f.toLowerCase(Locale.ROOT));
                }
            }
        }
        return supers;
    }

    private void categorizeCallRecord(CallSiteRecord rec,
                                      CallTarget target,
                                      List<CallSiteRecord> confirmedCalls,
                                      List<CallSiteRecord> interfaceCandidates,
                                      List<CallSiteRecord> methodReferences,
                                      List<CallSiteRecord> unresolvedCandidates) {
        switch (rec.kind()) {
            case METHOD_CALL, CONSTRUCTOR_CALL -> confirmedCalls.add(rec);
            case INTERFACE_CALL -> interfaceCandidates.add(withResolutionNote(rec,
                    rec.resolutionNote() != null && !rec.resolutionNote().isBlank()
                            ? rec.resolutionNote()
                            : "Interface/polymorphic dispatch on " + formatOwnerMethod(rec)));
            case METHOD_REFERENCE -> {
                if (target.kind() == CallTarget.TargetKind.METHOD_REFERENCE
                        || target.kind() == CallTarget.TargetKind.METHOD
                        || target.kind() == CallTarget.TargetKind.QUALIFIED_METHOD
                        || target.kind() == CallTarget.TargetKind.TYPE) {
                    methodReferences.add(rec);
                }
            }
            case UNRESOLVED_CALL, UNRESOLVED_METHOD_REFERENCE -> unresolvedCandidates.add(rec);
            default -> {
                // SPRING_USAGE and TYPE_HIERARCHY are handled separately
            }
        }
    }

    private boolean matchesCallTarget(CallSiteRecord rec, CallTarget target, boolean viaSupertype) {
        if (target.kind() == CallTarget.TargetKind.TYPE) {
            return matchesOwnerOrReceiver(rec, target.ownerType(), false);
        }

        if (rec.calleeName() == null || !rec.calleeName().equals(target.methodName())) {
            // Allow case-insensitive match only if exact failed? No, Java method names are case-sensitive!
            return false;
        }

        if (target.kind() == CallTarget.TargetKind.METHOD_REFERENCE) {
            if (rec.kind() != CallKind.METHOD_REFERENCE && rec.kind() != CallKind.UNRESOLVED_METHOD_REFERENCE) {
                return false;
            }
        }

        if (target.isOwnerQualified() && !viaSupertype) {
            boolean resolvedOwnerMatch = matchesOwnerOrReceiver(rec, target.ownerType(), false);
            if (!resolvedOwnerMatch) {
                // For unresolved calls/method references, allow receiver type or receiver expression hint match
                if (!rec.resolved() && matchesUnresolvedOwnerHint(rec, target.ownerType())) {
                    return matchesSignature(rec, target);
                }
                return false;
            }
        }

        return matchesSignature(rec, target);
    }

    private boolean matchesSpringTarget(CallSiteRecord rec, CallTarget target) {
        String targetToken = target.kind() == CallTarget.TargetKind.TYPE
                ? target.ownerType()
                : target.methodName();
        if (targetToken == null || targetToken.isBlank()) {
            return false;
        }
        if (target.kind() == CallTarget.TargetKind.QUALIFIED_METHOD) {
            return matchesOwnerOrReceiver(rec, target.ownerType(), false)
                    && target.methodName().equals(rec.calleeName());
        }
        if (target.kind() == CallTarget.TargetKind.TYPE) {
            return matchesOwnerOrReceiver(rec, target.ownerType(), true);
        }
        String tokenLower = targetToken.toLowerCase(Locale.ROOT);
        boolean beanMatch = rec.springBeanName() != null
                && rec.springBeanName().toLowerCase(Locale.ROOT).equals(tokenLower);
        boolean factoryMethodMatch = targetToken.equals(rec.calleeName());
        return beanMatch || factoryMethodMatch;
    }

    private boolean matchesOwnerOrReceiver(CallSiteRecord rec, String requestedOwner, boolean allowBeanName) {
        if (requestedOwner == null || requestedOwner.isBlank()) {
            return true;
        }
        boolean fqnRequested = requestedOwner.contains(".");
        if (fqnRequested) {
            if (requestedOwner.equals(rec.calleeOwnerFqn()) || requestedOwner.equals(rec.receiverTypeFqn())) {
                return true;
            }
            return allowBeanName && requestedOwner.equalsIgnoreCase(rec.springBeanName());
        }
        if (requestedOwner.equals(rec.calleeOwnerSimple()) || requestedOwner.equals(rec.receiverTypeSimple())) {
            return true;
        }
        return allowBeanName && requestedOwner.equalsIgnoreCase(rec.springBeanName());
    }

    private boolean matchesUnresolvedOwnerHint(CallSiteRecord rec, String requestedOwner) {
        String simpleTarget = requestedOwner.contains(".")
                ? requestedOwner.substring(requestedOwner.lastIndexOf('.') + 1)
                : requestedOwner;
        if (simpleTarget.equals(rec.calleeOwnerSimple()) || simpleTarget.equals(rec.receiverTypeSimple())) {
            return true;
        }
        String expr = rec.receiverExpression();
        return expr != null && (expr.equals(simpleTarget) || expr.equals(requestedOwner)
                || expr.startsWith(simpleTarget + "."));
    }

    private boolean matchesSignature(CallSiteRecord rec, CallTarget target) {
        if (!target.hasExplicitSignature()) {
            return true;
        }
        List<String> expected = target.parameterTypes();
        if (!rec.resolved()) {
            // Unresolved call cannot confirm parameter types, only argument count can eliminate obvious mismatches
            return rec.argCount() < 0 || rec.argCount() == expected.size();
        }
        List<String> actualSimple = rec.calleeParamTypesSimple();
        List<String> actualFqn = rec.calleeParamTypesFqn();
        if (actualSimple.size() != expected.size()) {
            return false;
        }
        for (int i = 0; i < expected.size(); i++) {
            String exp = normalizeParamType(expected.get(i));
            String actS = normalizeParamType(actualSimple.get(i));
            String actF = i < actualFqn.size() ? normalizeParamType(actualFqn.get(i)) : actS;
            if (exp.contains(".")) {
                if (!exp.equals(actF)) {
                    return false;
                }
            } else {
                if (!exp.equals(actS)) {
                    return false;
                }
            }
        }
        return true;
    }

    private String normalizeParamType(String type) {
        if (type == null) {
            return "";
        }
        String t = type.trim();
        int genericIdx = t.indexOf('<');
        if (genericIdx >= 0) {
            t = t.substring(0, genericIdx);
        }
        return t.replaceAll("\\s+", "");
    }

    // ── Lucene Document Mapping ───────────────────────────────

    private Document toDocument(CallSiteRecord r) {
        Document doc = new Document();
        addExact(doc, F_ENTRY_TYPE, r.entryType());
        addExact(doc, F_KIND, r.kind().name());
        addExact(doc, F_REPO_ID, r.repositoryId());
        addExact(doc, F_GEN_ID, r.generationId());
        addOptionalExact(doc, F_REVISION, r.revision());

        addOptionalStored(doc, F_CALLER_FILE, r.callerFilePath());
        doc.add(new StoredField(F_CALL_LINE, r.callLine()));
        doc.add(new StoredField(F_CALLER_START, r.callerStartLine()));
        doc.add(new StoredField(F_CALLER_END, r.callerEndLine()));
        addOptionalStored(doc, F_CALLER_PKG, r.callerPackage());
        addOptionalStored(doc, F_CALLER_CLASS, r.callerClass());
        addOptionalStored(doc, F_CALLER_METHOD, r.callerMethod());
        addOptionalStored(doc, F_CALLER_SIG, r.callerSignature());
        addOptionalStored(doc, F_CALLER_CHUNK_ID, r.callerChunkId());
        doc.add(new StoredField(F_IN_LAMBDA, Boolean.toString(r.inLambda())));
        doc.add(new StoredField(F_RECURSIVE, Boolean.toString(r.recursive())));
        addOptionalStored(doc, F_SNIPPET, r.snippet());

        addDualExact(doc, F_CALLEE_NAME, F_CALLEE_NAME_LOWER, r.calleeName());
        addDualExact(doc, F_CALLEE_OWNER_FQN, F_CALLEE_OWNER_FQN_LOWER, r.calleeOwnerFqn());
        addDualExact(doc, F_CALLEE_OWNER_SIMPLE, F_CALLEE_OWNER_SIMPLE_LOWER, r.calleeOwnerSimple());
        addOptionalStored(doc, F_CALLEE_SIG, r.calleeSignature());
        addOptionalStored(doc, F_CALLEE_PARAMS_SIMPLE, joinList(r.calleeParamTypesSimple()));
        addOptionalStored(doc, F_CALLEE_PARAMS_FQN, joinList(r.calleeParamTypesFqn()));
        doc.add(new StoredField(F_ARG_COUNT, r.argCount()));
        doc.add(new StoredField(F_INTERFACE_TARGET, Boolean.toString(r.interfaceTarget())));
        doc.add(new StoredField(F_RESOLVED, Boolean.toString(r.resolved())));
        addOptionalStored(doc, F_RESOLUTION_NOTE, r.resolutionNote());

        addDualExact(doc, F_RECEIVER_EXPR, F_RECEIVER_EXPR_LOWER, r.receiverExpression());
        addDualExact(doc, F_RECEIVER_TYPE_SIMPLE, F_RECEIVER_TYPE_SIMPLE_LOWER, r.receiverTypeSimple());
        addDualExact(doc, F_RECEIVER_TYPE_FQN, F_RECEIVER_TYPE_FQN_LOWER, r.receiverTypeFqn());

        addDualExact(doc, F_SPRING_BEAN, F_SPRING_BEAN_LOWER, r.springBeanName());
        addOptionalStored(doc, F_SPRING_ANNOTATION, r.springAnnotation());
        doc.add(new StoredField(F_SPRING_VERIFIED, Boolean.toString(r.springWiringVerified())));

        for (String s : r.superTypesSimple()) {
            addDualExact(doc, F_SUPER_SIMPLE, F_SUPER_SIMPLE_LOWER, s);
        }
        for (String f : r.superTypesFqn()) {
            addDualExact(doc, F_SUPER_FQN, F_SUPER_FQN_LOWER, f);
        }
        addOptionalStored(doc, F_SUPER_SIMPLE_ALL, joinList(r.superTypesSimple()));
        addOptionalStored(doc, F_SUPER_FQN_ALL, joinList(r.superTypesFqn()));
        return doc;
    }

    private CallSiteRecord fromDocument(Document doc) {
        return new CallSiteRecord(
                doc.get(F_ENTRY_TYPE),
                CallKind.valueOf(doc.get(F_KIND)),
                doc.get(F_REPO_ID),
                doc.get(F_GEN_ID),
                doc.get(F_REVISION),
                doc.get(F_CALLER_FILE),
                getInt(doc, F_CALL_LINE, -1),
                getInt(doc, F_CALLER_START, -1),
                getInt(doc, F_CALLER_END, -1),
                doc.get(F_CALLER_PKG),
                doc.get(F_CALLER_CLASS),
                doc.get(F_CALLER_METHOD),
                doc.get(F_CALLER_SIG),
                doc.get(F_CALLER_CHUNK_ID),
                Boolean.parseBoolean(doc.get(F_IN_LAMBDA)),
                Boolean.parseBoolean(doc.get(F_RECURSIVE)),
                doc.get(F_SNIPPET),
                doc.get(F_CALLEE_NAME),
                doc.get(F_CALLEE_OWNER_FQN),
                doc.get(F_CALLEE_OWNER_SIMPLE),
                doc.get(F_CALLEE_SIG),
                splitList(doc.get(F_CALLEE_PARAMS_SIMPLE)),
                splitList(doc.get(F_CALLEE_PARAMS_FQN)),
                getInt(doc, F_ARG_COUNT, -1),
                Boolean.parseBoolean(doc.get(F_INTERFACE_TARGET)),
                Boolean.parseBoolean(doc.get(F_RESOLVED)),
                doc.get(F_RESOLUTION_NOTE),
                doc.get(F_RECEIVER_EXPR),
                doc.get(F_RECEIVER_TYPE_SIMPLE),
                doc.get(F_RECEIVER_TYPE_FQN),
                doc.get(F_SPRING_BEAN),
                doc.get(F_SPRING_ANNOTATION),
                Boolean.parseBoolean(doc.get(F_SPRING_VERIFIED)),
                splitList(doc.get(F_SUPER_SIMPLE_ALL)),
                splitList(doc.get(F_SUPER_FQN_ALL))
        );
    }

    private List<CallSiteRecord> runQuery(IndexSearcher searcher, Query query, int limit) throws IOException {
        TopDocs topDocs = searcher.search(query, Math.max(1, limit));
        List<CallSiteRecord> results = new ArrayList<>(topDocs.scoreDocs.length);
        for (ScoreDoc sd : topDocs.scoreDocs) {
            Document doc = searcher.storedFields().document(sd.doc);
            results.add(fromDocument(doc));
        }
        return results;
    }

    // ── Helpers & Lifecycle Utilities ─────────────────────────

    private void writeManifest(Path dir, StagingSession session) throws IOException {
        Properties props = new Properties();
        props.setProperty("schemaVersion", Integer.toString(SCHEMA_VERSION));
        props.setProperty("repositoryId", session.repositoryId);
        props.setProperty("generationId", session.generationId);
        props.setProperty("sparseGenerationId", session.sparseGenerationId == null ? "" : session.sparseGenerationId);
        props.setProperty("revision", session.revision == null ? "" : session.revision);
        props.setProperty("recordCount", Integer.toString(session.recordCount.get()));
        props.setProperty("createdAtEpochMs", Long.toString(System.currentTimeMillis()));
        Path manifestFile = dir.resolve(MANIFEST_FILE);
        try (OutputStream out = Files.newOutputStream(manifestFile)) {
            props.store(out, "ASTra call-site index manifest");
        }
    }

    private void writeCurrentPointer(Path repoDir, String genDirName) throws IOException {
        Path tmp = repoDir.resolve("CURRENT.tmp." + UUID.randomUUID());
        Path target = repoDir.resolve(CURRENT_FILE);
        Files.writeString(tmp, genDirName, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void moveDirectory(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void cleanupOldGenerations(Path repoDir, String activeGenDirName, List<String> history) {
        Set<String> keep = new HashSet<>();
        keep.add(activeGenDirName);
        for (int i = history.size() - 1; i >= 0 && keep.size() < RETAINED_GENERATIONS; i--) {
            keep.add(history.get(i));
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(repoDir, "gen-*")) {
            for (Path candidate : stream) {
                String name = candidate.getFileName().toString();
                if (!keep.contains(name)) {
                    try {
                        deleteDirectoryRecursively(candidate);
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void sweepOrphanStagingDirs(Path repoDir) {
        long cutoff = System.currentTimeMillis() - CRASH_REMNANT_SWEEP_THRESHOLD_MS;
        Set<Path> activePaths = new HashSet<>();
        for (StagingSession s : activeStagingSessions) {
            activePaths.add(s.stagingDir.toAbsolutePath().normalize());
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(repoDir, "stage-*")) {
            for (Path candidate : stream) {
                Path normalized = candidate.toAbsolutePath().normalize();
                if (activePaths.contains(normalized)) {
                    continue;
                }
                long modified = Files.getLastModifiedTime(candidate).toMillis();
                if (modified < cutoff) {
                    deleteDirectoryRecursively(candidate);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private SearcherHolder getOrOpenSearcher(String repoId, String genDirName, Path genDir) throws IOException {
        SearcherHolder existing = searcherCache.get(repoId);
        if (existing != null && existing.generationDirName.equals(genDirName) && !existing.retired.get()) {
            return existing;
        }
        Object lock = lockForRepo(repoId);
        synchronized (lock) {
            existing = searcherCache.get(repoId);
            if (existing != null && existing.generationDirName.equals(genDirName) && !existing.retired.get()) {
                return existing;
            }
            Directory dir = FSDirectory.open(genDir);
            DirectoryReader reader = DirectoryReader.open(dir);
            IndexSearcher searcher = new IndexSearcher(reader);
            SearcherHolder next = new SearcherHolder(genDirName, dir, reader, searcher);
            searcherCache.put(repoId, next);
            if (existing != null) {
                existing.retire();
            }
            return next;
        }
    }

    private void invalidateSearcher(String repoId) {
        SearcherHolder holder = searcherCache.remove(repoId);
        if (holder != null) {
            holder.retire();
        }
    }

    private String safeGetSparseGeneration(String repoId) {
        if (luceneGenerationStore == null) {
            return null;
        }
        try {
            return luceneGenerationStore.getCurrentGeneration(repoId).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private boolean safeHasSparseIndex(String repoId) {
        if (luceneGenerationStore == null) {
            return false;
        }
        try {
            return luceneGenerationStore.hasIndex(repoId) || luceneGenerationStore.isGenerationReady(repoId);
        } catch (Exception e) {
            return false;
        }
    }

    private Object lockForRepo(String repoId) {
        return repoLocks.computeIfAbsent(repoId, k -> new Object());
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new AlreadyClosedException("CallSiteIndexStore is closed");
        }
    }

    @PreDestroy
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (StagingSession s : new ArrayList<>(activeStagingSessions)) {
            discardGeneration(s);
        }
        for (SearcherHolder holder : searcherCache.values()) {
            holder.retire();
        }
        searcherCache.clear();
    }

    private static void deleteDirectoryRecursively(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                Files.deleteIfExists(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void addExact(Document doc, String field, String value) {
        if (value != null) {
            doc.add(new StringField(field, value, Field.Store.YES));
        }
    }

    private static void addOptionalExact(Document doc, String field, String value) {
        if (value != null && !value.isEmpty()) {
            doc.add(new StringField(field, value, Field.Store.YES));
        }
    }

    private static void addOptionalStored(Document doc, String field, String value) {
        if (value != null && !value.isEmpty()) {
            doc.add(new StoredField(field, value));
        }
    }

    private static void addDualExact(Document doc, String exactField, String lowerField, String value) {
        if (value != null && !value.isEmpty()) {
            doc.add(new StringField(exactField, value, Field.Store.YES));
            doc.add(new StringField(lowerField, value.toLowerCase(Locale.ROOT), Field.Store.NO));
        }
    }

    private static int getInt(Document doc, String field, int defaultVal) {
        org.apache.lucene.index.IndexableField f = doc.getField(field);
        if (f == null || f.numericValue() == null) {
            return defaultVal;
        }
        return f.numericValue().intValue();
    }

    private static String joinList(List<String> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        return String.join(LIST_DELIMITER, items);
    }

    private static List<String> splitList(String raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        String[] parts = raw.split(LIST_DELIMITER, -1);
        List<String> list = new ArrayList<>(parts.length);
        for (String p : parts) {
            if (!p.isEmpty()) {
                list.add(p);
            }
        }
        return List.copyOf(list);
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    private static String simpleTypeLower(String name) {
        int idx = name.lastIndexOf('.');
        return idx >= 0 ? name.substring(idx + 1) : name;
    }

    private static String dedupKey(CallSiteRecord r) {
        return r.entryType() + "|" + r.kind() + "|" + r.callerFilePath() + "|"
                + r.callLine() + "|" + r.calleeOwnerFqn() + "|" + r.calleeSignature() + "|"
                + r.springBeanName() + "|" + r.snippet();
    }

    private static String formatOwnerMethod(CallSiteRecord r) {
        if (r.calleeOwnerSimple() != null && !r.calleeOwnerSimple().isBlank()) {
            return r.calleeOwnerSimple() + "." + r.calleeName();
        }
        return r.calleeName() != null ? r.calleeName() : "<unknown>";
    }

    private static CallSiteRecord withResolutionNote(CallSiteRecord r, String note) {
        return new CallSiteRecord(
                r.entryType(), r.kind(), r.repositoryId(), r.generationId(), r.revision(),
                r.callerFilePath(), r.callLine(), r.callerStartLine(), r.callerEndLine(),
                r.callerPackage(), r.callerClass(), r.callerMethod(), r.callerSignature(), r.callerChunkId(),
                r.inLambda(), r.recursive(), r.snippet(),
                r.calleeName(), r.calleeOwnerFqn(), r.calleeOwnerSimple(), r.calleeSignature(),
                r.calleeParamTypesSimple(), r.calleeParamTypesFqn(), r.argCount(),
                r.interfaceTarget(), r.resolved(), note,
                r.receiverExpression(), r.receiverTypeSimple(), r.receiverTypeFqn(),
                r.springBeanName(), r.springAnnotation(), r.springWiringVerified(),
                r.superTypesSimple(), r.superTypesFqn()
        );
    }

    private static void sortRecords(List<CallSiteRecord> list) {
        list.sort(Comparator
                .comparing((CallSiteRecord r) -> r.callerFilePath() == null ? "" : r.callerFilePath())
                .thenComparingInt(CallSiteRecord::callLine)
                .thenComparing(r -> r.callerMethod() == null ? "" : r.callerMethod())
                .thenComparing(r -> r.snippet() == null ? "" : r.snippet()));
    }

    // ── Public Value Types ────────────────────────────────────

    public enum IndexStatus {
        READY,
        LEGACY_INDEX,
        GENERATION_MISMATCH,
        NOT_INDEXED,
        LOOKUP_FAILED
    }

    public record IndexInspection(
            IndexStatus status,
            String repositoryId,
            String generationId,
            String sparseGenerationId,
            int schemaVersion,
            String revision,
            int recordCount,
            String message
    ) {
        public boolean isReady() {
            return status == IndexStatus.READY;
        }
    }

    public record SearchResult(
            IndexInspection inspection,
            CallTarget target,
            List<CallSiteRecord> confirmedCalls,
            List<CallSiteRecord> interfaceDispatchCandidates,
            List<CallSiteRecord> methodReferences,
            List<CallSiteRecord> unresolvedCandidates,
            List<CallSiteRecord> relatedSpringUsages,
            int totalMatches,
            boolean truncated
    ) {
        public static SearchResult unavailable(CallTarget target, IndexInspection inspection) {
            return new SearchResult(inspection, target, List.of(), List.of(), List.of(), List.of(), List.of(), 0, false);
        }

        public boolean isEmpty() {
            return confirmedCalls.isEmpty()
                    && interfaceDispatchCandidates.isEmpty()
                    && methodReferences.isEmpty()
                    && unresolvedCandidates.isEmpty()
                    && relatedSpringUsages.isEmpty();
        }
    }

    public static final class StagingSession {
        private final String repositoryId;
        private final String generationId;
        private final String sparseGenerationId;
        private final String revision;
        private final Path repoDir;
        private final Path stagingDir;
        private final Directory directory;
        private final IndexWriter writer;
        private final AtomicInteger recordCount = new AtomicInteger(0);
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private StagingSession(String repositoryId,
                               String generationId,
                               String sparseGenerationId,
                               String revision,
                               Path repoDir,
                               Path stagingDir,
                               Directory directory,
                               IndexWriter writer) {
            this.repositoryId = repositoryId;
            this.generationId = generationId;
            this.sparseGenerationId = sparseGenerationId;
            this.revision = revision;
            this.repoDir = repoDir;
            this.stagingDir = stagingDir;
            this.directory = directory;
            this.writer = writer;
        }

        public String getRepositoryId() {
            return repositoryId;
        }

        public String getGenerationId() {
            return generationId;
        }

        public int getRecordCount() {
            return recordCount.get();
        }
    }

    private static final class SearcherHolder {
        private final String generationDirName;
        private final Directory directory;
        private final DirectoryReader reader;
        private final IndexSearcher searcher;
        private final AtomicInteger activeQueries = new AtomicInteger(0);
        private final AtomicBoolean retired = new AtomicBoolean(false);
        private final AtomicBoolean resourcesClosed = new AtomicBoolean(false);

        private SearcherHolder(String generationDirName,
                               Directory directory,
                               DirectoryReader reader,
                               IndexSearcher searcher) {
            this.generationDirName = generationDirName;
            this.directory = directory;
            this.reader = reader;
            this.searcher = searcher;
        }

        private void acquire() {
            if (retired.get()) {
                throw new IllegalStateException("Searcher retired");
            }
            activeQueries.incrementAndGet();
        }

        private void release() {
            if (activeQueries.decrementAndGet() == 0 && retired.get()) {
                closeResources();
            }
        }

        private void retire() {
            retired.set(true);
            if (activeQueries.get() == 0) {
                closeResources();
            }
        }

        private void closeResources() {
            if (resourcesClosed.compareAndSet(false, true)) {
                try {
                    reader.close();
                } catch (IOException ignored) {
                }
                try {
                    directory.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
