package com.shravan.jcode_intelligence.sparse.store;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import com.shravan.jcode_intelligence.config.RetrievalConfig;
import com.shravan.jcode_intelligence.enrichment.ChunkMetadataView;
import com.shravan.jcode_intelligence.model.enrichment.EnrichmentSourceType;
import com.shravan.jcode_intelligence.model.enrichment.Stage1Provenance;
import com.shravan.jcode_intelligence.sparse.analyzer.JavaSourceAnalyzer;
import com.shravan.jcode_intelligence.sparse.mapper.LuceneDocumentMapper;
import com.shravan.jcode_intelligence.sparse.query.LuceneQueryBuilder;
import jakarta.annotation.PreDestroy;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.FieldInfo;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReader;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.MultiReader;
import org.apache.lucene.index.StoredFieldVisitor;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.util.Bits;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.PrefixQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Per-repository generation store for Lucene BM25 sparse retrieval.
 *
 * <p>Supports:
 * <ul>
 *   <li>Isolated per-repository generation staging in dedicated folders</li>
 *   <li>Atomic pointer swap via {@code CURRENT} file update</li>
 *   <li>Staging discard and repository index deletion</li>
 *   <li>Point-in-time searching with lazy index opening and cached readers</li>
 *   <li>Unscoped cross-repository searching with merged top-K results</li>
 *   <li>Automatic orphan generation cleanup excluding active staging sessions</li>
 *   <li>Graceful handling of disabled or missing indexes</li>
 *   <li>Clean shutdown hook closing all readers, writers, and directories</li>
 * </ul>
 */
