package com.shravan.jcode_intelligence.parser;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.cache.Cache;
import com.github.javaparser.resolution.cache.CacheStats;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.cache.DefaultCacheStats;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import com.shravan.jcode_intelligence.enrichment.WorkspaceFingerprint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared utilities for fast, bounded, per-worker JavaParser {@link TypeSolver} construction
 * and deterministic work-stealing parallel extraction across files.
 */
public final class TypeSolverSupport {

    private static final Logger log = LoggerFactory.getLogger(TypeSolverSupport.class);

    public static final int DEFAULT_MAX_WORKERS = 4;

    private static final Pattern PACKAGE_DECL_PATTERN =
            Pattern.compile("^\\s*package\\s+([a-zA-Z_][a-zA-Z0-9_.]*)\\s*;");
    private static final Pattern TYPE_DECL_START_PATTERN =
            Pattern.compile("^\\s*(?:public|protected|private|abstract|final|sealed|non-sealed|static)?\\s*"
                    + "(?:class|interface|enum|record|@interface)\\b");
    private static final List<String> IGNORED_BUILD_ROOT_SEGMENTS = List.of(
            "/.mvn/", "/target/", "/build/"
    );
    private static final List<String> IGNORED_FIXTURE_SEGMENTS = List.of(
            "/test_sourcecode/", "/src/test/resources/", "/test-resources/"
    );
    private static final long JAVAPARSER_SOLVER_CACHE_LIMIT = 64L;
    private static final int POSITIVE_TYPE_CACHE_LIMIT = 256;
    private static final int NEGATIVE_TYPE_CACHE_LIMIT = 16_384;
    private static final int PROGRESS_LOG_INTERVAL = 200;
    private static final long SLOW_FILE_WARN_THRESHOLD_MS = 2_000L;

    private TypeSolverSupport() {
    }

    /**
     * Infers source root directories from package declarations and standard Maven/Gradle paths
     * without loading full source files into memory and excluding build/test-fixture trees
     * when real project source roots are present.
     */
    public static Set<Path> inferSourceRoots(Path projectRoot, List<Path> eligibleFiles) {
        Path absProjectRoot = projectRoot != null ? projectRoot.toAbsolutePath().normalize() : null;
        Set<Path> roots = new LinkedHashSet<>();
        Set<Path> fallbackRoots = new LinkedHashSet<>();

        if (eligibleFiles != null) {
            for (Path file : eligibleFiles) {
                if (file == null) {
                    continue;
                }
                Path abs = file.toAbsolutePath().normalize();
                Path candidate = inferSourceRootForFile(abs);
                if (candidate == null) {
                    continue;
                }
                if (isIgnoredSolverPath(candidate, abs, absProjectRoot)) {
                    fallbackRoots.add(candidate);
                } else {
                    roots.add(candidate);
                }
            }
        }
        if (roots.isEmpty() && !fallbackRoots.isEmpty()) {
            roots.addAll(fallbackRoots);
        }
        if (absProjectRoot != null) {
            Path mainJava = absProjectRoot.resolve("src").resolve("main").resolve("java");
            Path testJava = absProjectRoot.resolve("src").resolve("test").resolve("java");
            if (Files.isDirectory(mainJava)) {
                roots.add(mainJava);
            }
            if (Files.isDirectory(testJava)) {
                roots.add(testJava);
            }
            if (roots.isEmpty() && Files.isDirectory(absProjectRoot)) {
                roots.add(absProjectRoot);
            }
        }
        return roots;
    }

