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
import com.github.javaparser.symbolsolver.cache.NoCache;
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade;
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
import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
    public static final long DEFAULT_EXECUTOR_SHUTDOWN_WAIT_MS = 15_000L;
    public static final long DEFAULT_TEARDOWN_LOG_COOLDOWN_MS = 60_000L;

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
    public static final int DEFAULT_SOLVER_PARSED_FILES_CACHE_LIMIT = 192;
    public static final int DEFAULT_SOLVER_ROTATION_FILES = 500;
    public static final int COMBINED_SOLVER_TYPE_CACHE_LIMIT = 512;
    public static final int FOUND_TYPES_CACHE_LIMIT = 16_384;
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
        ParserConfiguration solverConfig = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21);
        CombinedTypeSolver combined = new CombinedTypeSolver();
        if (sourceRoots != null) {
            long perRootCacheLimit = (sourceRoots.size() > 8)
                    ? Math.max(8L, Math.min(JAVAPARSER_SOLVER_CACHE_LIMIT, 512L / sourceRoots.size()))
                    : JAVAPARSER_SOLVER_CACHE_LIMIT;
            for (Path root : sourceRoots) {
                try {
                    if (root != null && Files.isDirectory(root)) {
                        combined.add(new JavaParserTypeSolver(root, solverConfig, perRootCacheLimit));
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

    /**
     * Builds a dedicated per-worker {@link TypeSolver} wrapped in bounded soft-valued caches and,
     * when {@code solverDigestConsumer} is supplied, records the SHA-256 digest of every
     * workspace file parsed by {@link JavaParserTypeSolver} while parsing those exact captured bytes.
     */
    public static TypeSolver createTypeSolver(Set<Path> sourceRoots,
                                            Path workspaceRoot,
                                            Consumer<WorkspaceFingerprint.FileEntry> solverDigestConsumer) {
        return createStage2SolverHandle(
                sourceRoots,
                workspaceRoot,
                solverDigestConsumer,
                DEFAULT_SOLVER_PARSED_FILES_CACHE_LIMIT,
                new AtomicBoolean(false),
                new AtomicBoolean(false)).typeSolver();
    }

    /**
     * Builds a managed Stage 2 per-worker solver tree with a single shared access-order parsed-file
     * LRU, no-op directory cache, bounded soft-valued symbol caches, verified parent chains, and
     * tracked facade root identities for deterministic close/rotation eviction.
     */
    public static WorkerSolverHandle createStage2SolverHandle(
            Set<Path> sourceRoots,
            Path workspaceRoot,
            Consumer<WorkspaceFingerprint.FileEntry> solverDigestConsumer,
            int parsedFilesCacheLimit,
            AtomicBoolean unsafeFacadeWarningLogged,
            AtomicBoolean rotationSuppressed) {
        if (parsedFilesCacheLimit < 1) {
            throw new IllegalArgumentException(
                    "parsedFilesCacheLimit must be >= 1, got: " + parsedFilesCacheLimit);
        }
        AtomicBoolean warningFlag = unsafeFacadeWarningLogged != null
                ? unsafeFacadeWarningLogged
                : new AtomicBoolean(false);
        AtomicBoolean suppressFlag = rotationSuppressed != null
                ? rotationSuppressed
                : new AtomicBoolean(false);

        ParserConfiguration solverConfig = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21);
        JavaParser sharedSolverParser = new JavaParser(solverConfig);
        DigestCapturingParsedFilesCache sharedParsedFilesCache = new DigestCapturingParsedFilesCache(
                parsedFilesCacheLimit, sharedSolverParser, workspaceRoot, solverDigestConsumer);
        SoftSymbolReferenceCache<RootQualifiedTypeKey> sharedFoundTypesCache =
                new SoftSymbolReferenceCache<>(FOUND_TYPES_CACHE_LIMIT);
        SoftSymbolReferenceCache<String> combinedTypeCache =
                new SoftSymbolReferenceCache<>(COMBINED_SOLVER_TYPE_CACHE_LIMIT);

        List<TypeSolver> trackedRootIdentities = new ArrayList<>();
        List<TypeSolver> childSolvers = new ArrayList<>();

        CombinedTypeSolver combined = null;
        CachingTypeSolver outer = null;
        try {
            combined = new CombinedTypeSolver(
                    CombinedTypeSolver.ExceptionHandlers.IGNORE_NONE,
                    List.of(),
                    combinedTypeCache);
            trackedRootIdentities.add(combined);

            if (sourceRoots != null) {
                int rootIdx = 0;
                for (Path root : sourceRoots) {
                    try {
                        if (root != null && Files.isDirectory(root)) {
                            Cache<String, SymbolReference<ResolvedReferenceTypeDeclaration>> rootFoundTypes =
                                    new RootQualifiedFoundTypesView(sharedFoundTypesCache, rootIdx++);
                            JavaParserTypeSolver childSolver = new JavaParserTypeSolver(
                                    root,
                                    sharedSolverParser,
                                    sharedParsedFilesCache,
                                    NoCache.create(),
                                    rootFoundTypes);
                            addDistinctIdentity(trackedRootIdentities, childSolver);
                            combined.add(childSolver);
                            childSolvers.add(childSolver);
                        }
                    } catch (Exception e) {
                        log.debug("Skipping JavaParserTypeSolver for {}: {}", root, e.getMessage());
                    }
                }
            }

            // Strictly restrict reflection resolution to JRE types so ASTra's own runtime classpath never leaks into target repos.
            ReflectionTypeSolver jreSolver = new ReflectionTypeSolver(true);
            addDistinctIdentity(trackedRootIdentities, jreSolver);
            combined.add(jreSolver);
            childSolvers.add(jreSolver);

            outer = new CachingTypeSolver(combined, POSITIVE_TYPE_CACHE_LIMIT, NEGATIVE_TYPE_CACHE_LIMIT);
            addDistinctIdentity(trackedRootIdentities, outer);

            verifySolverParentChain(outer, combined, childSolvers);
            return new WorkerSolverHandle(
                    outer,
                    combined,
                    sharedParsedFilesCache,
                    sharedFoundTypesCache,
                    combinedTypeCache,
                    trackedRootIdentities,
                    warningFlag,
                    suppressFlag);
        } catch (Throwable t) {
            try {
                JavaParserFacadeCacheAdapter.evictTrackedRootsSafely(
                        trackedRootIdentities, warningFlag, suppressFlag);
            } catch (Throwable ignored) {
            }
            sharedParsedFilesCache.removeAll();
            sharedFoundTypesCache.removeAll();
            combinedTypeCache.removeAll();
            if (outer != null) {
                outer.clearCaches();
            }
            throw t;
        }
    }

    static void verifySolverParentChain(TypeSolver outer,
                                        CombinedTypeSolver combined,
                                        List<TypeSolver> children) {
        if (outer == null || outer.getParent() != null || outer.getRoot() != outer) {
            throw new IllegalStateException(
                    "Worker outer TypeSolver must be parentless and resolve getRoot() to itself");
        }
        if (combined == null || combined.getParent() != outer || combined.getRoot() != outer) {
            throw new IllegalStateException(
                    "CombinedTypeSolver must be parented by outer CachingTypeSolver and resolve getRoot() to outer");
        }
        if (children != null) {
            for (TypeSolver child : children) {
                if (child == null || child.getParent() != combined || child.getRoot() != outer) {
                    throw new IllegalStateException(
                            "Worker child solver '" + child + "' must be parented by CombinedTypeSolver and resolve getRoot() to outer");
                }
            }
        }
    }

    private static void addDistinctIdentity(List<TypeSolver> list, TypeSolver candidate) {
        if (candidate != null && !containsIdentity(list, candidate)) {
            list.add(candidate);
        }
    }

    private static boolean containsIdentity(Collection<?> candidates, Object target) {
        if (target == null || candidates == null) {
            return false;
        }
        for (Object item : candidates) {
            if (item == target) {
                return true;
            }
        }
        return false;
    }

    /**
     * Immutable attempt-level numeric snapshot retained from active and retired worker solver contexts.
     */
    public record SolverLifecycleMetrics(
            int peakParsedFilesCacheOccupancy,
            int totalFacadeEvictions,
            int totalSolverRotations,
            int writerQueueHighWaterMark) {

        public SolverLifecycleMetrics(int peakParsedFilesCacheOccupancy,
                                      int totalFacadeEvictions,
                                      int totalSolverRotations) {
            this(peakParsedFilesCacheOccupancy, totalFacadeEvictions, totalSolverRotations, 0);
        }
    }

    /**
     * Worker-owned Stage 2 solver handle supporting strict parent-chain verification, peak parsed-file
     * occupancy accounting, and deterministic {@code JavaParserFacade} eviction on close or rotation.
     */
    public static final class WorkerSolverHandle implements AutoCloseable {
        private final CachingTypeSolver typeSolver;
        private final CombinedTypeSolver combinedTypeSolver;
        private final DigestCapturingParsedFilesCache parsedFilesCache;
        private final SoftSymbolReferenceCache<RootQualifiedTypeKey> foundTypesCache;
        private final SoftSymbolReferenceCache<String> combinedTypeCache;
        private final List<TypeSolver> trackedRootIdentities;
        private final AtomicBoolean unsafeWarningLogged;
        private final AtomicBoolean rotationSuppressed;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private volatile int peakParsedFilesOccupancy;
        private volatile int lastEvictionCount;

        private WorkerSolverHandle(CachingTypeSolver typeSolver,
                                   CombinedTypeSolver combinedTypeSolver,
                                   DigestCapturingParsedFilesCache parsedFilesCache,
                                   SoftSymbolReferenceCache<RootQualifiedTypeKey> foundTypesCache,
                                   SoftSymbolReferenceCache<String> combinedTypeCache,
                                   List<TypeSolver> trackedRootIdentities,
                                   AtomicBoolean unsafeWarningLogged,
                                   AtomicBoolean rotationSuppressed) {
            this.typeSolver = typeSolver;
            this.combinedTypeSolver = combinedTypeSolver;
            this.parsedFilesCache = parsedFilesCache;
            this.foundTypesCache = foundTypesCache;
            this.combinedTypeCache = combinedTypeCache;
            this.trackedRootIdentities = List.copyOf(trackedRootIdentities);
            this.unsafeWarningLogged = unsafeWarningLogged;
            this.rotationSuppressed = rotationSuppressed;
        }

        public TypeSolver typeSolver() {
            return typeSolver;
        }

        CombinedTypeSolver combinedTypeSolver() {
            return combinedTypeSolver;
        }

        List<TypeSolver> trackedRootIdentities() {
            return trackedRootIdentities;
        }

        public int getPeakParsedFilesOccupancy() {
            return Math.max(peakParsedFilesOccupancy, parsedFilesCache.getPeakSize());
        }

        public int getLastEvictionCount() {
            return lastEvictionCount;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            peakParsedFilesOccupancy = Math.max(peakParsedFilesOccupancy, parsedFilesCache.getPeakSize());
            lastEvictionCount = JavaParserFacadeCacheAdapter.evictTrackedRootsSafely(
                    trackedRootIdentities, unsafeWarningLogged, rotationSuppressed);
            parsedFilesCache.removeAll();
            foundTypesCache.removeAll();
            combinedTypeCache.removeAll();
            typeSolver.clearCaches();
        }
    }

    /**
     * Version-pinned reflective adapter isolating access to JavaParser 3.28.2's
     * {@code JavaParserFacade.instances} static {@link WeakHashMap}.
     */
    public static final class JavaParserFacadeCacheAdapter {
        private static final String INSTANCES_FIELD_NAME = "instances";
        private static volatile Class<?> targetFacadeClass = JavaParserFacade.class;
        private static volatile String targetFieldName = INSTANCES_FIELD_NAME;

        private JavaParserFacadeCacheAdapter() {
        }

        /**
         * Strictly verifies that JavaParser's {@code JavaParserFacade.instances} map is accessible and
         * compatible without registering any new facade entry. Intended for contract tests.
         */
        public static void verifyAvailableStrict() {
            resolveInstancesMapStrict(targetFacadeClass, targetFieldName);
        }

        static Map<?, ?> resolveInstancesMapStrict(Class<?> facadeClass, String fieldName) {
            try {
                Field field = facadeClass.getDeclaredField(fieldName);
                field.setAccessible(true);
                Object raw;
                synchronized (facadeClass) {
                    raw = field.get(null);
                }
                if (!(raw instanceof Map<?, ?> map)) {
                    throw new IllegalStateException(
                            "Expected " + facadeClass.getName() + "." + fieldName + " to be a Map, found: "
                                    + (raw != null ? raw.getClass().getName() : "null"));
                }
                return map;
            } catch (IllegalStateException e) {
                throw e;
            } catch (Throwable t) {
                throw new IllegalStateException(
                        "Failed to access version-pinned JavaParserFacade cache field '"
                                + facadeClass.getName() + "." + fieldName + "': " + t.getMessage(),
                        t);
            }
        }

        /**
         * Evicts only {@code trackedRoots} by reference identity under {@code synchronized (JavaParserFacade.class)}.
         * If reflection fails at runtime, logs {@code WARN} once per attempt, skips unsafe eviction, and marks
         * {@code rotationSuppressed} so pinned solver trees cannot accumulate across rotations.
         */
        public static int evictTrackedRootsSafely(Collection<?> trackedRoots,
                                                  AtomicBoolean warningLogged,
                                                  AtomicBoolean rotationSuppressed) {
            return evictTrackedRootsSafely(
                    targetFacadeClass, targetFieldName, trackedRoots, warningLogged, rotationSuppressed);
        }

        static int evictTrackedRootsSafely(Class<?> facadeClass,
                                           String fieldName,
                                           Collection<?> trackedRoots,
                                           AtomicBoolean warningLogged,
                                           AtomicBoolean rotationSuppressed) {
            if (trackedRoots == null || trackedRoots.isEmpty()) {
                return 0;
            }
            try {
                synchronized (facadeClass) {
                    Map<?, ?> instances = resolveInstancesMapStrict(facadeClass, fieldName);
                    int evicted = 0;
                    Iterator<? extends Map.Entry<?, ?>> it = instances.entrySet().iterator();
                    while (it.hasNext()) {
                        Map.Entry<?, ?> entry = it.next();
                        if (containsIdentity(trackedRoots, entry.getKey())) {
                            it.remove();
                            evicted++;
                        }
                    }
                    return evicted;
                }
            } catch (Throwable t) {
                if (rotationSuppressed != null) {
                    rotationSuppressed.set(true);
                }
                if (warningLogged == null || warningLogged.compareAndSet(false, true)) {
                    log.warn("[STAGE-2 SOLVER EVICT WARN] Unable to evict JavaParserFacade instances for worker context; "
                                    + "skipping unsafe eviction and suppressing further solver rotation for this attempt: {}",
                            t.getMessage());
                }
                return 0;
            }
        }
    }

    private record RootQualifiedTypeKey(int rootIndex, String typeName) {
    }

    static final class SoftSymbolReferenceCache<K>
            implements Cache<K, SymbolReference<ResolvedReferenceTypeDeclaration>> {
        private final Map<K, Object> map;
        private final int maxEntries;

        SoftSymbolReferenceCache(int maxEntries) {
            this.maxEntries = Math.max(1, maxEntries);
            this.map = new LinkedHashMap<>(Math.min(256, this.maxEntries), 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<K, Object> eldest) {
                    return size() > SoftSymbolReferenceCache.this.maxEntries;
                }
            };
        }

        @Override
        public void put(K key, SymbolReference<ResolvedReferenceTypeDeclaration> value) {
            if (key == null) {
                return;
            }
            if (value == null) {
                map.remove(key);
                return;
            }
            map.put(key, value.isSolved() ? new SoftReference<>(value) : value);
        }

        @Override
        @SuppressWarnings("unchecked")
        public Optional<SymbolReference<ResolvedReferenceTypeDeclaration>> get(K key) {
            if (key == null) {
                return Optional.empty();
            }
            Object raw = map.get(key);
            if (raw == null) {
                return Optional.empty();
            }
            if (raw instanceof SoftReference<?> softRef) {
                SymbolReference<ResolvedReferenceTypeDeclaration> deref =
                        (SymbolReference<ResolvedReferenceTypeDeclaration>) softRef.get();
                if (deref == null) {
                    map.remove(key);
                    return Optional.empty();
                }
                return Optional.of(deref);
            }
            return Optional.of((SymbolReference<ResolvedReferenceTypeDeclaration>) raw);
        }

        @Override
        public void remove(K key) {
            if (key != null) {
                map.remove(key);
            }
        }

        @Override
        public void removeAll() {
            map.clear();
        }

        @Override
        public boolean contains(K key) {
            return get(key).isPresent();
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

    private static final class RootQualifiedFoundTypesView
            implements Cache<String, SymbolReference<ResolvedReferenceTypeDeclaration>> {
        private final SoftSymbolReferenceCache<RootQualifiedTypeKey> delegate;
        private final int rootIndex;

        private RootQualifiedFoundTypesView(SoftSymbolReferenceCache<RootQualifiedTypeKey> delegate, int rootIndex) {
            this.delegate = delegate;
            this.rootIndex = rootIndex;
        }

        @Override
        public void put(String key, SymbolReference<ResolvedReferenceTypeDeclaration> value) {
            if (key != null) {
                delegate.put(new RootQualifiedTypeKey(rootIndex, key), value);
            }
        }

        @Override
        public Optional<SymbolReference<ResolvedReferenceTypeDeclaration>> get(String key) {
            return key != null ? delegate.get(new RootQualifiedTypeKey(rootIndex, key)) : Optional.empty();
        }

        @Override
        public void remove(String key) {
            if (key != null) {
                delegate.remove(new RootQualifiedTypeKey(rootIndex, key));
            }
        }

        @Override
        public void removeAll() {
            delegate.removeAll();
        }

        @Override
        public boolean contains(String key) {
            return get(key).isPresent();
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

    private static final class DigestCapturingParsedFilesCache implements Cache<Path, Optional<CompilationUnit>> {
        private final BoundedSolverCache<Path, Optional<CompilationUnit>> delegate;
        private final JavaParser javaParser;
        private final Path normRoot;
        private final Consumer<WorkspaceFingerprint.FileEntry> solverDigestConsumer;
        private int peakSize = 0;

        private DigestCapturingParsedFilesCache(int maxEntries,
                                                JavaParser javaParser,
                                                Path workspaceRoot,
                                                Consumer<WorkspaceFingerprint.FileEntry> solverDigestConsumer) {
            this.delegate = new BoundedSolverCache<>(maxEntries);
            this.javaParser = javaParser;
            this.normRoot = workspaceRoot != null ? workspaceRoot.toAbsolutePath().normalize() : null;
            this.solverDigestConsumer = solverDigestConsumer;
        }

        int getPeakSize() {
            return peakSize;
        }

        @Override
        public void put(Path key, Optional<CompilationUnit> value) {
            delegate.put(key.toAbsolutePath().normalize(), value);
            int cur = (int) delegate.size();
            if (cur > peakSize) {
                peakSize = cur;
            }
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
                if (solverDigestConsumer != null && normRoot != null && absFile.startsWith(normRoot)) {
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
                    if (normRoot != null) {
                        JavaProjectParser.attachRelativePath(cu, absFile, normRoot);
                    }
                });
                put(absFile, parsed);
                return Optional.of(parsed);
            } catch (IOException e) {
                log.debug("Failed captured-bytes parse in JavaParserTypeSolver for {}: {}", absFile, e.getMessage());
                put(absFile, Optional.empty());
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
        forEachFileWithPerWorkerContext(
                stageName,
                repositoryId,
                projectRoot,
                files,
                maxWorkers,
                workerContextSupplier,
                fileConsumer,
                WorkerExecutionOptions.defaults());
    }

    /**
     * Streams {@code files} across up to {@code maxWorkers} threads using caller-supplied shared
     * {@link AttemptControl}, managed executor options, and teardown barrier hooks.
     */
    public static <C> void forEachFileWithPerWorkerContext(
            String stageName,
            String repositoryId,
            Path projectRoot,
            List<Path> files,
            int maxWorkers,
            Supplier<C> workerContextSupplier,
            BiConsumer<C, Path> fileConsumer,
            WorkerExecutionOptions options) {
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
                null,
                options);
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
                (ctx, idx, file) -> results.set(idx, fileMapper.apply(ctx, file)),
                WorkerExecutionOptions.defaults());

        List<R> ordered = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            ordered.add(results.get(i));
        }
        return ordered;
    }

    @FunctionalInterface
    public interface ExecutorFactory {
        ExecutorService create(int workers, String threadNamePrefix);
    }

    /**
     * Shared atomic coordinator/worker/writer attempt lifecycle control.
     * Always records the first fatal {@link Throwable} via {@code compareAndSet} BEFORE
     * signaling cancellation so downstream interrupts never overwrite the root cause.
     */
    public static final class AttemptControl {
        private final AtomicReference<Throwable> firstFatal = new AtomicReference<>();
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean coordinatorInterrupted = new AtomicBoolean(false);
        private volatile Runnable[] cancelHooks = new Runnable[0];

        public boolean recordFailure(Throwable failure) {
            boolean recorded = false;
            if (failure != null) {
                Throwable unwrapped = unwrapTransportException(failure);
                recorded = firstFatal.compareAndSet(null, unwrapped != null ? unwrapped : failure);
            }
            cancel();
            return recorded;
        }

        public void cancel() {
            if (!cancelled.compareAndSet(false, true)) {
                return;
            }
            Runnable[] hooks;
            synchronized (this) {
                hooks = this.cancelHooks;
            }
            for (Runnable hook : hooks) {
                try {
                    hook.run();
                } catch (Throwable ignored) {
                }
            }
        }

        public void onCancel(Runnable hook) {
            registerCancelHook(hook, false);
        }

        private void registerCancelHook(Runnable hook, boolean first) {
            if (hook == null) {
                return;
            }
            boolean alreadyCancelled;
            synchronized (this) {
                alreadyCancelled = cancelled.get();
                if (!alreadyCancelled) {
                    Runnable[] prev = this.cancelHooks;
                    Runnable[] next = new Runnable[prev.length + 1];
                    System.arraycopy(prev, 0, next, first ? 1 : 0, prev.length);
                    next[first ? 0 : prev.length] = hook;
                    this.cancelHooks = next;
                }
            }
            if (alreadyCancelled) {
                try {
                    hook.run();
                } catch (Throwable ignored) {
                }
            }
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public Throwable getFirstFatal() {
            return firstFatal.get();
        }

        public void markCoordinatorInterrupted() {
            coordinatorInterrupted.set(true);
        }

        public boolean isCoordinatorInterrupted() {
            return coordinatorInterrupted.get();
        }
    }

    /**
     * Execution and teardown options supporting Stage 2 shared attempt control and test seams.
     */
    public record WorkerExecutionOptions(
            AttemptControl attemptControl,
            boolean forceManagedExecutor,
            long shutdownWaitMillis,
            long teardownLogCooldownMillis,
            ExecutorFactory executorFactory,
            Runnable beforeTeardownWaitHook,
            BiConsumer<String, Long> teardownTimeoutObserver,
            boolean restoreInterruptOnExit) {

        public WorkerExecutionOptions {
            attemptControl = (attemptControl != null) ? attemptControl : new AttemptControl();
            shutdownWaitMillis = shutdownWaitMillis > 0 ? shutdownWaitMillis : DEFAULT_EXECUTOR_SHUTDOWN_WAIT_MS;
            teardownLogCooldownMillis = teardownLogCooldownMillis > 0
                    ? teardownLogCooldownMillis
                    : DEFAULT_TEARDOWN_LOG_COOLDOWN_MS;
            executorFactory = (executorFactory != null)
                    ? executorFactory
                    : TypeSolverSupport::createDefaultFixedPool;
        }

        public static WorkerExecutionOptions defaults() {
            return new WorkerExecutionOptions(
                    new AttemptControl(),
                    false,
                    DEFAULT_EXECUTOR_SHUTDOWN_WAIT_MS,
                    DEFAULT_TEARDOWN_LOG_COOLDOWN_MS,
                    TypeSolverSupport::createDefaultFixedPool,
                    null,
                    null,
                    true);
        }
    }

    private static ExecutorService createDefaultFixedPool(int workers, String threadNamePrefix) {
        AtomicInteger threadNum = new AtomicInteger(1);
        String prefix = (threadNamePrefix != null && !threadNamePrefix.isBlank()) ? threadNamePrefix : "worker";
        return Executors.newFixedThreadPool(workers, runnable -> {
            Thread t = new Thread(runnable, prefix + "-worker-" + threadNum.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    public static Throwable unwrapTransportException(Throwable t) {
        Throwable current = t;
        while ((current instanceof ExecutionException || current instanceof CompletionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    public static boolean isCancellationOrInterrupt(Throwable t) {
        return t instanceof CancellationException
                || t instanceof InterruptedException
                || (t instanceof IllegalStateException && t.getCause() instanceof InterruptedException);
    }

    /**
     * Blocks the coordinator thread in bounded intervals until {@code executor.isTerminated()} becomes
     * {@code true}, logging rate-limited {@code ERROR} alerts across repeated deadline expiries and
     * recording interruption without abandoning the wait.
     */
    public static void awaitExecutorTermination(
            ExecutorService executor,
            String executorName,
            String repositoryId,
            long waitIntervalMillis,
            long errorLogCooldownMillis,
            AttemptControl attemptControl,
            BiConsumer<String, Long> timeoutObserver,
            Runnable beforeFailureWait) {
        if (executor == null) {
            if (attemptControl != null && attemptControl.isCancelled()) {
                runTeardownCallback(beforeFailureWait, attemptControl);
            }
            return;
        }
        long safeIntervalMs = Math.max(1L, waitIntervalMillis);
        long safeCooldownNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, errorLogCooldownMillis));
        long startNanos = System.nanoTime();
        long lastLogNanos = 0L;
        int waitAttempt = 0;
        int suppressed = 0;

        boolean failureReported = false;
        while (true) {
            try {
                if (Thread.interrupted() && attemptControl != null) {
                    recordTeardownInterrupt(attemptControl);
                }
                if (attemptControl != null && attemptControl.isCancelled() && !failureReported) {
                    failureReported = true;
                    runTeardownCallback(beforeFailureWait, attemptControl);
                }
                if (executor.isTerminated()) {
                    return;
                }
                if (!executor.isShutdown()) {
                    shutDownExecutor(executor, attemptControl);
                }
                if (executor.awaitTermination(safeIntervalMs, TimeUnit.MILLISECONDS)) {
                    return;
                }
                waitAttempt++;
                long now = System.nanoTime();
                if (waitAttempt == 1 || (now - lastLogNanos) >= safeCooldownNanos) {
                    long waitedMs = TimeUnit.NANOSECONDS.toMillis(now - startNanos);
                    try {
                        log.error("[STAGE-2 TEARDOWN WAIT] repo='{}' executor='{}' waitedMs={} interval={} suppressed={} — "
                                    + "waiting until executor terminates before releasing locks or cleaning workspace",
                                repositoryId, executorName, waitedMs, waitAttempt, suppressed);
                    } catch (Throwable ignored) {
                    }
                    if (timeoutObserver != null) {
                        try {
                            timeoutObserver.accept(executorName, waitedMs);
                        } catch (Throwable ignored) {
                        }
                    }
                    lastLogNanos = now;
                    suppressed = 0;
                } else {
                    suppressed++;
                }
            } catch (InterruptedException ie) {
                if (attemptControl != null) {
                    recordTeardownInterrupt(attemptControl);
                }
            } catch (Throwable secondary) {
                if (attemptControl != null) {
                    attemptControl.recordFailure(secondary);
                }
            }
        }
    }

    private static final IllegalStateException TEARDOWN_INTERRUPTED =
            new IllegalStateException("Interrupted during executor teardown");

    public static void recordTeardownInterrupt(AttemptControl attemptControl) {
        attemptControl.markCoordinatorInterrupted();
        attemptControl.recordFailure(TEARDOWN_INTERRUPTED);
    }

    public static void shutDownExecutor(ExecutorService executor, AttemptControl attemptControl) {
        try {
            if (attemptControl != null && attemptControl.isCancelled()) {
                executor.shutdownNow();
            } else {
                executor.shutdown();
            }
        } catch (Throwable secondary) {
            if (attemptControl != null) {
                attemptControl.recordFailure(secondary);
            }
        }
    }

    public static void runTeardownCallback(Runnable callback, AttemptControl attemptControl) {
        if (callback != null) {
            try {
                callback.run();
            } catch (Throwable secondary) {
                attemptControl.recordFailure(secondary);
            }
        }
    }

    @SuppressWarnings("unused")
    private static <T extends Throwable> void rethrowAsUnchecked(Throwable t) {
        if (t instanceof Error err) {
            throw err;
        }
        if (t instanceof RuntimeException re) {
            throw re;
        }
        throw new IllegalStateException(t != null ? t.getMessage() : "Execution failed", t);
    }

    @FunctionalInterface
    private interface IndexedWorkerTask<C> {
        void accept(C ctx, int index, Path file);
    }

    /**
     * Computes actual worker count using processor, file-count, and small-input limits.
     */
    public static int computeEffectiveWorkers(int maxWorkers, int fileCount) {
        if (fileCount <= 0) {
            return 0;
        }
        int available = Math.max(1, Runtime.getRuntime().availableProcessors());
        int configuredWorkers = Math.min(Math.max(1, maxWorkers), Math.min(fileCount, available));
        return (fileCount < 4 || configuredWorkers <= 1) ? 1 : configuredWorkers;
    }

    private static <C> void executeFilesWithPerWorkerContext(
            String stageName,
            String repositoryId,
            Path projectRoot,
            List<Path> files,
            int maxWorkers,
            Supplier<C> workerContextSupplier,
            BiConsumer<C, Path> unindexedConsumer,
            IndexedWorkerTask<C> indexedTask,
            WorkerExecutionOptions rawOptions) {
        if (files == null || files.isEmpty()) {
            return;
        }
        WorkerExecutionOptions opts = (rawOptions != null) ? rawOptions : WorkerExecutionOptions.defaults();
        AttemptControl attemptControl = opts.attemptControl();
        Path normalizedRoot = projectRoot != null ? projectRoot.toAbsolutePath().normalize() : null;
        int total = files.size();
        int effectiveWorkers = computeEffectiveWorkers(maxWorkers, total);
        boolean streamingMode = (indexedTask == null);

        if (streamingMode) {
            log.info("[STAGE-2 EXTRACT] repo='{}' files={} workers={}", repositoryId, total, effectiveWorkers);
        } else if (effectiveWorkers > 1) {
            log.info("Starting {} across {} file(s) using {} worker(s) (repo='{}')",
                    stageName, total, effectiveWorkers, repositoryId);
        }

        if (Thread.interrupted()) {
            attemptControl.markCoordinatorInterrupted();
            attemptControl.recordFailure(new IllegalStateException(stageName + " interrupted"));
        }

        long startNanos = System.nanoTime();
        AtomicInteger totalFailed = new AtomicInteger(0);
        AtomicInteger completed = new AtomicInteger(0);

        if (!opts.forceManagedExecutor() && effectiveWorkers <= 1) {
            String workerName = Thread.currentThread().getName();
            long workerStartNanos = System.nanoTime();
            int workerProcessed = 0;
            int workerFailed = 0;
            if (streamingMode) {
                log.info("[STAGE-2 WORKER START] repo='{}' worker='{}'", repositoryId, workerName);
            }
            C ctx = null;
            try {
                if (!attemptControl.isCancelled()) {
                    ctx = workerContextSupplier.get();
                    for (int i = 0; i < total; i++) {
                        if (Thread.interrupted()) {
                            attemptControl.markCoordinatorInterrupted();
                            attemptControl.recordFailure(new IllegalStateException(stageName + " interrupted"));
                            break;
                        }
                        if (attemptControl.isCancelled()) {
                            break;
                        }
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
                            if ((t instanceof Exception || t instanceof LinkageError)
                                    && !(attemptControl.isCancelled() && isCancellationOrInterrupt(t))) {
                                workerFailed++;
                                totalFailed.incrementAndGet();
                                if (streamingMode) {
                                    logWorkerFileError(repositoryId, workerName, relFile, t);
                                }
                            }
                            attemptControl.recordFailure(t);
                            break;
                        }
                    }
                }
            } catch (Throwable t) {
                attemptControl.recordFailure(t);
            } finally {
                closeWorkerContextSafely(ctx);
                ctx = null;
                if (streamingMode) {
                    long workerElapsedMs = (System.nanoTime() - workerStartNanos) / 1_000_000L;
                    double avgMs = workerProcessed > 0 ? (double) workerElapsedMs / workerProcessed : 0.0;
                    log.info("[STAGE-2 WORKER DONE] repo='{}' worker='{}' files={} failed={} elapsedMs={} avgMs={}",
                            repositoryId, workerName, workerProcessed, workerFailed, workerElapsedMs,
                            String.format(Locale.ROOT, "%.1f", avgMs));
                }
            }
            if (attemptControl.getFirstFatal() != null || attemptControl.isCancelled()) {
                attemptControl.cancel();
                runTeardownCallback(opts.beforeTeardownWaitHook(), attemptControl);
                if (opts.restoreInterruptOnExit() && attemptControl.isCoordinatorInterrupted()) {
                    Thread.currentThread().interrupt();
                }
                Throwable failure = attemptControl.getFirstFatal();
                if (failure != null) {
                    rethrowAsUnchecked(failure);
                }
                throw new IllegalStateException(stageName + " cancelled");
            }
            if (streamingMode) {
                long extractMs = (System.nanoTime() - startNanos) / 1_000_000L;
                log.info("[STAGE-2 EXTRACT] repo='{}' completed files={} failed={} extractMs={}",
                        repositoryId, completed.get(), totalFailed.get(), extractMs);
            }
            return;
        }

        if (attemptControl.getFirstFatal() != null || attemptControl.isCancelled()) {
            attemptControl.cancel();
            runTeardownCallback(opts.beforeTeardownWaitHook(), attemptControl);
            if (opts.restoreInterruptOnExit() && attemptControl.isCoordinatorInterrupted()) {
                Thread.currentThread().interrupt();
            }
            Throwable failure = attemptControl.getFirstFatal();
            if (failure != null) {
                rethrowAsUnchecked(failure);
            }
            throw new IllegalStateException(stageName + " cancelled");
        }

        AtomicInteger nextIndex = new AtomicInteger(0);
        ExecutorService pool;
        try {
            pool = opts.executorFactory().create(effectiveWorkers, stageName);
            Objects.requireNonNull(pool, "executorFactory returned null");
        } catch (Throwable startupError) {
            attemptControl.recordFailure(startupError);
            runTeardownCallback(opts.beforeTeardownWaitHook(), attemptControl);
            if (opts.restoreInterruptOnExit() && attemptControl.isCoordinatorInterrupted()) {
                Thread.currentThread().interrupt();
            }
            Throwable failure = attemptControl.getFirstFatal();
            rethrowAsUnchecked(failure != null ? failure : startupError);
            return;
        }
        try {
            BlockingQueue<Future<Void>> completions = new ArrayBlockingQueue<>(effectiveWorkers + 1);
            Future<Void> cancellationWakeup = new FutureTask<>(() -> null);
            attemptControl.registerCancelHook(() -> completions.add(cancellationWakeup), true);
            attemptControl.onCancel(pool::shutdownNow);
            CompletionService<Void> completionService = new ExecutorCompletionService<>(pool, completions);
            List<Future<Void>> futures = new ArrayList<>(effectiveWorkers);
            boolean submitFailed = false;
            for (int w = 0; w < effectiveWorkers; w++) {
                try {
                    futures.add(completionService.submit(() -> {
                        String workerName = Thread.currentThread().getName();
                        long workerStartNanos = System.nanoTime();
                        int workerProcessed = 0;
                        int workerFailed = 0;
                        if (streamingMode) {
                            log.info("[STAGE-2 WORKER START] repo='{}' worker='{}'", repositoryId, workerName);
                        }
                        C ctx = null;
                        try {
                            if (attemptControl.isCancelled() || Thread.currentThread().isInterrupted()) {
                                return null;
                            }
                            ctx = workerContextSupplier.get();
                            while (!attemptControl.isCancelled() && !Thread.currentThread().isInterrupted()) {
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
                                    if ((fileEx instanceof Exception || fileEx instanceof LinkageError)
                                            && !(attemptControl.isCancelled() && isCancellationOrInterrupt(fileEx))) {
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
                            if (!attemptControl.isCancelled() || !isCancellationOrInterrupt(t)) {
                                attemptControl.recordFailure(t);
                            }
                        } finally {
                            closeWorkerContextSafely(ctx);
                            ctx = null;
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
                } catch (Throwable submitEx) {
                    submitFailed = true;
                    attemptControl.recordFailure(submitEx);
                    for (Future<Void> f : futures) {
                        f.cancel(true);
                    }
                    break;
                }
            }
            if (!submitFailed) {
                for (int w = 0; w < futures.size() && !attemptControl.isCancelled(); w++) {
                    try {
                        Future<Void> completedFuture = completions.take();
                        if (completedFuture == cancellationWakeup || attemptControl.isCancelled()) {
                            for (Future<Void> f : futures) {
                                f.cancel(true);
                            }
                            break;
                        }
                        completedFuture.get();
                    } catch (InterruptedException ie) {
                        attemptControl.markCoordinatorInterrupted();
                        Thread.interrupted();
                        attemptControl.recordFailure(new IllegalStateException(stageName + " interrupted", ie));
                        for (Future<Void> f : futures) {
                            f.cancel(true);
                        }
                        break;
                    } catch (Throwable e) {
                        Throwable cause = unwrapTransportException(e);
                        if (!(cause instanceof CancellationException) || attemptControl.getFirstFatal() == null) {
                            attemptControl.recordFailure(cause);
                        } else {
                            attemptControl.cancel();
                        }
                        for (Future<Void> f : futures) {
                            f.cancel(true);
                        }
                        break;
                    }
                }
            }
        } catch (Throwable failure) {
            attemptControl.recordFailure(failure);
        } finally {
            if (Thread.interrupted()) {
                recordTeardownInterrupt(attemptControl);
            }
            shutDownExecutor(pool, attemptControl);
            awaitExecutorTermination(
                    pool, stageName + "-extract", repositoryId, opts.shutdownWaitMillis(),
                    opts.teardownLogCooldownMillis(), attemptControl, opts.teardownTimeoutObserver(),
                    opts.beforeTeardownWaitHook());
        }

        if (opts.restoreInterruptOnExit() && attemptControl.isCoordinatorInterrupted()) {
            Thread.currentThread().interrupt();
        }

        Throwable failure = attemptControl.getFirstFatal();
        if (failure != null) {
            rethrowAsUnchecked(failure);
        }
        if (attemptControl.isCancelled()) {
            throw new IllegalStateException(stageName + " cancelled");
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

    private static void closeWorkerContextSafely(Object ctx) {
        if (ctx instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Throwable ignored) {
            }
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
     * checked against all source roots) resolve in O(1) with zero retained AST memory, while solved
     * declarations are stored via {@link SoftReference} so GC can reclaim ASTs under heap pressure.
     */
    static final class CachingTypeSolver implements TypeSolver {

        private final TypeSolver delegate;
        private final Map<String, SoftReference<SymbolReference<ResolvedReferenceTypeDeclaration>>> positiveCache;
        private final Map<String, Boolean> negativeCache;
        private TypeSolver parent;

        CachingTypeSolver(TypeSolver delegate, int maxPositiveEntries, int maxNegativeEntries) {
            this.delegate = delegate;
            this.delegate.setParent(this);
            this.positiveCache = new LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        Map.Entry<String, SoftReference<SymbolReference<ResolvedReferenceTypeDeclaration>>> eldest) {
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

        void clearCaches() {
            positiveCache.clear();
            negativeCache.clear();
        }

        @Override
        public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveType(String name) {
            if (name == null || name.isBlank()) {
                return SymbolReference.unsolved();
            }
            if (Boolean.TRUE.equals(negativeCache.get(name))) {
                return SymbolReference.unsolved();
            }
            SoftReference<SymbolReference<ResolvedReferenceTypeDeclaration>> soft = positiveCache.get(name);
            if (soft != null) {
                SymbolReference<ResolvedReferenceTypeDeclaration> cached = soft.get();
                if (cached != null) {
                    return cached;
                }
                positiveCache.remove(name);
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
                positiveCache.put(name, new SoftReference<>(resolved));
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