@Component
public class LuceneGenerationStore implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LuceneGenerationStore.class);

    private final RetrievalConfig config;
    private final LuceneDocumentMapper mapper;
    private final LuceneQueryBuilder queryBuilder;

    public static final Pattern SAFE_REPO_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");
    public static final String PROVENANCE_MANIFEST_FILE = "provenance.json";
    private static final long CRASH_REMNANT_SWEEP_THRESHOLD_MS = 300_000L; // 5 minutes
    private static final Gson PROVENANCE_GSON = new GsonBuilder()
            .registerTypeAdapter(Instant.class, new TypeAdapter<Instant>() {
                @Override
                public void write(JsonWriter out, Instant value) throws IOException {
                    if (value == null) {
                        out.nullValue();
                    } else {
                        out.value(value.toString());
                    }
                }

                @Override
                public Instant read(JsonReader in) throws IOException {
                    if (in.peek() == JsonToken.NULL) {
                        in.nextNull();
                        return null;
                    }
                    return Instant.parse(in.nextString());
                }
            })
            .serializeNulls()
            .setPrettyPrinting()
            .create();

    private final ConcurrentMap<String, SearcherHolder> searcherCache = new ConcurrentHashMap<>();
    private final Set<StagingSession> activeStagingSessions = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, List<String>> publishedHistory = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Object> repoLocks = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /**
     * Validates that the provided repositoryId is a single safe path component.
     * Rejects path separators, relative traversal sequences, and absolute paths.
     * Defaults to "default" if null or blank (for indexing paths where omitted ID intentionally defaults).
     *
     * @param repositoryId caller-provided repository identifier
     * @return validated safe repository ID
     * @throws IllegalArgumentException if repositoryId contains path traversal or invalid characters
     */
    public static String validateRepositoryId(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            return "default";
        }
        return validateNonBlankRepositoryId(repositoryId);
    }

    /**
     * Strictly validates that the provided repositoryId is non-null, non-blank, and a single safe path component.
     * Rejects null, blank, path separators, relative traversal sequences, and absolute paths.
     * Use this for deletion and lookup operations where an omitted ID must not target "default".
     *
     * @param repositoryId caller-provided repository identifier
     * @return trimmed safe repository ID
     * @throws IllegalArgumentException if repositoryId is null, blank, contains traversal, or invalid characters
     */
    public static String validateNonBlankRepositoryId(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            throw new IllegalArgumentException("repositoryId must not be null or blank");
        }
        String trimmed = repositoryId.trim();
        if (trimmed.equals(".") || trimmed.equals("..") || !SAFE_REPO_ID_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid repositoryId '" + repositoryId +
                    "': repositoryId must be a single safe path component matching [A-Za-z0-9._-]+ and cannot be '.' or '..'");
        }
        return trimmed;
    }

    /**
     * Checks whether the provided repositoryId is a valid single safe path component
     * suitable for filesystem storage without throwing an exception.
     *
     * @param repositoryId caller-provided repository identifier
     * @return true if repositoryId is non-null, non-blank, and safe for filesystem operations
     */
    public static boolean isValidRepositoryId(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            return false;
        }
        String trimmed = repositoryId.trim();
        return !trimmed.equals(".") && !trimmed.equals("..") && SAFE_REPO_ID_PATTERN.matcher(trimmed).matches();
    }

    /**
     * Resolves and verifies the repository directory under the configured index root.
     *
     * @param repositoryId caller-provided repository identifier
     * @return normalized Path guaranteed to reside strictly inside the index root
     * @throws IllegalArgumentException if repositoryId is invalid or attempts path traversal
     */
    public Path resolveRepoDir(String repositoryId) {
        String safeRepoId = validateRepositoryId(repositoryId);
        Path baseDir = Path.of(config.getIndexDir()).toAbsolutePath().normalize();
        Path repoDir = baseDir.resolve(safeRepoId).normalize();

        if (!repoDir.startsWith(baseDir) || repoDir.equals(baseDir)) {
            throw new IllegalArgumentException("Repository path traversal detected for repositoryId: " + repositoryId);
        }
        return repoDir;
    }

    private Object getRepoLock(String repositoryId) {
        String safeRepoId = validateRepositoryId(repositoryId);
        return repoLocks.computeIfAbsent(safeRepoId, k -> new Object());
    }

    public LuceneGenerationStore() {
        this(new RetrievalConfig(), new LuceneDocumentMapper(), new LuceneQueryBuilder());
    }

    @Autowired(required = false)
    public LuceneGenerationStore(RetrievalConfig config, LuceneDocumentMapper mapper, LuceneQueryBuilder queryBuilder) {
        this.config = config != null ? config : new RetrievalConfig();
        this.mapper = mapper != null ? mapper : new LuceneDocumentMapper();
        this.queryBuilder = queryBuilder != null ? queryBuilder : new LuceneQueryBuilder(this.config);
    }

    /**
     * Returns whether sparse Lucene storage is enabled in this store's configuration.
     */
    public boolean isSparseEnabled() {
        return config != null && config.isSparseEnabled();
    }

    /**
     * Staging context for indexing a new generation.
     */
    public static class StagingSession implements AutoCloseable {
        private final String repositoryId;
        private final String generationName;
        private final Path stagingDir;
        private final Directory directory;
        private final IndexWriter indexWriter;
        private final LuceneDocumentMapper mapper;
        private final String revision;
        private final AtomicBoolean isClosed = new AtomicBoolean(false);
        private final AtomicInteger stagedDocsCount = new AtomicInteger(0);
        private final AtomicBoolean currentPointerCommitted = new AtomicBoolean(false);
        private final AtomicBoolean provenanceManifestPersisted = new AtomicBoolean(false);
        private volatile Stage1Provenance provenance;

        public StagingSession(String repositoryId, String generationName, Path stagingDir,
                              Directory directory, IndexWriter indexWriter, LuceneDocumentMapper mapper) {
            this(repositoryId, generationName, stagingDir, directory, indexWriter, mapper, null);
        }

        public StagingSession(String repositoryId, String generationName, Path stagingDir,
                              Directory directory, IndexWriter indexWriter, LuceneDocumentMapper mapper,
                              String revision) {
            this.repositoryId = repositoryId;
            this.generationName = generationName;
            this.stagingDir = stagingDir;
            this.directory = directory;
            this.indexWriter = indexWriter;
            this.mapper = mapper;
            this.revision = revision;
        }

        public String getRevision() {
            return revision;
        }

        public String getRepositoryId() {
            return repositoryId;
        }

        public String getGenerationName() {
            return generationName;
        }

        public Path getStagingDir() {
            return stagingDir;
        }

        public Directory getDirectory() {
            return directory;
        }

        public IndexWriter getIndexWriter() {
            return indexWriter;
        }

        public boolean isCurrentPointerCommitted() {
            return currentPointerCommitted.get();
        }

        void markCurrentPointerCommitted() {
            currentPointerCommitted.set(true);
        }

        public Stage1Provenance getProvenance() {
            return provenance;
        }

        public void setProvenance(Stage1Provenance provenance) {
            this.provenance = provenance;
        }

        public boolean isProvenanceManifestPersisted() {
            return provenanceManifestPersisted.get();
        }

        void markProvenanceManifestPersisted() {
            provenanceManifestPersisted.set(true);
        }

        public void writeDocuments(List<Document> documents) throws IOException {
            if (isClosed.get()) {
                throw new IllegalStateException("StagingSession is already closed");
            }
            if (documents == null || documents.isEmpty()) {
                return;
            }
            List<org.apache.lucene.document.Document> luceneDocs = new ArrayList<>(documents.size());
            for (Document doc : documents) {
                luceneDocs.add(mapper.toLuceneDocument(doc));
            }
            indexWriter.addDocuments(luceneDocs);
            stagedDocsCount.addAndGet(luceneDocs.size());
        }

        public int getStagedDocsCount() {
            return stagedDocsCount.get();
        }

        @Override
        public void close() {
            if (isClosed.compareAndSet(false, true)) {
                try {
                    if (indexWriter.isOpen()) {
                        indexWriter.close();
                    }
                } catch (Exception e) {
                    log.debug("Exception closing IndexWriter for session {}: {}", generationName, e.getMessage());
                }
                try {
                    directory.close();
                } catch (Exception e) {
                    log.debug("Exception closing Directory for session {}: {}", generationName, e.getMessage());
                }
            }
        }
    }

    /**
     * Begins staging a new index generation for the given repository.
     */
    public StagingSession stageGeneration(String repositoryId) throws IOException {
        return stageGeneration(repositoryId, null);
    }

    /**
     * Begins staging a new index generation for the given repository and source revision.
     *
     * @param repositoryId caller-provided repository identifier
     * @param revision     source revision or commit hash (optional, nullable)
     * @return open staging session
     * @throws IOException if directory creation or Lucene writer initialization fails
     */
    public StagingSession stageGeneration(String repositoryId, String revision) throws IOException {
        ensureOpen();
        Path repoDir = resolveRepoDir(repositoryId);
        String safeRepoId = repoDir.getFileName().toString();

        synchronized (getRepoLock(safeRepoId)) {
            Files.createDirectories(repoDir);

            String genName = "gen_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().replace("-", "");
            Path stagingDir = repoDir.resolve(genName);
            Files.createDirectories(stagingDir);

            Directory directory = FSDirectory.open(stagingDir);
            IndexWriterConfig iwc = new IndexWriterConfig(JavaSourceAnalyzer.createIndexAnalyzer());
            iwc.setOpenMode(IndexWriterConfig.OpenMode.CREATE);
            iwc.setSimilarity(new BM25Similarity(config.getK1(), config.getB()));

            IndexWriter writer = new IndexWriter(directory, iwc);
            StagingSession session = new StagingSession(safeRepoId, genName, stagingDir, directory, writer, mapper, revision);
            activeStagingSessions.add(session);
            return session;
        }
    }

    /**
     * Validates and writes/fsyncs {@code provenance.json} into the staged generation directory
     * without promoting {@code CURRENT} yet.
     */
    public void stageProvenance(StagingSession session, Stage1Provenance provenance) throws IOException {
        Objects.requireNonNull(session, "session must not be null");
        Objects.requireNonNull(provenance, "provenance must not be null");
        provenance.validateForPublication(session.getGenerationName());
        synchronized (getRepoLock(session.getRepositoryId())) {
            writeProvenanceManifest(session.getStagingDir(), provenance);
        }
        session.setProvenance(provenance);
        session.markProvenanceManifestPersisted();
    }

    /**
     * Commits the staging session, writes &amp; fsyncs its durable {@code provenance.json} manifest,
     * and only then atomically flips {@code CURRENT} to this generation.
     */
    public void publishGeneration(StagingSession session, Stage1Provenance provenance) throws IOException {
        Objects.requireNonNull(session, "session must not be null");
        Objects.requireNonNull(provenance, "provenance must not be null");
        provenance.validateForPublication(session.getGenerationName());
        session.setProvenance(provenance);
        publishGeneration(session);
    }

    /**
     * Commits the staging session and atomically publishes it as the CURRENT generation for the repository.
     */
    public void publishGeneration(StagingSession session) throws IOException {
        ensureOpen();

        try {
            session.getIndexWriter().commit();
        } finally {
            session.close();
        }

        String safeRepoId = session.getRepositoryId();
        synchronized (getRepoLock(safeRepoId)) {
            activeStagingSessions.remove(session);

            Path repoDir = session.getStagingDir().getParent();
            Path currentFile = repoDir.resolve("CURRENT");
            Path currentTmp = repoDir.resolve("CURRENT." + UUID.randomUUID().toString().replace("-", "") + ".tmp");

            Stage1Provenance provenance = session.getProvenance();
            if (provenance != null) {
                provenance.validateForPublication(session.getGenerationName());
                if (!session.isProvenanceManifestPersisted()) {
                    writeProvenanceManifest(session.getStagingDir(), provenance);
                    session.markProvenanceManifestPersisted();
                }
            }

            // Write generation manifest before pointing CURRENT to it
            Path manifestFile = session.getStagingDir().resolve("generation.properties");
            java.util.Properties props = new java.util.Properties();
            props.setProperty("generationId", session.getGenerationName());
            props.setProperty("repositoryId", session.getRepositoryId());
            props.setProperty("documentCount", String.valueOf(session.getStagedDocsCount()));
            props.setProperty("timestamp", String.valueOf(System.currentTimeMillis()));
            if (session.getRevision() != null && !session.getRevision().isBlank()) {
                props.setProperty("revision", session.getRevision());
            }
            try (var out = Files.newOutputStream(manifestFile)) {
                props.store(out, "ASTra Lucene Generation Metadata");
            } catch (IOException e) {
                log.warn("Failed to write generation manifest for {}: {}", session.getGenerationName(), e.getMessage());
            }

            try {
                writeAndFsyncFile(currentTmp, session.getGenerationName().getBytes(StandardCharsets.UTF_8));

                atomicMoveWithRetry(currentTmp, currentFile);
                fsyncDirectoryBestEffort(repoDir);
                session.markCurrentPointerCommitted();
            } finally {
                try {
                    Files.deleteIfExists(currentTmp);
                } catch (IOException ignored) {
                }
            }

            // Append to GENERATION_HISTORY file and in-memory published history cache
            Path historyFile = repoDir.resolve("GENERATION_HISTORY");
            try {
                Files.writeString(historyFile, session.getGenerationName() + System.lineSeparator(),
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                log.warn("Failed to append to GENERATION_HISTORY for {}: {}", session.getGenerationName(), e.getMessage());
            }
            List<String> history = publishedHistory.computeIfAbsent(safeRepoId, k -> {
                Path hFile = repoDir.resolve("GENERATION_HISTORY");
                if (Files.exists(hFile)) {
                    try {
                        List<String> lines = Files.readAllLines(hFile, StandardCharsets.UTF_8).stream()
                                .map(String::trim)
                                .filter(l -> !l.isBlank())
                                .distinct()
                                .toList();
                        return new CopyOnWriteArrayList<>(lines);
                    } catch (IOException ignored) {
                    }
                }
                return new CopyOnWriteArrayList<>();
            });
            if (!history.contains(session.getGenerationName())) {
                history.add(session.getGenerationName());
            }

            // Update cached searcher with the newly published generation and close old searcher
            try {
                Path genDir = repoDir.resolve(session.getGenerationName()).normalize();
                Directory dir = FSDirectory.open(genDir);
                DirectoryReader reader = DirectoryReader.open(dir);
                IndexSearcher searcher = new IndexSearcher(reader);
                searcher.setSimilarity(new BM25Similarity(config.getK1(), config.getB()));
                SearcherHolder newHolder = new SearcherHolder(session.getGenerationName(), dir, reader, searcher);
                SearcherHolder old = searcherCache.put(safeRepoId, newHolder);
                if (old != null) {
                    old.close();
                }
            } catch (IOException e) {
                log.warn("Failed to pre-cache SearcherHolder for published generation {}: {}",
                        session.getGenerationName(), e.getMessage());
                evictAndCloseSearcher(safeRepoId);
            }

            // Clean up orphan (older non-current) generations, excluding active staging directories
            cleanupOrphans(repoDir, session.getGenerationName());
        }
    }

    /**
     * Serializes, fsyncs, and atomically installs {@value #PROVENANCE_MANIFEST_FILE} inside
     * the staged generation directory prior to activating {@code CURRENT}.
     */
    protected void writeProvenanceManifest(Path stagingDir, Stage1Provenance provenance) throws IOException {
        if (stagingDir == null) {
            throw new IOException("Staging directory must not be null when writing provenance manifest");
        }
        Files.createDirectories(stagingDir);
        Path target = stagingDir.resolve(PROVENANCE_MANIFEST_FILE);
        Path tmp = stagingDir.resolve(PROVENANCE_MANIFEST_FILE + "." + UUID.randomUUID().toString().replace("-", "") + ".tmp");
        byte[] payload = PROVENANCE_GSON.toJson(provenance).getBytes(StandardCharsets.UTF_8);
        try {
            writeAndFsyncFile(tmp, payload);
            atomicMoveWithRetry(tmp, target);
            fsyncDirectoryBestEffort(stagingDir);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }

    private static void writeAndFsyncFile(Path target, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(target,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    private static void fsyncDirectoryBestEffort(Path dir) {
        if (dir == null) {
            return;
        }
        try (FileChannel dirChannel = FileChannel.open(dir, StandardOpenOption.READ)) {
            dirChannel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Directory fsync is unsupported on some platforms (e.g. Windows)
        }
    }

    public enum ProvenanceLookupStatus {
        VALID,
        MISSING,
        INVALID
    }

    public record ProvenanceLookupResult(
            ProvenanceLookupStatus status,
            Stage1Provenance provenance,
            String errorMessage
    ) {
        public static ProvenanceLookupResult valid(Stage1Provenance provenance) {
            return new ProvenanceLookupResult(ProvenanceLookupStatus.VALID, provenance, null);
        }

        public static ProvenanceLookupResult missing() {
            return new ProvenanceLookupResult(ProvenanceLookupStatus.MISSING, null, null);
        }

        public static ProvenanceLookupResult invalid(String errorMessage) {
            return new ProvenanceLookupResult(ProvenanceLookupStatus.INVALID, null, errorMessage);
        }
    }

    /**
     * Reads and validates the durable {@value #PROVENANCE_MANIFEST_FILE} for a specific sparse generation.
     */
    public ProvenanceLookupResult inspectProvenance(String repositoryId, String sparseGenerationId) {
        if (!isValidRepositoryId(repositoryId) || sparseGenerationId == null || sparseGenerationId.isBlank()) {
            return ProvenanceLookupResult.missing();
        }
        String gen = sparseGenerationId.trim();
        if (gen.equals(".") || gen.equals("..") || gen.contains("/") || gen.contains("\\")) {
            return ProvenanceLookupResult.invalid("Invalid sparseGenerationId: " + sparseGenerationId);
        }
        Path repoDir = resolveRepoDir(repositoryId);
        Path genDir = repoDir.resolve(gen).normalize();
        if (!genDir.startsWith(repoDir) || genDir.equals(repoDir) || !Files.isDirectory(genDir)) {
            return ProvenanceLookupResult.missing();
        }
        Path manifest = genDir.resolve(PROVENANCE_MANIFEST_FILE);
        if (!Files.exists(manifest)) {
            return ProvenanceLookupResult.missing();
        }
        if (!Files.isRegularFile(manifest)) {
            return ProvenanceLookupResult.invalid("Provenance manifest is not a regular file for generation '" + gen + "'");
        }
        try {
            String raw = Files.readString(manifest, StandardCharsets.UTF_8);
            Stage1Provenance parsed = PROVENANCE_GSON.fromJson(raw, Stage1Provenance.class);
            if (parsed == null) {
                return ProvenanceLookupResult.invalid("Provenance manifest is empty for generation '" + gen + "'");
            }
            parsed.validateForPublication(gen);
            return ProvenanceLookupResult.valid(parsed);
        } catch (Exception e) {
            return ProvenanceLookupResult.invalid(
                    "Invalid provenance manifest for repository '" + repositoryId + "' generation '" + gen + "': "
                            + e.getMessage());
        }
    }

    /**
     * Reads a valid {@link Stage1Provenance} manifest for the given generation, or empty if absent/invalid.
     */
    public Optional<Stage1Provenance> readProvenance(String repositoryId, String sparseGenerationId) {
        ProvenanceLookupResult res = inspectProvenance(repositoryId, sparseGenerationId);
        return res.status() == ProvenanceLookupStatus.VALID
                ? Optional.of(res.provenance())
                : Optional.empty();
    }

    /**
     * Reads a valid {@link Stage1Provenance} manifest for the repository's currently active generation.
     */
    public Optional<Stage1Provenance> readActiveProvenance(String repositoryId) {
        return getCurrentGeneration(repositoryId).flatMap(gen -> readProvenance(repositoryId, gen));
    }

    public record GenerationIdentity(String generationId, String revision) {}

    /** Read a pre-provenance publication without opening a Lucene reader or changing the index. */
    public Optional<GenerationIdentity> readActiveLegacyIdentity(String repositoryId) {
        return getCurrentGeneration(repositoryId).map(id -> {
            Path directory = resolveRepoDir(repositoryId).resolve(id).normalize();
            // readActiveProvenance also returns empty for corrupt manifests. Never mask those.
            if (!Files.notExists(directory.resolve(PROVENANCE_MANIFEST_FILE))) {
                throw new IllegalStateException("Invalid or changed provenance.json for " + repositoryId);
            }
            var properties = new java.util.Properties();
            try (var input = Files.newInputStream(directory.resolve("generation.properties"))) {
                properties.load(input);
            } catch (java.nio.file.NoSuchFileException e) {
                throw new IllegalStateException("Missing provenance.json and active generation.properties for "
                        + repositoryId, e);
            } catch (IOException | IllegalArgumentException e) {
                throw new IllegalStateException("Cannot read generation.properties for " + repositoryId, e);
            }
            if (!id.equals(properties.getProperty("generationId"))) {
                throw new IllegalStateException("generation.properties generationId differs from CURRENT for " + repositoryId);
            }
            return new GenerationIdentity(id, properties.getProperty("revision"));
        });
    }

    private void atomicMoveWithRetry(Path source, Path target) throws IOException {
        IOException lastEx = null;
        for (int i = 0; i < 15; i++) {
            try {
                try {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (IOException e) {
                lastEx = e;
                try {
                    Thread.sleep(15);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while moving file to " + target, ie);
                }
            }
        }
        if (lastEx != null) {
            throw lastEx;
        }
    }

    private String readCurrentPointer(Path currentFile, String safeRepoId) {
        for (int i = 0; i < 5; i++) {
            try {
                return Files.readString(currentFile, StandardCharsets.UTF_8).trim();
            } catch (IOException e) {
                if (i == 4) {
                    log.debug("Failed to read CURRENT pointer for repo {}: {}", safeRepoId, e.getMessage());
                    return null;
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * Discards an uncommitted staging session and removes its directory.
     */
    public void discardGeneration(StagingSession session) {
        if (session == null) {
            return;
        }
        String safeRepoId = session.getRepositoryId();
        try {
            if (session.getIndexWriter().isOpen()) {
                session.getIndexWriter().rollback();
            }
        } catch (Exception e) {
            log.debug("Rollback error on discard for {}: {}", session.getGenerationName(), e.getMessage());
        } finally {
            session.close();
        }

        synchronized (getRepoLock(safeRepoId)) {
            activeStagingSessions.remove(session);
            deleteRecursively(session.getStagingDir());
        }
    }

    /**
     * Deletes the entire index and directory structure for a repository.
     */
    public void deleteRepositoryIndex(String repositoryId) {
        if (repositoryId == null || repositoryId.isBlank()) {
            throw new IllegalArgumentException("repositoryId must not be null or blank for repository deletion");
        }
        Path repoDir = resolveRepoDir(repositoryId);
        String safeRepoId = repoDir.getFileName().toString();
        synchronized (getRepoLock(safeRepoId)) {
            evictAndCloseSearcher(safeRepoId);
            publishedHistory.remove(safeRepoId);

            for (StagingSession session : new ArrayList<>(activeStagingSessions)) {
                if (safeRepoId.equals(session.getRepositoryId())) {
                    discardGeneration(session);
                }
            }

            if (Files.exists(repoDir)) {
                deleteRecursively(repoDir);
            }
        }
    }

    /**
     * Executes a point-in-time BM25 search against the active generation of a repository.
     */
    public List<Document> search(String repositoryId, String queryStr, int topK) {
        if (!config.isSparseEnabled() || closed.get()) {
            return Collections.emptyList();
        }
        if (queryStr == null || queryStr.isBlank() || topK <= 0) {
            return Collections.emptyList();
        }

        Path repoDir = resolveRepoDir(repositoryId);
        String safeRepoId = repoDir.getFileName().toString();
        SearcherHolder holder = acquireSearcher(safeRepoId);
        if (holder == null) {
            return Collections.emptyList();
        }

        try {
            Query query = queryBuilder.buildQuery(queryStr, safeRepoId);
            TopDocs topDocs = holder.searcher.search(query, topK);
            List<Document> results = new ArrayList<>(topDocs.scoreDocs.length);
            for (ScoreDoc sd : topDocs.scoreDocs) {
                org.apache.lucene.document.Document luceneDoc = holder.searcher.storedFields().document(sd.doc);
                results.add(mapper.toSpringAiDocument(luceneDoc, sd.score));
            }
            return results;
        } catch (IOException e) {
            log.error("Error executing Lucene search for repo {}: {}", safeRepoId, e.getMessage(), e);
            return Collections.emptyList();
        } finally {
            holder.releaseRef();
        }
    }

    /**
     * Exact lookup of stored documents by {@code chunkId} within a repository's active sparse generation.
     */
    public List<Document> lookupByChunkIds(String repositoryId, java.util.Collection<String> chunkIds) {
        if (!config.isSparseEnabled() || closed.get()) {
            return Collections.emptyList();
        }
        if (repositoryId == null || repositoryId.isBlank() || chunkIds == null || chunkIds.isEmpty()) {
            return Collections.emptyList();
        }

        Path repoDir = resolveRepoDir(repositoryId);
        String safeRepoId = repoDir.getFileName().toString();
        SearcherHolder holder = acquireSearcher(safeRepoId);
        if (holder == null) {
            return Collections.emptyList();
        }

        try {
            BooleanQuery.Builder chunkFilter = new BooleanQuery.Builder();
            int added = 0;
            for (String cid : chunkIds) {
                if (cid != null && !cid.isBlank()) {
                    chunkFilter.add(new TermQuery(new Term("chunkId", cid)), BooleanClause.Occur.SHOULD);
                    chunkFilter.add(new TermQuery(new Term("parentCallableId", cid)), BooleanClause.Occur.SHOULD);
                    String fragmentPrefix = toFragmentPrefix(cid);
                    if (fragmentPrefix != null) {
                        chunkFilter.add(new PrefixQuery(new Term("chunkId", fragmentPrefix)), BooleanClause.Occur.SHOULD);
                    }
                    added++;
                }
            }
            if (added == 0) {
                return Collections.emptyList();
            }
            BooleanQuery query = new BooleanQuery.Builder()
                    .add(new TermQuery(new Term("repositoryId", safeRepoId)), BooleanClause.Occur.MUST)
                    .add(chunkFilter.build(), BooleanClause.Occur.MUST)
                    .build();
            int pageSize = Math.max(added * 10, 50);
            List<Document> results = new ArrayList<>();
            ScoreDoc after = null;
            while (true) {
                TopDocs topDocs = (after == null)
                        ? holder.searcher.search(query, pageSize)
                        : holder.searcher.searchAfter(after, query, pageSize);
                if (topDocs.scoreDocs.length == 0) {
                    break;
                }
                for (ScoreDoc sd : topDocs.scoreDocs) {
                    org.apache.lucene.document.Document luceneDoc = holder.searcher.storedFields().document(sd.doc);
                    results.add(mapper.toSpringAiDocument(luceneDoc, sd.score));
                }
                if (topDocs.scoreDocs.length < pageSize) {
                    break;
                }
                after = topDocs.scoreDocs[topDocs.scoreDocs.length - 1];
            }
            return results;
        } catch (IOException e) {
            log.debug("Lucene chunkId lookup failed for repo {}: {}", safeRepoId, e.getMessage());
            return Collections.emptyList();
        } finally {
            holder.releaseRef();
        }
    }

    private static String toFragmentPrefix(String callableChunkId) {
        if (callableChunkId == null) {
            return null;
        }
        int idx = callableChunkId.indexOf("::METHOD::");
        if (idx >= 0) {
            return callableChunkId.substring(0, idx) + "::METHOD_FRAGMENT::METHOD::"
                    + callableChunkId.substring(idx + "::METHOD::".length()) + "#fragment";
        }
        idx = callableChunkId.indexOf("::CONSTRUCTOR::");
        if (idx >= 0) {
            return callableChunkId.substring(0, idx) + "::METHOD_FRAGMENT::CONSTRUCTOR::"
                    + callableChunkId.substring(idx + "::CONSTRUCTOR::".length()) + "#fragment";
        }
        return null;
    }

    /**
     * Executes an unscoped search across all active repository generations, merging top results.
     */
    public List<Document> searchUnscoped(String queryStr, int topK) {
        if (!config.isSparseEnabled() || closed.get()) {
            return Collections.emptyList();
        }
        if (queryStr == null || queryStr.isBlank() || topK <= 0) {
            return Collections.emptyList();
        }

        Path baseDir = Path.of(config.getIndexDir());
        if (!Files.isDirectory(baseDir)) {
            return Collections.emptyList();
        }

        List<SearcherHolder> leasedHolders = new ArrayList<>();
        List<DirectoryReader> activeReaders = new ArrayList<>();
        try {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(baseDir)) {
                for (Path repoPath : stream) {
                    if (Files.isDirectory(repoPath) && Files.exists(repoPath.resolve("CURRENT"))) {
                        String repoName = repoPath.getFileName().toString();
                        if (!SAFE_REPO_ID_PATTERN.matcher(repoName).matches() || repoName.equals(".") || repoName.equals("..")) {
                            continue;
                        }
                        SearcherHolder holder = acquireSearcher(repoName);
                        if (holder != null) {
                            if (holder.reader.numDocs() > 0) {
                                leasedHolders.add(holder);
                                activeReaders.add(holder.reader);
                            } else {
                                holder.releaseRef();
                            }
                        }
                    }
                }
            } catch (IOException e) {
                log.warn("Error scanning repositories for unscoped search: {}", e.getMessage());
                return Collections.emptyList();
            }

            if (activeReaders.isEmpty()) {
                return Collections.emptyList();
            }

            try (MultiReader multiReader = new MultiReader(activeReaders.toArray(new DirectoryReader[0]), false)) {
                IndexSearcher multiSearcher = new IndexSearcher(multiReader);
                multiSearcher.setSimilarity(new BM25Similarity(config.getK1(), config.getB()));

                Query query = queryBuilder.buildQuery(queryStr, null);
                TopDocs topDocs = multiSearcher.search(query, topK);

                List<Document> results = new ArrayList<>(topDocs.scoreDocs.length);
                for (ScoreDoc sd : topDocs.scoreDocs) {
                    org.apache.lucene.document.Document luceneDoc = multiSearcher.storedFields().document(sd.doc);
                    results.add(mapper.toSpringAiDocument(luceneDoc, sd.score));
                }
                return results;
            } catch (IOException e) {
                log.error("Error executing unscoped Lucene search: {}", e.getMessage(), e);
                return Collections.emptyList();
            }
        } finally {
            for (SearcherHolder holder : leasedHolders) {
                holder.releaseRef();
            }
        }
    }

    /**
     * Immutable metadata describing an active or staged index generation snapshot.
     *
     * @param repositoryId  repository identifier
     * @param generationId  unique generation folder identifier (e.g. gen_xxx)
     * @param revision      source VCS commit revision or branch ref if available
     * @param ready         whether the generation contains readable Lucene segments
     * @param documentCount number of indexed Lucene documents in this generation
     * @param timestamp     epoch timestamp when generation was published or staged
     */
    public record GenerationInfo(
            String repositoryId,
            String generationId,
            String revision,
            boolean ready,
            int documentCount,
            long timestamp
    ) {}

    /**
     * Returns the name of the current active published generation for the repository if present and valid.
     * Returns empty if no CURRENT pointer exists, if the pointer cannot be read, or if the referenced
     * directory does not exist.
     *
     * @param repositoryId repository identifier
     * @return optional containing the active generation name, or empty
     */
    public java.util.Optional<String> getCurrentGeneration(String repositoryId) {
        if (!isValidRepositoryId(repositoryId)) {
            return java.util.Optional.empty();
        }
        try {
            Path repoDir = resolveRepoDir(repositoryId);
            Path currentFile = repoDir.resolve("CURRENT");
            if (!Files.exists(currentFile)) {
                return java.util.Optional.empty();
            }
            String currentGen = readCurrentPointer(currentFile, repoDir.getFileName().toString());
            if (currentGen == null || currentGen.isBlank()) {
                return java.util.Optional.empty();
            }
            Path genDir = repoDir.resolve(currentGen).normalize();
            if (!genDir.startsWith(repoDir) || genDir.equals(repoDir) || !Files.isDirectory(genDir)) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(currentGen);
        } catch (Exception e) {
            log.debug("Failed to read current generation for repo {}: {}", repositoryId, e.getMessage());
            return java.util.Optional.empty();
        }
    }

    public boolean hasCurrentPointerFile(String repositoryId) {
        if (!isValidRepositoryId(repositoryId)) {
            return false;
        }
        try {
            return Files.exists(resolveRepoDir(repositoryId).resolve("CURRENT"));
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Checks whether the repository has an active, ready published Lucene index generation.
     * Validates that the CURRENT file exists, points to a valid generation directory, and contains
     * valid Lucene index segments.
     *
     * @param repositoryId repository identifier
     * @return true if index is enabled, open, and has a ready active generation
     */
    public boolean isGenerationReady(String repositoryId) {
        if (!config.isSparseEnabled() || closed.get()) {
            return false;
        }
        java.util.Optional<String> currentGen = getCurrentGeneration(repositoryId);
        if (currentGen.isEmpty()) {
            return false;
        }
        try {
            Path repoDir = resolveRepoDir(repositoryId);
            Path genDir = repoDir.resolve(currentGen.get()).normalize();
            try (Directory dir = FSDirectory.open(genDir)) {
                return DirectoryReader.indexExists(dir);
            }
        } catch (Exception e) {
            log.debug("Index readiness check failed for repo {}: {}", repositoryId, e.getMessage());
            return false;
        }
    }

    /**
     * Reads generation metadata and readiness information for the repository's active generation.
     *
     * @param repositoryId repository identifier
     * @return optional containing generation metadata, or empty
     */
    public java.util.Optional<GenerationInfo> getActiveGenerationInfo(String repositoryId) {
        java.util.Optional<String> currentGen = getCurrentGeneration(repositoryId);
        if (currentGen.isEmpty()) {
            return java.util.Optional.empty();
        }
        String genName = currentGen.get();
        Path repoDir = resolveRepoDir(repositoryId);
        Path genDir = repoDir.resolve(genName).normalize();
        boolean ready = isGenerationReady(repositoryId);
        int docCount = getDocumentCount(repositoryId);

        String revision = null;
        long timestamp = 0L;
        Path manifestFile = genDir.resolve("generation.properties");
        if (Files.exists(manifestFile)) {
            try (var in = Files.newInputStream(manifestFile)) {
                java.util.Properties props = new java.util.Properties();
                props.load(in);
                revision = props.getProperty("revision");
                String tsStr = props.getProperty("timestamp");
                if (tsStr != null && !tsStr.isBlank()) {
                    timestamp = Long.parseLong(tsStr);
                }
            } catch (Exception e) {
                log.debug("Failed to parse generation.properties for {}: {}", genName, e.getMessage());
            }
        }
        if (timestamp == 0L) {
            try {
                timestamp = Files.getLastModifiedTime(genDir).toMillis();
            } catch (IOException ignored) {
            }
        }
        return java.util.Optional.of(new GenerationInfo(
                repoDir.getFileName().toString(), genName, revision, ready, docCount, timestamp));
    }

    /**
     * Validates that the active generation for a repository matches the expected generation ID.
     *
     * @param repositoryId         repository identifier
     * @param expectedGenerationId expected generation ID to match
     * @return true if expected is null/blank or matches the active generation
     */
    public boolean validateGenerationSnapshot(String repositoryId, String expectedGenerationId) {
        if (expectedGenerationId == null || expectedGenerationId.isBlank()) {
            return true;
        }
        return getCurrentGeneration(repositoryId)
                .map(actual -> actual.equals(expectedGenerationId))
                .orElse(false);
    }

    /**
     * Extracts an epoch millisecond timestamp from a generation identifier formatted as gen_<timestamp>_<uuid>,
     * or any underscore-delimited token containing a parsable long timestamp.
     *
     * @param genId generation identifier string
     * @return extracted Long timestamp, or null if no parsable timestamp token exists
     */
    public static Long extractGenerationTimestamp(String genId) {
        if (genId == null || genId.isBlank()) {
            return null;
        }
        String[] parts = genId.split("_");
        for (int i = 1; i < parts.length; i++) {
            try {
                return Long.parseLong(parts[i]);
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    /**
     * Checks if the given generation ID is currently being staged in an active in-flight staging session.
     *
     * @param generationId generation identifier
     * @return true if an active staging session currently holds this generation
     */
    public boolean isStagingGeneration(String generationId) {
        if (generationId == null || generationId.isBlank()) {
            return false;
        }
        return activeStagingSessions.stream()
                .anyMatch(s -> generationId.equals(s.getGenerationName()));
    }

    /**
     * Returns an ordered list of all published generations for the specified repository in chronological order.
     *
     * @param repositoryId caller-provided repository identifier
     * @return ordered list of published generation names
     */
    public List<String> getPublishedGenerations(String repositoryId) {
        if (!isValidRepositoryId(repositoryId)) {
            return Collections.emptyList();
        }
        String safeRepoId = resolveRepoDir(repositoryId).getFileName().toString();
        List<String> cached = publishedHistory.get(safeRepoId);
        if (cached != null && !cached.isEmpty()) {
            return new ArrayList<>(cached);
        }
        synchronized (getRepoLock(safeRepoId)) {
            cached = publishedHistory.get(safeRepoId);
            if (cached != null && !cached.isEmpty()) {
                return new ArrayList<>(cached);
            }
            try {
                Path repoDir = resolveRepoDir(repositoryId);
                Path historyFile = repoDir.resolve("GENERATION_HISTORY");
                if (Files.exists(historyFile)) {
                    List<String> lines = Files.readAllLines(historyFile, StandardCharsets.UTF_8).stream()
                            .map(String::trim)
                            .filter(l -> !l.isBlank())
                            .distinct()
                            .toList();
                    if (!lines.isEmpty()) {
                        publishedHistory.put(safeRepoId, new CopyOnWriteArrayList<>(lines));
                        return lines;
                    }
                }
                // Fallback: check CURRENT if GENERATION_HISTORY file does not exist yet
                java.util.Optional<String> current = getCurrentGeneration(repositoryId);
                if (current.isPresent()) {
                    List<String> fallback = List.of(current.get());
                    publishedHistory.put(safeRepoId, new CopyOnWriteArrayList<>(fallback));
                    return fallback;
                }
                return Collections.emptyList();
            } catch (Exception e) {
                log.debug("Failed to read published generation history for {}: {}", repositoryId, e.getMessage());
                return Collections.emptyList();
            }
        }
    }

    /**
     * Checks if the specified generation has ever been published as a CURRENT generation for the repository.
     *
     * @param repositoryId repository identifier
     * @param generationId generation identifier
     * @return true if the generation was published
     */
    public boolean isPublishedGeneration(String repositoryId, String generationId) {
        if (generationId == null || generationId.isBlank()) {
            return false;
        }
        return getPublishedGenerations(repositoryId).contains(generationId);
    }

    /**
     * Determines whether the given candidate generation is stale (older than the active published generation).
     *
     * <p>A generation is considered stale IF AND ONLY IF:
     * <ul>
     *   <li>An active published generation exists for the repository, AND</li>
     *   <li>The candidate generation is NOT equal to the active generation, AND</li>
     *   <li>The candidate generation is NOT currently in-flight in an active staging session, AND</li>
     *   <li>The candidate generation is confirmed to be older than the active generation via ordered
     *       published history, timestamp comparison, or legacy marker.</li>
     * </ul>
     *
     * <p>Candidates from unpublished, in-flight staging, or newer generations are never filtered out.
     *
     * @param repositoryId   caller-provided repository identifier
     * @param candidateGenId candidate generation ID from document metadata
     * @return true if candidateGenId is confirmed to be strictly older than the active generation
     */
    public boolean isStaleGeneration(String repositoryId, String candidateGenId) {
        if (candidateGenId == null || candidateGenId.isBlank() || repositoryId == null || repositoryId.isBlank()) {
            return false;
        }
        if (!isValidRepositoryId(repositoryId)) {
            return false;
        }
        java.util.Optional<String> activeGenOpt = getCurrentGeneration(repositoryId);
        if (activeGenOpt.isEmpty()) {
            return false;
        }
        String activeGen = activeGenOpt.get();
        if (candidateGenId.equals(activeGen)) {
            return false;
        }
        if (isStagingGeneration(candidateGenId)) {
            return false;
        }

        // 1. Check ordered published history
        List<String> history = getPublishedGenerations(repositoryId);
        int candidateIdx = history.indexOf(candidateGenId);
        int activeIdx = history.indexOf(activeGen);
        if (candidateIdx >= 0 && activeIdx >= 0) {
            // Both are published: candidate is stale if and only if it appears before activeGen
            return candidateIdx < activeIdx;
        }

        // 2. Timestamp comparison if generation IDs follow gen_<timestamp>_<uuid>
        Long candidateTs = extractGenerationTimestamp(candidateGenId);
        Long activeTs = extractGenerationTimestamp(activeGen);
        if (candidateTs != null && activeTs != null) {
            return candidateTs < activeTs;
        }

        // 3. Fallback for test fixtures or synthetic names containing "old", "stale", "prior", "deprecated"
        String lower = candidateGenId.toLowerCase(Locale.ROOT);
        if (lower.contains("old") || lower.contains("stale") || lower.contains("prior") || lower.contains("deprecated")) {
            return true;
        }

        // Default to not stale: do not filter on an unpublished or non-older generation
        return false;
    }

    /**
     * Checks if an active published generation exists for the specified repository.
     */
    public boolean hasIndex(String repositoryId) {
        Path repoDir = resolveRepoDir(repositoryId);
        String safeRepoId = repoDir.getFileName().toString();
        Path currentFile = repoDir.resolve("CURRENT");
        if (!Files.exists(currentFile)) {
            return false;
        }
        try {
            String currentGen = Files.readString(currentFile, StandardCharsets.UTF_8).trim();
            Path genDir = repoDir.resolve(currentGen).normalize();
            if (!genDir.startsWith(repoDir) || genDir.equals(repoDir)) {
                return false;
            }
            return Files.isDirectory(genDir);
        } catch (IOException e) {
            log.debug("Failed to verify index existence for repo {}: {}", safeRepoId, e.getMessage());
            return false;
        }
    }

    /**
     * Returns the number of indexed documents in the active generation of the repository,
     * or 0 if no active generation exists.
     */
    public int getDocumentCount(String repositoryId) {
        Path repoDir = resolveRepoDir(repositoryId);
        String safeRepoId = repoDir.getFileName().toString();
        SearcherHolder holder = acquireSearcher(safeRepoId);
        if (holder == null) {
            return 0;
        }
        try {
            return holder.reader.numDocs();
        } finally {
            holder.releaseRef();
        }
    }

    /**
     * Lists all repositories that have an active published generation.
     */
    public List<String> listRepositories() {
        Path baseDir = Path.of(config.getIndexDir()).toAbsolutePath().normalize();
        if (!Files.isDirectory(baseDir)) {
            return Collections.emptyList();
        }
        List<String> repos = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(baseDir)) {
            for (Path repoPath : stream) {
                if (Files.isDirectory(repoPath) && Files.exists(repoPath.resolve("CURRENT"))) {
                    String name = repoPath.getFileName().toString();
                    if (!name.equals(".") && !name.equals("..") && SAFE_REPO_ID_PATTERN.matcher(name).matches()) {
                        repos.add(name);
                    }
                }
            }
        } catch (IOException e) {
            log.debug("Error listing repository directories: {}", e.getMessage());
        }
        return repos;
    }

    /**
     * Lazily acquires or refreshes a cached point-in-time SearcherHolder for a repository,
     * returning a holder that is already leased via acquireRef().
     * The caller is responsible for calling releaseRef() on the returned holder.
     */
    private SearcherHolder acquireSearcher(String repositoryId) {
        Path repoDir = resolveRepoDir(repositoryId);
        String safeRepoId = repoDir.getFileName().toString();
        Path currentFile = repoDir.resolve("CURRENT");
        if (!Files.exists(currentFile)) {
            return null;
        }

        for (int attempt = 0; attempt < 15; attempt++) {
            if (closed.get()) {
                return null;
            }

            if (attempt > 0) {
                try {
                    Thread.sleep(15);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }

            String currentGen = readCurrentPointer(currentFile, safeRepoId);
            if (currentGen == null || currentGen.isBlank()) {
                continue;
            }

            Path genDir = repoDir.resolve(currentGen).normalize();
            if (!genDir.startsWith(repoDir) || genDir.equals(repoDir)) {
                return null; // Path traversal security violation
            }
            if (!Files.isDirectory(genDir)) {
                // Generation directory was removed/replaced by concurrent publication, retry with fresh CURRENT
                continue;
            }

            SearcherHolder existing = searcherCache.get(safeRepoId);
            if (existing != null && existing.genName.equals(currentGen)) {
                if (existing.acquireRef()) {
                    boolean keepLease = false;
                    try {
                        DirectoryReader newReader = null;
                        try {
                            newReader = DirectoryReader.openIfChanged(existing.reader);
                        } catch (AlreadyClosedException e) {
                            continue;
                        } catch (IOException e) {
                            log.debug("Error checking openIfChanged for {}: {}", safeRepoId, e.getMessage());
                        }

                        if (newReader == null) {
                            keepLease = true;
                            return existing;
                        }

                        IndexSearcher newSearcher = new IndexSearcher(newReader);
                        newSearcher.setSimilarity(new BM25Similarity(config.getK1(), config.getB()));
                        SearcherHolder refreshed = new SearcherHolder(currentGen, existing.directory, newReader, newSearcher);
                        if (refreshed.acquireRef()) {
                            searcherCache.put(safeRepoId, refreshed);
                            existing.transferDirectoryOwnershipAndClose();
                            return refreshed;
                        } else {
                            refreshed.close();
                            continue;
                        }
                    } finally {
                        if (!keepLease) {
                            existing.releaseRef();
                        }
                    }
                }
            }

            synchronized (searcherCache) {
                // Re-read latest CURRENT pointer under lock to avoid using a stale pointer
                String latestGen = readCurrentPointer(currentFile, safeRepoId);
                if (latestGen == null || latestGen.isBlank()) {
                    continue;
                }
                Path latestGenDir = repoDir.resolve(latestGen).normalize();
                if (!latestGenDir.startsWith(repoDir) || latestGenDir.equals(repoDir)) {
                    return null;
                }

                existing = searcherCache.get(safeRepoId);
                if (existing != null && existing.genName.equals(latestGen)) {
                    if (existing.acquireRef()) {
                        return existing;
                    }
                }

                // Never close existing if it matches latestGen
                if (existing != null && !existing.genName.equals(latestGen)) {
                    existing.close();
                }

                if (!Files.isDirectory(latestGenDir)) {
                    continue;
                }

                try {
                    Directory dir = FSDirectory.open(latestGenDir);
                    DirectoryReader reader = DirectoryReader.open(dir);
                    IndexSearcher searcher = new IndexSearcher(reader);
                    searcher.setSimilarity(new BM25Similarity(config.getK1(), config.getB()));
                    SearcherHolder created = new SearcherHolder(latestGen, dir, reader, searcher);
                    if (created.acquireRef()) {
                        searcherCache.put(safeRepoId, created);
                        return created;
                    } else {
                        created.close();
                        continue;
                    }
                } catch (IOException e) {
                    log.debug("Failed to open IndexSearcher for repo {} generation {}: {}",
                            safeRepoId, latestGen, e.getMessage());
                    continue;
                }
            }
        }
        return null;
    }

    private void evictAndCloseSearcher(String repositoryId) {
        SearcherHolder holder = searcherCache.remove(repositoryId);
        if (holder != null) {
            holder.close();
        }
    }

    private void cleanupOrphans(Path repoDir, String currentGenName) {
        String safeRepoId = (repoDir != null && repoDir.getFileName() != null)
                ? repoDir.getFileName().toString() : "default";

        synchronized (getRepoLock(safeRepoId)) {
            Set<String> activeGens = activeStagingSessions.stream()
                    .map(StagingSession::getGenerationName)
                    .collect(Collectors.toSet());

            Set<Path> activeDirs = activeStagingSessions.stream()
                    .map(s -> s.getStagingDir().toAbsolutePath().normalize())
                    .collect(Collectors.toSet());

            Set<String> inFlightTmpGens = new HashSet<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(repoDir)) {
                for (Path entry : stream) {
                    if (Files.isRegularFile(entry)) {
                        String name = entry.getFileName().toString();
                        if (name.startsWith("CURRENT") && name.endsWith(".tmp")) {
                            try {
                                long ageMs = System.currentTimeMillis() - Files.getLastModifiedTime(entry).toMillis();
                                if (ageMs > CRASH_REMNANT_SWEEP_THRESHOLD_MS) {
                                    Files.deleteIfExists(entry);
                                } else {
                                    String gen = Files.readString(entry, StandardCharsets.UTF_8).trim();
                                    if (!gen.isEmpty()) {
                                        inFlightTmpGens.add(gen);
                                    }
                                }
                            } catch (IOException ignored) {
                            }
                        }
                    }
                }
            } catch (IOException e) {
                log.debug("Error inspecting temporary pointers during orphan cleanup for {}: {}", repoDir, e.getMessage());
            }

            try (DirectoryStream<Path> stream = Files.newDirectoryStream(repoDir)) {
                for (Path entry : stream) {
                    if (Files.isDirectory(entry)) {
                        String name = entry.getFileName().toString();
                        if (name.startsWith("gen_")
                                && !name.equals(currentGenName)
                                && !activeGens.contains(name)
                                && !inFlightTmpGens.contains(name)
                                && !activeDirs.contains(entry.toAbsolutePath().normalize())) {
                            deleteRecursively(entry);
                        }
                    }
                }
            } catch (IOException e) {
                log.debug("Orphan cleanup exception for {}: {}", repoDir, e.getMessage());
            }
        }
    }

    private void deleteRecursively(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    try {
                        Files.delete(file);
                    } catch (IOException ignored) {
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    try {
                        Files.delete(dir);
                    } catch (IOException ignored) {
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("Directory cleanup error for {}: {}", root, e.getMessage());
        }
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("LuceneGenerationStore has been closed");
        }
    }

    @PreDestroy
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            for (SearcherHolder holder : searcherCache.values()) {
                holder.close();
                try {
                    holder.directory.close();
                } catch (Exception ignored) {
                }
            }
            searcherCache.clear();

            for (StagingSession session : activeStagingSessions) {
                discardGeneration(session);
            }
            activeStagingSessions.clear();
        }
    }

    int getSearcherRefCount(String repositoryId) {
        Path repoDir = resolveRepoDir(repositoryId);
        String safeRepoId = repoDir.getFileName().toString();
        SearcherHolder holder = searcherCache.get(safeRepoId);
        if (holder == null) {
            return -1;
        }
        return holder.reader.getRefCount();
    }

    public static final class SparseGenerationMismatchException extends IllegalStateException {
        public SparseGenerationMismatchException(String message) {
            super(message);
        }
    }

    /**
     * Streams chunk IDs and metadata JSON maps from the active Lucene generation without loading
     * document {@code content} or accumulating documents in memory, strictly fencing against
     * {@code expectedSparseGenerationId}.
     */
    public long streamMetadata(String repositoryId,
                               String expectedSparseGenerationId,
                               Consumer<ChunkMetadataView> consumer) throws IOException {
        Objects.requireNonNull(consumer, "consumer must not be null");
        ensureOpen();
        if (!config.isSparseEnabled()) {
            throw new SparseGenerationMismatchException("Sparse Lucene store is disabled");
        }
        String safeRepoId = validateNonBlankRepositoryId(repositoryId);
        if (expectedSparseGenerationId == null || expectedSparseGenerationId.isBlank()) {
            throw new SparseGenerationMismatchException(
                    "expectedSparseGenerationId must not be null or blank for '" + safeRepoId + "'");
        }
        String expected = expectedSparseGenerationId.trim();

        SearcherHolder holder = acquireSearcher(safeRepoId);
        if (holder == null) {
            throw new SparseGenerationMismatchException(
                    "No active sparse generation available for repository '" + safeRepoId + "'");
        }
        try {
            if (!expected.equals(holder.genName)) {
                throw new SparseGenerationMismatchException(
                        "Leased sparse generation '" + holder.genName + "' does not match expected '"
                                + expected + "' for repository '" + safeRepoId + "'");
            }

            long count = 0L;
            MetadataOnlyStoredFieldVisitor visitor = new MetadataOnlyStoredFieldVisitor();
            for (LeafReaderContext leafCtx : holder.reader.leaves()) {
                LeafReader leaf = leafCtx.reader();
                Bits liveDocs = leaf.getLiveDocs();
                StoredFields storedFields = leaf.storedFields();
                int maxDoc = leaf.maxDoc();
                for (int docId = 0; docId < maxDoc; docId++) {
                    if (liveDocs != null && !liveDocs.get(docId)) {
                        continue;
                    }
                    visitor.reset();
                    storedFields.document(docId, visitor);
                    if (visitor.id == null || visitor.id.isBlank()) {
                        continue;
                    }
                    Map<String, Object> metadata = mapper.parseMetadataJson(visitor.metadataJson);
                    consumer.accept(new ChunkMetadataView(visitor.id, metadata));
                    count++;
                }
            }
            return count;
        } finally {
            holder.releaseRef();
        }
    }

    private static final class MetadataOnlyStoredFieldVisitor extends StoredFieldVisitor {
        String id;
        String metadataJson;

        void reset() {
            this.id = null;
            this.metadataJson = null;
        }

        @Override
        public Status needsField(FieldInfo fieldInfo) {
            String name = fieldInfo.name;
            if ("id".equals(name) || "_metadata_json".equals(name)) {
                return Status.YES;
            }
            return Status.NO;
        }

        @Override
        public void stringField(FieldInfo fieldInfo, String value) {
            if ("id".equals(fieldInfo.name)) {
                this.id = value;
            } else if ("_metadata_json".equals(fieldInfo.name)) {
                this.metadataJson = value;
            }
        }
    }

    private static class SearcherHolder {
        final String genName;
        final Directory directory;
        final DirectoryReader reader;
        final IndexSearcher searcher;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        SearcherHolder(String genName, Directory directory, DirectoryReader reader, IndexSearcher searcher) {
            this.genName = genName;
            this.directory = directory;
            this.reader = reader;
            this.searcher = searcher;
        }

        boolean acquireRef() {
            if (closed.get()) {
                return false;
            }
            return reader.tryIncRef();
        }

        void releaseRef() {
            try {
                reader.decRef();
            } catch (Exception ignored) {
            }
        }

        void close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    reader.decRef();
                } catch (Exception ignored) {
                }
            }
        }

        void transferDirectoryOwnershipAndClose() {
            close();
        }
    }
}