    private static Path inferSourceRootForFile(Path absFile) {
        try {
            String pkg = readPackageName(absFile);
            if (pkg != null) {
                int depth = pkg.split("\\.").length + 1;
                Path candidate = absFile;
                for (int i = 0; i < depth && candidate != null; i++) {
                    candidate = candidate.getParent();
                }
                return candidate;
            }
            return absFile.getParent();
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String readPackageName(Path absFile) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(absFile)) {
            boolean inBlockComment = false;
            String line;
            while ((line = reader.readLine()) != null) {
                StringBuilder code = new StringBuilder(line.length());
                int len = line.length();
                for (int i = 0; i < len; i++) {
                    char c = line.charAt(i);
                    if (inBlockComment) {
                        if (c == '*' && i + 1 < len && line.charAt(i + 1) == '/') {
                            inBlockComment = false;
                            i++;
                            code.append(' ');
                        }
                    } else if (c == '/' && i + 1 < len) {
                        char next = line.charAt(i + 1);
                        if (next == '/') {
                            break;
                        }
                        if (next == '*') {
                            inBlockComment = true;
                            i++;
                        } else {
                            code.append(c);
                        }
                    } else {
                        code.append(c);
                    }
                }
                if (code.isEmpty()) {
                    continue;
                }
                Matcher pkgMatcher = PACKAGE_DECL_PATTERN.matcher(code);
                if (pkgMatcher.find()) {
                    return pkgMatcher.group(1);
                }
                if (TYPE_DECL_START_PATTERN.matcher(code).find()) {
                    break;
                }
            }
        }
        return null;
    }

    private static boolean isIgnoredSolverPath(Path candidateRoot, Path absFile, Path absProjectRoot) {
        String relRoot = relativizeNormalized(candidateRoot, absProjectRoot);
        for (String segment : IGNORED_BUILD_ROOT_SEGMENTS) {
            if (relRoot.contains(segment)) {
                return true;
            }
        }
        String relFile = relativizeNormalized(absFile, absProjectRoot);
        for (String segment : IGNORED_FIXTURE_SEGMENTS) {
            if (relFile.contains(segment)) {
                return true;
            }
        }
        return false;
    }

    private static String relativizeNormalized(Path absPath, Path absProjectRoot) {
        String checkPath;
        if (absProjectRoot != null && absPath.startsWith(absProjectRoot)) {
            checkPath = absProjectRoot.relativize(absPath).toString();
        } else {
            checkPath = absPath.toString();
        }
        return "/" + checkPath.replace('\\', '/').toLowerCase(Locale.ROOT) + "/";
    }

    /**
     * Per-worker parser and symbol-solver bundle owned exclusively by a single worker thread.
     */
    public record WorkerContext(Path projectRoot, TypeSolver typeSolver, JavaParser javaParser) {
    }

    /**
     * Builds a dedicated per-worker {@link TypeSolver} wrapped in a bounded cache.
     * Note: JavaParser's {@link JavaParserTypeSolver} and AST nodes are not thread-safe across
     * threads, so each worker thread must own its own instance.
     */
    public static TypeSolver createTypeSolver(Set<Path> sourceRoots) {
        return createTypeSolver(sourceRoots, null, null);
    }

