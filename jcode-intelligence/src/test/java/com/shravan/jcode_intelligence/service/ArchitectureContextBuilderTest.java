package com.shravan.jcode_intelligence.service;

import com.shravan.jcode_intelligence.service.impl.RepositoryManagementServiceImpl;
import com.shravan.jcode_intelligence.sparse.store.LuceneGenerationStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;

import java.lang.reflect.Method;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ArchitectureContextBuilderTest {

    @Test
    @DisplayName("retrieveOrchestrationMethods pushes candidate filters and LIMIT 50 into SQL")
    void testRetrieveOrchestrationMethods_pushesDownFilters() throws Exception {
        MockJdbcTemplate mockJdbc = new MockJdbcTemplate();
        ArchitectureContextBuilder builder = new ArchitectureContextBuilder(mockJdbc);

        Method m = ArchitectureContextBuilder.class.getDeclaredMethod("retrieveOrchestrationMethods", String.class);
        m.setAccessible(true);
        m.invoke(builder, "test-repo");

        assertFalse(mockJdbc.executedQueries.isEmpty());
        String sql = mockJdbc.executedQueries.get(0);

        assertTrue(sql.startsWith("SELECT content, metadata FROM vector_store"), "Must project content and metadata: " + sql);
        assertFalse(sql.contains("SELECT id, content, metadata"), "Must not project id: " + sql);
        assertTrue(sql.contains("metadata->>'type' IN ('METHOD', 'CONSTRUCTOR')"), "Must filter method/constructor types: " + sql);
        assertTrue(sql.contains("ILIKE 'main'"), "Must match main case-insensitively: " + sql);
        assertTrue(sql.contains("LIKE 'execute%'"), "Must match execute prefix: " + sql);
        assertTrue(sql.contains("LIKE 'create%'"), "Must match create prefix: " + sql);
        assertTrue(sql.contains("ILIKE '%bean%'"), "Must match @Bean annotations: " + sql);
        assertTrue(sql.contains("metadata->>'repositoryId' = ?"), "Must enforce repository filter: " + sql);
        assertTrue(sql.contains("LIMIT 50"), "Must include candidate limit: " + sql);
    }

    @Test
    @DisplayName("retrieveOrchestrationMethods filters out accessors and caps at 10 items")
    void testRetrieveOrchestrationMethods_filtersAccessorsAndCapsAt10() throws Exception {
        MockJdbcTemplate mockJdbc = new MockJdbcTemplate();

        // 3 accessors + 12 orchestration methods
        List<Document> candidates = new ArrayList<>();

        Map<String, Object> getter = new HashMap<>();
        getter.put("elementName", "getValue");
        candidates.add(new Document("getter", getter));

        Map<String, Object> setter = new HashMap<>();
        setter.put("elementName", "setValue");
        candidates.add(new Document("setter", setter));

        Map<String, Object> toStringMeta = new HashMap<>();
        toStringMeta.put("elementName", "toString");
        candidates.add(new Document("toString", toStringMeta));

        for (int i = 1; i <= 12; i++) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("elementName", "executeJob" + i);
            candidates.add(new Document("executeJob" + i, meta));
        }

        mockJdbc.returnDocs = candidates;

        ArchitectureContextBuilder builder = new ArchitectureContextBuilder(mockJdbc);
        Method m = ArchitectureContextBuilder.class.getDeclaredMethod("retrieveOrchestrationMethods", String.class);
        m.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> result = (List<Document>) m.invoke(builder, "test-repo");

        assertEquals(10, result.size(), "Orchestration methods must cap at 10 items");
        for (Document doc : result) {
            String name = String.valueOf(doc.getMetadata().get("elementName"));
            assertFalse(name.startsWith("get"), "Getters must be excluded: " + name);
            assertFalse(name.startsWith("set"), "Setters must be excluded: " + name);
            assertNotEquals("toString", name, "toString must be excluded: " + name);
        }
    }

    @Test
    @DisplayName("Package and component queries omit id column projection")
    void testStructuralQueriesOmitId() throws Exception {
        MockJdbcTemplate mockJdbc = new MockJdbcTemplate();
        ArchitectureContextBuilder builder = new ArchitectureContextBuilder(mockJdbc);

        Method mPkg = ArchitectureContextBuilder.class.getDeclaredMethod("retrieveAllPackageSummaries", String.class);
        mPkg.setAccessible(true);
        mPkg.invoke(builder, "repo1");

        Method mComp = ArchitectureContextBuilder.class.getDeclaredMethod("retrieveComponentsByRole", String.class);
        mComp.setAccessible(true);
        mComp.invoke(builder, "repo1");

        Method mIface = ArchitectureContextBuilder.class.getDeclaredMethod("retrieveArchitecturalInterfaces", String.class);
        mIface.setAccessible(true);
        mIface.invoke(builder, "repo1");

        for (String sql : mockJdbc.executedQueries) {
            assertTrue(sql.startsWith("SELECT content, metadata FROM vector_store"), "Must omit id: " + sql);
            assertFalse(sql.contains("SELECT id, content, metadata"), "Must not project id: " + sql);
        }
    }

    @Test
    @DisplayName("parseMetadataJson handles valid and malformed JSON safely")
    void testParseMetadataJson() throws Exception {
        ArchitectureContextBuilder builder = new ArchitectureContextBuilder(new MockJdbcTemplate());
        Method m = ArchitectureContextBuilder.class.getDeclaredMethod("parseMetadataJson", String.class);
        m.setAccessible(true);

        @SuppressWarnings("unchecked")
        Map<String, Object> valid = (Map<String, Object>) m.invoke(builder, "{\"role\":\"CONTROLLER\"}");
        assertEquals("CONTROLLER", valid.get("role"));

        @SuppressWarnings("unchecked")
        Map<String, Object> malformed = (Map<String, Object>) m.invoke(builder, "not json");
        assertNotNull(malformed);
        assertTrue(malformed.isEmpty());
    }

    @Test
    @DisplayName("Chunk-type counts cache hits within same generation and invalidates on re-index")
    void testChunkTypeStatsCacheGenerationPinningAndInvalidation() {
        StatsCountingJdbcTemplate jdbc = new StatsCountingJdbcTemplate(Map.of(
                "PACKAGE", 12,
                "CLASS", 40,
                "METHOD", 250
        ));
        LuceneGenerationStore lucene = mock(LuceneGenerationStore.class);
        AtomicReference<String> currentGen = new AtomicReference<>("gen-1");
        when(lucene.getCurrentGeneration("repo-a")).thenAnswer(inv -> Optional.ofNullable(currentGen.get()));

        AtomicLong nowNanos = new AtomicLong(1_000L);
        ArchitectureContextBuilder builder = new ArchitectureContextBuilder(
                jdbc, lucene, TimeUnit.SECONDS.toNanos(30), nowNanos::get);

        // First call populates cache for (repo-a, gen-1) with a single GROUP BY scan
        Map<String, Integer> first = builder.fetchRepositoryStatisticsSnapshot("repo-a");
        assertEquals(12, first.get("Packages"));
        assertEquals(40, first.get("CLASSs"));
        assertEquals(250, first.get("METHODs"));
        assertEquals(1, jdbc.groupByCount.get());
        assertEquals(0, jdbc.packageCountQueryCount.get());

        // Repeated calls on the same generation hit cache even after well past unpinned TTL
        nowNanos.addAndGet(TimeUnit.HOURS.toNanos(1));
        Map<String, Integer> second = builder.fetchRepositoryStatisticsSnapshot("repo-a");
        assertEquals(first, second);
        builder.buildBudgetedContext("repo-a", List.of());
        builder.buildContext("repo-a");
        assertEquals(1, jdbc.groupByCount.get(), "Repeated queries on active gen-1 must not rescan vector_store");

        // Mutating caller map must not corrupt cached snapshot
        second.put("METHODs", 99999);
        assertEquals(250, builder.fetchRepositoryStatisticsSnapshot("repo-a").get("METHODs"));

        // Re-index advances active sparse generation ID -> automatic cache miss & refresh
        jdbc.typeCounts = Map.of("PACKAGE", 15, "CLASS", 55, "METHOD", 310);
        currentGen.set("gen-2");
        Map<String, Integer> refreshed = builder.fetchRepositoryStatisticsSnapshot("repo-a");
        assertEquals(15, refreshed.get("Packages"));
        assertEquals(55, refreshed.get("CLASSs"));
        assertEquals(310, refreshed.get("METHODs"));
        assertEquals(2, jdbc.groupByCount.get());

        // Subsequent calls on gen-2 reuse the refreshed cache
        assertEquals(refreshed, builder.fetchRepositoryStatisticsSnapshot("repo-a"));
        assertEquals(2, jdbc.groupByCount.get());
    }

    @Test
    @DisplayName("Chunk-type stats cache uses short TTL when generation unavailable or repository blank, and never caches SQL failures")
    void testChunkTypeStatsCacheUnpinnedTtlAndFailureSafety() {
        StatsCountingJdbcTemplate jdbc = new StatsCountingJdbcTemplate(Map.of("CLASS", 10, "METHOD", 25));
        AtomicLong nowNanos = new AtomicLong(100_000L);
        ArchitectureContextBuilder builder = new ArchitectureContextBuilder(
                jdbc, null, TimeUnit.SECONDS.toNanos(30), nowNanos::get);

        // Simulated transient failure must NOT poison cache
        jdbc.failNextGroupBy = true;
        Map<String, Integer> failed = builder.fetchRepositoryStatisticsSnapshot(null);
        assertEquals(0, failed.get("Packages"));
        assertFalse(failed.containsKey("CLASSs"));
        assertEquals(1, jdbc.groupByCount.get());

        // Next call retries immediately and succeeds, caching under (__ALL__, __UNPINNED__)
        Map<String, Integer> initial = builder.fetchRepositoryStatisticsSnapshot("  ");
        assertEquals(10, initial.get("CLASSs"));
        assertEquals(25, initial.get("METHODs"));
        assertEquals(2, jdbc.groupByCount.get());

        // Within 30s TTL -> cached
        nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(10));
        assertEquals(initial, builder.fetchRepositoryStatisticsSnapshot(null));
        assertEquals(2, jdbc.groupByCount.get());

        // Past 30s TTL -> refreshes
        nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(25));
        jdbc.typeCounts = Map.of("CLASS", 14, "METHOD", 33);
        Map<String, Integer> expiredRefresh = builder.fetchRepositoryStatisticsSnapshot(null);
        assertEquals(14, expiredRefresh.get("CLASSs"));
        assertEquals(33, expiredRefresh.get("METHODs"));
        assertEquals(3, jdbc.groupByCount.get());
    }

    @Test
    @DisplayName("Chunk-type stats cache bypasses pending dense promotion and invalidates after promotion updates rows")
    void testChunkTypeStatsCachePendingPromotionBypassAndInvalidation() {
        StatsCountingJdbcTemplate jdbc = new StatsCountingJdbcTemplate(Map.of("CLASS", 10, "METHOD", 20));
        LuceneGenerationStore lucene = mock(LuceneGenerationStore.class);
        AtomicReference<String> currentGen = new AtomicReference<>("gen-2");
        when(lucene.getCurrentGeneration("repo-a")).thenAnswer(inv -> Optional.ofNullable(currentGen.get()));

        ArchitectureContextBuilder builder = new ArchitectureContextBuilder(
                jdbc, lucene, TimeUnit.SECONDS.toNanos(30), () -> 1_000L);

        // Pre-populate stale cache under gen-2 while pending marker exists.
        jdbc.promotionPending.set(true);
        Map<String, Integer> firstPending = builder.fetchRepositoryStatisticsSnapshot("repo-a");
        assertEquals(20, firstPending.get("METHODs"));
        assertEquals(1, jdbc.groupByCount.get());

        // While promotion is still pending, pre-promotion counts must NOT be cached or reused.
        jdbc.typeCounts = Map.of("CLASS", 12, "METHOD", 40);
        Map<String, Integer> secondPending = builder.fetchRepositoryStatisticsSnapshot("repo-a");
        assertEquals(40, secondPending.get("METHODs"));
        assertEquals(2, jdbc.groupByCount.get());

        // Once pending promotion clears, counts are cached and reused cleanly.
        jdbc.promotionPending.set(false);
        Map<String, Integer> settled = builder.fetchRepositoryStatisticsSnapshot("repo-a");
        assertEquals(40, settled.get("METHODs"));
        assertEquals(3, jdbc.groupByCount.get());
        assertEquals(40, builder.fetchRepositoryStatisticsSnapshot("repo-a").get("METHODs"));
        assertEquals(3, jdbc.groupByCount.get());

        // Explicit invalidation evicts cached snapshot so subsequent query refreshes.
        jdbc.typeCounts = Map.of("CLASS", 15, "METHOD", 55);
        builder.invalidateChunkTypeStatsCache("repo-a");
        assertEquals(55, builder.fetchRepositoryStatisticsSnapshot("repo-a").get("METHODs"));
        assertEquals(4, jdbc.groupByCount.get());

        // Even if cached entry existed before pending marker appeared, pending promotion bypasses and evicts it.
        jdbc.promotionPending.set(true);
        jdbc.typeCounts = Map.of("CLASS", 18, "METHOD", 70);
        assertEquals(70, builder.fetchRepositoryStatisticsSnapshot("repo-a").get("METHODs"));
        assertEquals(5, jdbc.groupByCount.get());

        // RepositoryManagementServiceImpl.promoteStagedVectors triggers cache invalidation when rows update.
        JdbcTemplate promoteJdbc = mock(JdbcTemplate.class);
        when(promoteJdbc.update(contains("INSERT INTO"), eq("repo-a"), eq("repo-a"), eq("gen-3"))).thenReturn(5);
        when(promoteJdbc.queryForObject(contains("SELECT EXISTS"), eq(Boolean.class), eq("repo-a"), eq("gen-3")))
                .thenReturn(Boolean.TRUE);
        ArchitectureContextBuilder spyBuilder = org.mockito.Mockito.spy(builder);
        RepositoryManagementServiceImpl mgmt = new RepositoryManagementServiceImpl(
                promoteJdbc, null, lucene, null, null, null, null, spyBuilder);
        assertEquals(5, mgmt.promoteStagedVectors("repo-a", "gen-3"));
        verify(spyBuilder).invalidateChunkTypeStatsCache("repo-a");
    }

    @Test
    @DisplayName("In-flight count query invalidated mid-flight does not repopulate stale counts into cache")
    void testInFlightInvalidationPreventsStaleCachePopulation() {
        LuceneGenerationStore lucene = mock(LuceneGenerationStore.class);
        when(lucene.getCurrentGeneration("repo-race")).thenReturn(Optional.of("gen-1"));
        AtomicReference<ArchitectureContextBuilder> builderRef = new AtomicReference<>();
        StatsCountingJdbcTemplate raceJdbc = new StatsCountingJdbcTemplate(Map.of("CLASS", 5, "METHOD", 10)) {
            private boolean invalidateOnce = true;

            @Override
            public void query(String sql, Object[] args, RowCallbackHandler rch) {
                super.query(sql, args, rch);
                if (invalidateOnce && sql != null && sql.contains("GROUP BY metadata->>'type'")) {
                    invalidateOnce = false;
                    // Simulate invalidation happening after SQL query finishes before cache put
                    builderRef.get().invalidateChunkTypeStatsCache("repo-race");
                    typeCounts = Map.of("CLASS", 9, "METHOD", 25);
                }
            }
        };
        ArchitectureContextBuilder builder = new ArchitectureContextBuilder(
                raceJdbc, lucene, TimeUnit.SECONDS.toNanos(30), () -> 1_000L);
        builderRef.set(builder);

        // First call returns the in-flight query result, but must NOT cache it because invalidation occurred mid-flight
        assertEquals(10, builder.fetchRepositoryStatisticsSnapshot("repo-race").get("METHODs"));
        assertEquals(1, raceJdbc.groupByCount.get());

        // Second call must re-query and observe updated counts (25) rather than stale cached (10)
        assertEquals(25, builder.fetchRepositoryStatisticsSnapshot("repo-race").get("METHODs"));
        assertEquals(2, raceJdbc.groupByCount.get());
    }

    private static class StatsCountingJdbcTemplate extends JdbcTemplate {
        final AtomicInteger groupByCount = new AtomicInteger();
        final AtomicInteger packageCountQueryCount = new AtomicInteger();
        final AtomicBoolean promotionPending = new AtomicBoolean(false);
        Map<String, Integer> typeCounts;
        boolean failNextGroupBy;

        StatsCountingJdbcTemplate(Map<String, Integer> typeCounts) {
            this.typeCounts = typeCounts;
        }

        @Override
        public void query(String sql, Object[] args, RowCallbackHandler rch) {
            if (sql != null && sql.contains("GROUP BY metadata->>'type'")) {
                groupByCount.incrementAndGet();
                if (failNextGroupBy) {
                    failNextGroupBy = false;
                    throw new RuntimeException("Simulated transient vector_store timeout");
                }
                for (Map.Entry<String, Integer> entry : typeCounts.entrySet()) {
                    try {
                        ResultSet rs = mock(ResultSet.class);
                        when(rs.getString("type")).thenReturn(entry.getKey());
                        when(rs.getInt("cnt")).thenReturn(entry.getValue());
                        rch.processRow(rs);
                    } catch (SQLException e) {
                        throw new RuntimeException(e);
                    }
                }
            }
        }

        @Override
        public <T> T queryForObject(String sql, Object[] args, Class<T> requiredType) {
            if (sql != null && sql.contains("metadata->>'type' = 'PACKAGE'")) {
                packageCountQueryCount.incrementAndGet();
            }
            return requiredType.cast(typeCounts.getOrDefault("PACKAGE", 0));
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
            if (sql != null && sql.contains("repository_dense_promotion_pending") && promotionPending.get()) {
                try {
                    return List.of(rowMapper.mapRow(mock(ResultSet.class), 0));
                } catch (SQLException e) {
                    throw new RuntimeException(e);
                }
            }
            return List.of();
        }
    }

    private static class MockJdbcTemplate extends JdbcTemplate {
        final List<String> executedQueries = new ArrayList<>();
        List<Document> returnDocs = List.of();

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
            executedQueries.add(sql);
            return (List<T>) returnDocs;
        }
    }
}