    /**
     * Builds a dedicated per-worker {@link TypeSolver} wrapped in a bounded cache and,
     * when {@code solverDigestConsumer} is supplied, records the SHA-256 digest of every
     * workspace file parsed by {@link JavaParserTypeSolver} while parsing those exact captured bytes.
     */
    public static TypeSolver createTypeSolver(Set<Path> sourceRoots,
                                            Path workspaceRoot,
                                            Consumer<WorkspaceFingerprint.FileEntry> solverDigestConsumer) {
        ParserConfiguration solverConfig = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21);
        CombinedTypeSolver combined = new CombinedTypeSolver();
        if (sourceRoots != null) {
            long perRootCacheLimit = (sourceRoots.size() > 8)
                    ? Math.max(8L, Math.min(JAVAPARSER_SOLVER_CACHE_LIMIT, 512L / sourceRoots.size()))
                    : JAVAPARSER_SOLVER_CACHE_LIMIT;
            int cacheMax = (int) Math.max(8L, perRootCacheLimit);
            for (Path root : sourceRoots) {
                try {
                    if (root != null && Files.isDirectory(root)) {
                        if (solverDigestConsumer != null && workspaceRoot != null) {
                            JavaParser solverParser = new JavaParser(solverConfig);
                            combined.add(new JavaParserTypeSolver(
                                    root,
                                    solverParser,
                                    new DigestCapturingParsedFilesCache(
                                            cacheMax, solverParser, workspaceRoot, solverDigestConsumer),
                                    new BoundedSolverCache<>(cacheMax),
                                    new BoundedSolverCache<>(cacheMax)));
                        } else {
                            combined.add(new JavaParserTypeSolver(root, solverConfig, perRootCacheLimit));
                        }
                    }
                } catch (Exception e) {
                    log.debug("Skipping JavaParserTypeSolver for {}: {}", root, e.getMessage());
                }
            }
        }
        // Strictly restrict reflection resolution to JRE types so ASTra's own runtime classpath never leaks into target repos.
        combined.add(new ReflectionTypeSolver(true));
        return new CachingTypeSolver(combined, POSITIVE_TYPE_CACHE_LIMIT, NEGATIVE_TYPE_CACHE_LIMIT);
    }

    private static final class DigestCapturingParsedFilesCache implements Cache<Path, Optional<CompilationUnit>> {
        private final BoundedSolverCache<Path, Optional<CompilationUnit>> delegate;
        private final JavaParser javaParser;
        private final Path normRoot;
        private final Consumer<WorkspaceFingerprint.FileEntry> solverDigestConsumer;

        private DigestCapturingParsedFilesCache(int maxEntries,
                                                JavaParser javaParser,
                                                Path workspaceRoot,
                                                Consumer<WorkspaceFingerprint.FileEntry> solverDigestConsumer) {
            this.delegate = new BoundedSolverCache<>(maxEntries);
            this.javaParser = javaParser;
            this.normRoot = workspaceRoot.toAbsolutePath().normalize();
            this.solverDigestConsumer = solverDigestConsumer;
        }

        @Override
        public void put(Path key, Optional<CompilationUnit> value) {
            delegate.put(key.toAbsolutePath().normalize(), value);
        }

        @Override
        public Optional<Optional<CompilationUnit>> get(Path key) {
            Path absFile = key.toAbsolutePath().normalize();
            Optional<Optional<CompilationUnit>> cached = delegate.get(absFile);
            if (cached.isPresent()) {
                return cached;
            }
            if (!Files.exists(absFile) || !Files.isRegularFile(absFile)) {
                // An outer-empty cache result would allow the type solver to reopen the file.
                return Optional.of(Optional.empty());
            }
            try {
                byte[] rawBytes = Files.readAllBytes(absFile);
                if (absFile.startsWith(normRoot)) {
                    WorkspaceFingerprint.FileEntry entry =
                            WorkspaceFingerprint.digestBytes(normRoot, absFile, rawBytes);
                    solverDigestConsumer.accept(entry);
                }
                Charset encoding = javaParser.getParserConfiguration().getCharacterEncoding();
                Optional<CompilationUnit> parsed;
                synchronized (javaParser) {
                    try (ByteArrayInputStream bais = new ByteArrayInputStream(rawBytes)) {
                        parsed = javaParser.parse(bais, encoding).getResult();
                    }
                }
                parsed.ifPresent(cu -> {
                    cu.setStorage(absFile, encoding);
                    JavaProjectParser.attachRelativePath(cu, absFile, normRoot);
                });
                delegate.put(absFile, parsed);
                return Optional.of(parsed);
            } catch (IOException e) {
                log.debug("Failed captured-bytes parse in JavaParserTypeSolver for {}: {}", absFile, e.getMessage());
                return Optional.of(Optional.empty());
            }
        }

        @Override
        public void remove(Path key) {
            delegate.remove(key.toAbsolutePath().normalize());
        }

        @Override
        public void removeAll() {
            delegate.removeAll();
        }

        @Override
        public boolean contains(Path key) {
            return delegate.contains(key.toAbsolutePath().normalize());
        }

        @Override
        public long size() {
            return delegate.size();
        }

        @Override
        public boolean isEmpty() {
            return delegate.isEmpty();
        }

        @Override
        public CacheStats stats() {
            return delegate.stats();
        }
    }

    private static final class BoundedSolverCache<K, V> implements Cache<K, V> {
        private final Map<K, V> map;

        private BoundedSolverCache(int maxEntries) {
            this.map = new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                    return size() > maxEntries;
                }
            };
        }

        @Override
        public void put(K key, V value) {
            map.put(key, value);
        }

        @Override
        public Optional<V> get(K key) {
            return Optional.ofNullable(map.get(key));
        }

        @Override
        public void remove(K key) {
            map.remove(key);
        }

        @Override
        public void removeAll() {
            map.clear();
        }

        @Override
        public boolean contains(K key) {
            return map.containsKey(key);
        }

        @Override
        public long size() {
            return map.size();
        }

        @Override
        public boolean isEmpty() {
            return map.isEmpty();
        }

        @Override
        public CacheStats stats() {
            return new DefaultCacheStats();
        }
    }

    /**
     * Builds a per-worker {@link JavaParser} configured for Java 21 with {@link JavaSymbolSolver}.
     */
    public static JavaParser createJavaParser(TypeSolver typeSolver) {
        ParserConfiguration config = new ParserConfiguration();
        config.setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21);
        if (typeSolver != null) {
            config.setSymbolResolver(new JavaSymbolSolver(typeSolver));
        }
        return new JavaParser(config);
    }

    /**
     * Reads {@code file} bytes once, records the SHA-256 file digest for TOCTOU parity verification,
     * and parses those exact same bytes with {@code javaParser} while preserving compilation-unit storage metadata.
     */
    public static ParseResult<CompilationUnit> parseAndDigestFile(
            JavaParser javaParser,
            Path workspaceRoot,
            Path file,
            Map<String, WorkspaceFingerprint.FileEntry> observedDigests) throws IOException {
        Objects.requireNonNull(javaParser, "javaParser must not be null");
        Objects.requireNonNull(file, "file must not be null");

        Path absFile = file.toAbsolutePath().normalize();
        byte[] rawBytes = Files.readAllBytes(absFile);
        if (observedDigests != null && workspaceRoot != null) {
            WorkspaceFingerprint.FileEntry entry = WorkspaceFingerprint.digestBytes(workspaceRoot, absFile, rawBytes);
            observedDigests.put(entry.relativePath(), entry);
        }
        Charset encoding = javaParser.getParserConfiguration().getCharacterEncoding();
        ParseResult<CompilationUnit> result;
        try (ByteArrayInputStream bais = new ByteArrayInputStream(rawBytes);
             InputStreamReader reader = new InputStreamReader(bais, encoding)) {
            result = javaParser.parse(reader);
        }
        result.getResult().ifPresent(cu -> {
            cu.setStorage(absFile, encoding);
            JavaProjectParser.attachRelativePath(cu, absFile, workspaceRoot);
        });
        return result;
    }

    /**
     * Processes {@code files} across up to {@code maxWorkers} threads, creating one isolated
     * worker context per thread via {@code workerContextSupplier} and returning outputs in the
     * exact input file order. Any thrown {@link Error} or {@link RuntimeException} aborts waiting
     * workers and propagates without masking {@link OutOfMemoryError}.
     */
    public static <C> void forEachFileWithPerWorkerContext(
            Path projectRoot,
            List<Path> files,
            int maxWorkers,
            BiConsumer<WorkerContext, Path> fileConsumer) {
        forEachFileWithPerWorkerContext(
                "streaming-file-workers",
                projectRoot != null && projectRoot.getFileName() != null ? projectRoot.getFileName().toString() : "default",
                projectRoot,
                files,
                maxWorkers,
                fileConsumer);
    }

    public static void forEachFileWithPerWorkerContext(
            String stageName,
            String repositoryId,
            Path projectRoot,
            List<Path> files,
            int maxWorkers,
            BiConsumer<WorkerContext, Path> fileConsumer) {
        Objects.requireNonNull(fileConsumer, "fileConsumer must not be null");
        Set<Path> sourceRoots = inferSourceRoots(projectRoot, files);
        forEachFileWithPerWorkerContext(
                stageName,
                repositoryId,
                projectRoot,
                files,
                maxWorkers,
                () -> {
                    TypeSolver solver = createTypeSolver(sourceRoots);
                    return new WorkerContext(projectRoot, solver, createJavaParser(solver));
                },
                fileConsumer);
    }

    /**
     * Streams {@code files} across up to {@code maxWorkers} threads without accumulating per-file results
     * in memory, using one isolated worker context per thread.
     */
    public static <C> void forEachFileWithPerWorkerContext(
            String stageName,
            String repositoryId,
            List<Path> files,
            int maxWorkers,
            Supplier<C> workerContextSupplier,
            BiConsumer<C, Path> fileConsumer) {
        forEachFileWithPerWorkerContext(
                stageName,
                repositoryId,
                null,
                files,
                maxWorkers,
                workerContextSupplier,
                fileConsumer);
    }

    /**
     * Streams {@code files} across up to {@code maxWorkers} threads with explicit {@code projectRoot}
     * for relative-path worker telemetry without accumulating per-file results in memory.
     */
    public static <C> void forEachFileWithPerWorkerContext(
            String stageName,
            String repositoryId,
            Path projectRoot,
            List<Path> files,
            int maxWorkers,
            Supplier<C> workerContextSupplier,
            BiConsumer<C, Path> fileConsumer) {
        Objects.requireNonNull(workerContextSupplier, "workerContextSupplier must not be null");
        Objects.requireNonNull(fileConsumer, "fileConsumer must not be null");
        executeFilesWithPerWorkerContext(
                stageName,
                repositoryId,
                projectRoot,
                files,
                maxWorkers,
                workerContextSupplier,
                fileConsumer,
                null);
    }

    public static <C, R> List<R> mapFilesWithPerWorkerContext(
            String stageName,
            String repositoryId,
            List<Path> files,
            int maxWorkers,
            Supplier<C> workerContextSupplier,
            BiFunction<C, Path, R> fileMapper) {
        if (files == null || files.isEmpty()) {
            return List.of();
        }
        int total = files.size();
        AtomicReferenceArray<R> results = new AtomicReferenceArray<>(total);
        executeFilesWithPerWorkerContext(
                stageName,
                repositoryId,
                null,
                files,
                maxWorkers,
                workerContextSupplier,
                (ctx, file) -> {
                    // unused in mapped mode; indexed callback below sets results[idx]
                },
                (ctx, idx, file) -> results.set(idx, fileMapper.apply(ctx, file)));

        List<R> ordered = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            ordered.add(results.get(i));
        }
        return ordered;
    }

    @FunctionalInterface
    private interface IndexedWorkerTask<C> {
        void accept(C ctx, int index, Path file);
    }

    private static <C> void executeFilesWithPerWorkerContext(
            String stageName,
            String repositoryId,
            Path projectRoot,
            List<Path> files,
            int maxWorkers,
            Supplier<C> workerContextSupplier,
            BiConsumer<C, Path> unindexedConsumer,
            IndexedWorkerTask<C> indexedTask) {
        if (files == null || files.isEmpty()) {
            return;
        }
        Path normalizedRoot = projectRoot != null ? projectRoot.toAbsolutePath().normalize() : null;
        int total = files.size();
        int available = Math.max(1, Runtime.getRuntime().availableProcessors());
        int configuredWorkers = Math.min(Math.max(1, maxWorkers), Math.min(total, available));
        int effectiveWorkers = (total < 4 || configuredWorkers <= 1) ? 1 : configuredWorkers;
        boolean streamingMode = (indexedTask == null);

        if (streamingMode) {
            log.info("[STAGE-2 EXTRACT] repo='{}' files={} workers={}", repositoryId, total, effectiveWorkers);
        } else if (effectiveWorkers > 1) {
            log.info("Starting {} across {} file(s) using {} worker(s) (repo='{}')",
                    stageName, total, effectiveWorkers, repositoryId);
        }

        long startNanos = System.nanoTime();
        AtomicInteger totalFailed = new AtomicInteger(0);
        AtomicInteger completed = new AtomicInteger(0);

        if (effectiveWorkers <= 1) {
            String workerName = Thread.currentThread().getName();
            long workerStartNanos = System.nanoTime();
            int workerProcessed = 0;
            int workerFailed = 0;
            if (streamingMode) {
                log.info("[STAGE-2 WORKER START] repo='{}' worker='{}'", repositoryId, workerName);
            }
            try {
                C ctx = workerContextSupplier.get();
                for (int i = 0; i < total; i++) {
                    Path file = files.get(i);
                    String relFile = formatTelemetryFilePath(normalizedRoot, file);
                    long fileStartNanos = System.nanoTime();
                    try {
                        if (indexedTask != null) {
                            indexedTask.accept(ctx, i, file);
                        } else {
                            unindexedConsumer.accept(ctx, file);
                        }
                        workerProcessed++;
                        long fileElapsedMs = (System.nanoTime() - fileStartNanos) / 1_000_000L;
                        if (streamingMode) {
                            logWorkerFileTiming(repositoryId, workerName, relFile, fileElapsedMs);
                        }
                        int done = completed.incrementAndGet();
                        if (streamingMode && (done % PROGRESS_LOG_INTERVAL == 0 || done == total)) {
                            int pct = (int) Math.round(done * 100.0 / total);
                            log.info("[STAGE-2 EXTRACT] repo='{}' progress={}/{} ({}%)",
                                    repositoryId, done, total, pct);
                        }
                    } catch (Throwable t) {
                        if (t instanceof Exception || t instanceof LinkageError) {
                            workerFailed++;
                            totalFailed.incrementAndGet();
                            if (streamingMode) {
                                logWorkerFileError(repositoryId, workerName, relFile, t);
                            }
                        }
                        throw t;
                    }
                }
            } finally {
                if (streamingMode) {
                    long workerElapsedMs = (System.nanoTime() - workerStartNanos) / 1_000_000L;
                    double avgMs = workerProcessed > 0 ? (double) workerElapsedMs / workerProcessed : 0.0;
                    log.info("[STAGE-2 WORKER DONE] repo='{}' worker='{}' files={} failed={} elapsedMs={} avgMs={}",
                            repositoryId, workerName, workerProcessed, workerFailed, workerElapsedMs,
                            String.format(Locale.ROOT, "%.1f", avgMs));
                }
            }
            if (streamingMode) {
                long extractMs = (System.nanoTime() - startNanos) / 1_000_000L;
                log.info("[STAGE-2 EXTRACT] repo='{}' completed files={} failed={} extractMs={}",
                        repositoryId, completed.get(), totalFailed.get(), extractMs);
            }
            return;
        }

        AtomicInteger nextIndex = new AtomicInteger(0);
        AtomicReference<Throwable> firstError = new AtomicReference<>();

        AtomicInteger threadNum = new AtomicInteger(1);
        ExecutorService pool = Executors.newFixedThreadPool(effectiveWorkers, runnable -> {
            Thread t = new Thread(runnable, stageName + "-worker-" + threadNum.getAndIncrement());
            t.setDaemon(true);
            return t;
        });

        try {
            CompletionService<Void> completionService = new ExecutorCompletionService<>(pool);
            List<Future<Void>> futures = new ArrayList<>(effectiveWorkers);
            for (int w = 0; w < effectiveWorkers; w++) {
                futures.add(completionService.submit(() -> {
                    String workerName = Thread.currentThread().getName();
                    long workerStartNanos = System.nanoTime();
                    int workerProcessed = 0;
                    int workerFailed = 0;
                    if (streamingMode) {
                        log.info("[STAGE-2 WORKER START] repo='{}' worker='{}'", repositoryId, workerName);
                    }
                    try {
                        C ctx = workerContextSupplier.get();
                        while (firstError.get() == null) {
                            int idx = nextIndex.getAndIncrement();
                            if (idx >= total) {
                                break;
                            }
                            Path file = files.get(idx);
                            String relFile = formatTelemetryFilePath(normalizedRoot, file);
                            long fileStartNanos = System.nanoTime();
                            try {
                                if (indexedTask != null) {
                                    indexedTask.accept(ctx, idx, file);
                                } else {
                                    unindexedConsumer.accept(ctx, file);
                                }
                                workerProcessed++;
                                long fileElapsedMs = (System.nanoTime() - fileStartNanos) / 1_000_000L;
                                if (streamingMode) {
                                    logWorkerFileTiming(repositoryId, workerName, relFile, fileElapsedMs);
                                }
                            } catch (Throwable fileEx) {
                                if (fileEx instanceof Exception || fileEx instanceof LinkageError) {
                                    workerFailed++;
                                    totalFailed.incrementAndGet();
                                    if (streamingMode) {
                                        logWorkerFileError(repositoryId, workerName, relFile, fileEx);
                                    }
                                }
                                throw fileEx;
                            }
                            int done = completed.incrementAndGet();
                            if (done % PROGRESS_LOG_INTERVAL == 0 || done == total) {
                                if (streamingMode) {
                                    int pct = (int) Math.round(done * 100.0 / total);
                                    log.info("[STAGE-2 EXTRACT] repo='{}' progress={}/{} ({}%)",
                                            repositoryId, done, total, pct);
                                } else {
                                    log.info("{} progress: {}/{} file(s) (repo='{}')",
                                            stageName, done, total, repositoryId);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        firstError.compareAndSet(null, t);
                    } finally {
                        if (streamingMode) {
                            long workerElapsedMs = (System.nanoTime() - workerStartNanos) / 1_000_000L;
                            double avgMs = workerProcessed > 0 ? (double) workerElapsedMs / workerProcessed : 0.0;
                            log.info("[STAGE-2 WORKER DONE] repo='{}' worker='{}' files={} failed={} elapsedMs={} avgMs={}",
                                    repositoryId, workerName, workerProcessed, workerFailed, workerElapsedMs,
                                    String.format(Locale.ROOT, "%.1f", avgMs));
                        }
                    }
                    return null;
                }));
            }
            for (int w = 0; w < effectiveWorkers; w++) {
                try {
                    Future<Void> completedFuture = completionService.take();
                    completedFuture.get();
                    if (firstError.get() != null) {
                        for (Future<Void> f : futures) {
                            f.cancel(true);
                        }
                        break;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    firstError.compareAndSet(null, new IllegalStateException(stageName + " interrupted", ie));
                    for (Future<Void> f : futures) {
                        f.cancel(true);
                    }
                    break;
                } catch (Exception e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    firstError.compareAndSet(null, cause);
                    for (Future<Void> f : futures) {
                        f.cancel(true);
                    }
                    break;
                }
            }
        } finally {
            pool.shutdownNow();
        }

        Throwable failure = firstError.get();
        if (failure != null) {
            if (failure instanceof Error err) {
                throw err;
            }
            if (failure instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(stageName + " failed: " + failure.getMessage(), failure);
        }

        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        if (streamingMode) {
            log.info("[STAGE-2 EXTRACT] repo='{}' completed files={} failed={} extractMs={}",
                    repositoryId, completed.get(), totalFailed.get(), elapsedMs);
        } else {
            log.info("Completed {} across {} file(s) in {} ms (repo='{}')",
                    stageName, total, elapsedMs, repositoryId);
        }
    }

    private static void logWorkerFileTiming(String repositoryId, String workerName, String relFile, long elapsedMs) {
        if (elapsedMs >= SLOW_FILE_WARN_THRESHOLD_MS) {
            log.warn("[STAGE-2 WORKER SLOW] repo='{}' worker='{}' file='{}' elapsedMs={}",
                    repositoryId, workerName, relFile, elapsedMs);
        } else if (log.isDebugEnabled()) {
            log.debug("[STAGE-2 WORKER FILE] repo='{}' worker='{}' file='{}' elapsedMs={}",
                    repositoryId, workerName, relFile, elapsedMs);
        }
    }

    private static void logWorkerFileError(String repositoryId, String workerName, String relFile, Throwable t) {
        String errDetail = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
        log.warn("[STAGE-2 WORKER ERROR] repo='{}' worker='{}' file='{}' error='{}'",
                repositoryId, workerName, relFile, errDetail);
    }

    private static String formatTelemetryFilePath(Path normalizedRoot, Path file) {
        if (file == null) {
            return "<unknown>";
        }
        try {
            if (normalizedRoot != null) {
                Path absFile = file.toAbsolutePath().normalize();
                if (absFile.startsWith(normalizedRoot)) {
                    return normalizedRoot.relativize(absFile).toString().replace('\\', '/');
                }
            }
        } catch (Exception ignored) {
            // Fall back to filename below
        }
        return file.getFileName() != null ? file.getFileName().toString() : file.toString();
    }

    /**
     * Bounded LRU per-worker {@link TypeSolver} cache so negative lookups (e.g. {@code java.lang.*}
     * checked against all source roots) resolve in O(1) with zero retained AST memory, while only a
     * small hot working set of solved declarations is kept strongly referenced.
     */
    static final class CachingTypeSolver implements TypeSolver {

        private final TypeSolver delegate;
        private final Map<String, SymbolReference<ResolvedReferenceTypeDeclaration>> positiveCache;
        private final Map<String, Boolean> negativeCache;
        private TypeSolver parent;

        CachingTypeSolver(TypeSolver delegate, int maxPositiveEntries, int maxNegativeEntries) {
            this.delegate = delegate;
            this.delegate.setParent(this);
            this.positiveCache = new LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        Map.Entry<String, SymbolReference<ResolvedReferenceTypeDeclaration>> eldest) {
                    return size() > maxPositiveEntries;
                }
            };
            this.negativeCache = new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > maxNegativeEntries;
                }
            };
        }

        @Override
        public TypeSolver getParent() {
            return parent;
        }

        @Override
        public void setParent(TypeSolver parent) {
            this.parent = parent;
        }

        @Override
        public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveType(String name) {
            if (name == null || name.isBlank()) {
                return SymbolReference.unsolved();
            }
            if (Boolean.TRUE.equals(negativeCache.get(name))) {
                return SymbolReference.unsolved();
            }
            SymbolReference<ResolvedReferenceTypeDeclaration> cached = positiveCache.get(name);
            if (cached != null) {
                return cached;
            }
            SymbolReference<ResolvedReferenceTypeDeclaration> resolved;
            try {
                resolved = delegate.tryToSolveType(name);
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (LinkageError le) {
                log.debug("LinkageError solving type '{}': {}", name, le.toString());
                negativeCache.put(name, Boolean.TRUE);
                return SymbolReference.unsolved();
            }
            if (resolved.isSolved()) {
                positiveCache.put(name, resolved);
            } else {
                negativeCache.put(name, Boolean.TRUE);
            }
            return resolved;
        }

        @Override
        public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveTypeInModule(
                String qualifiedModuleName, String simpleTypeName) {
            try {
                return delegate.tryToSolveTypeInModule(qualifiedModuleName, simpleTypeName);
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (LinkageError le) {
                log.debug("LinkageError solving type '{}.{}': {}", qualifiedModuleName, simpleTypeName, le.toString());
                return SymbolReference.unsolved();
            }
        }
    }
}
