package com.shravan.jcode_intelligence.parser;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingBudgetConfig;
import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.exception.EmbeddingException;
import com.shravan.jcode_intelligence.model.ChunkType;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class EmbeddingBudgetValidatorTest {

    @Test
    @DisplayName("Dense hex literal content exceeds 1,920-token budget despite passing 8,000-char limit")
    void denseHexJavaExceedsTokenBudgetDespitePassingCharBudget() {
        ChunkingConfig chunkingConfig = new ChunkingConfig();
        EmbeddingBudgetConfig budgetConfig = new EmbeddingBudgetConfig(2048, 128);
        ChunkBudgetEstimator estimator = new CharBasedBudgetEstimator(chunkingConfig, budgetConfig);
        EmbeddingBudgetValidator validator = new EmbeddingBudgetValidator(estimator);

        String denseHex = "0x1f ".repeat(1000); // 5,000 chars (< 8,000), ~3,000 tokens (> 1,920)
        assertTrue(denseHex.length() < chunkingConfig.getMaxDocumentChars(),
                "Input must remain under hard 8,000-char limit");
        assertTrue(estimator.estimateTokens(denseHex) > budgetConfig.getEffectiveTokenBudget(),
                "Code-aware estimator must detect token overflow on dense hex input");

        Document doc = new Document("doc-hex", denseHex, Map.of(
                "type", "FIELD",
                "className", "HexTable",
                "elementName", "DATA",
                "filePath", "src/HexTable.java",
                "chunkId", "HexTable::FIELD::DATA"
        ));

        EmbeddingException ex = assertThrows(EmbeddingException.class,
                () -> validator.validateAndAudit(List.of(doc), List.of()));
        assertTrue(ex.getMessage().contains("HexTable::FIELD::DATA"));
        assertTrue(ex.getMessage().contains("1920 tokens"));
    }

    @Test
    @DisplayName("Validation evaluates final converted document text including Package/Enclosing/Logical-ID headers")
    void validatesFinalConvertedTextIncludingHeaders() {
        ChunkingConfig chunkingConfig = new ChunkingConfig();
        EmbeddingBudgetConfig budgetConfig = new EmbeddingBudgetConfig(512, 64); // effective = 448 tokens
        ChunkBudgetEstimator estimator = new CharBasedBudgetEstimator(chunkingConfig, budgetConfig);
        EmbeddingBudgetValidator validator = new EmbeddingBudgetValidator(estimator);

        // ~430 tokens raw body fits <= 448 tokens before DocumentConverter adds headers
        String rawBody = "0x1f ".repeat(142); // 142 * 3 = 426 tokens (<= 448)
        assertTrue(estimator.estimateTokens(rawBody) <= budgetConfig.getEffectiveTokenBudget());

        CodeChunk chunk = new CodeChunk();
        chunk.setId("com.example.VeryLongDomainService::METHOD::processPayload(int,String)");
        chunk.setType(ChunkType.METHOD.name());
        chunk.setRepositoryId("repo-headers");
        chunk.setPackageName("com.example.enterprise.payments.settlement");
        chunk.setClassName("VeryLongDomainServiceImpl");
        chunk.setElementName("processPayload");
        chunk.setLogicalId("com.example.enterprise.payments.settlement.VeryLongDomainServiceImpl::METHOD::processPayload(int,String)");
        chunk.setFilePath("src/VeryLongDomainServiceImpl.java");
        chunk.setContent(rawBody);

        Document converted = new DocumentConverter().convert(chunk);
        assertTrue(converted.getText().contains("// Package: com.example.enterprise.payments.settlement"));
        assertTrue(converted.getText().contains("// Enclosing: VeryLongDomainServiceImpl"));
        assertTrue(converted.getText().contains("// Logical ID: "));
        assertTrue(estimator.estimateTokens(converted.getText()) > budgetConfig.getEffectiveTokenBudget(),
                "Header prefix should push total converted tokens over the 448-token budget");

        assertThrows(EmbeddingException.class,
                () -> validator.validateAndAudit(List.of(converted), List.of(chunk)));
    }

    @ParameterizedTest
    @CsvSource({
            "512, 64",
            "2048, 128",
            "8192, 512"
    })
    @DisplayName("Supports 512, 2048, and 8192 context windows with reserved token headroom")
    void supports5122048And8192TokenBudgets(int contextTokens, int reservedTokens) {
        int expectedEffective = contextTokens - reservedTokens;
        ChunkingConfig chunkingConfig = new ChunkingConfig() {
            @Override
            public int getMaxDocumentChars() {
                return contextTokens * 6;
            }
        };
        EmbeddingBudgetConfig budgetConfig = new EmbeddingBudgetConfig(contextTokens, reservedTokens);
        ChunkBudgetEstimator estimator = new CharBasedBudgetEstimator(chunkingConfig, budgetConfig);
        EmbeddingBudgetValidator validator = new EmbeddingBudgetValidator(estimator);

        assertEquals(expectedEffective, budgetConfig.getEffectiveTokenBudget());
        assertEquals(expectedEffective, estimator.getMaxDocumentTokens());

        int safeRepetitions = Math.max(1, (expectedEffective - 20) / 3);
        String fitting = "0x1f ".repeat(safeRepetitions);
        Document safeDoc = new Document("safe-" + contextTokens, fitting, Map.of("chunkId", "safe"));
        assertDoesNotThrow(() -> validator.validateAndAudit(List.of(safeDoc), List.of()));

        int overflowingRepetitions = (expectedEffective / 3) + 25;
        String overflowing = "0x1f ".repeat(overflowingRepetitions);
        Document overflowDoc = new Document("over-" + contextTokens, overflowing, Map.of("chunkId", "over"));
        assertThrows(EmbeddingException.class,
                () -> validator.validateAndAudit(List.of(overflowDoc), List.of()));
    }

    @Test
    @DisplayName("Top-20 observability audit uses bounded storage and logs chunkId for exact top 20 largest docs")
    void topTwentyAuditUsesBoundedStorage() {
        ChunkingConfig chunkingConfig = new ChunkingConfig();
        EmbeddingBudgetConfig budgetConfig = new EmbeddingBudgetConfig(2048, 128);
        EmbeddingBudgetValidator validator = new EmbeddingBudgetValidator(
                new CharBasedBudgetEstimator(chunkingConfig, budgetConfig));

        List<Document> docs = new ArrayList<>(60);
        for (int i = 0; i < 60; i++) {
            int size = (i + 1) * 20;
            String body = "a".repeat(size);
            docs.add(new Document("doc-" + i, body, Map.of(
                    "type", "METHOD",
                    "className", "AuditClass",
                    "elementName", "m" + i,
                    "filePath", "src/AuditClass.java",
                    "chunkId", "AuditClass::METHOD::m" + i
            )));
        }

        Logger logger = (Logger) LoggerFactory.getLogger(EmbeddingBudgetValidator.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            validator.validateAndAudit(docs, List.of());

            List<String> topLines = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(msg -> msg.startsWith("TOP-"))
                    .collect(Collectors.toList());

            assertEquals(20, topLines.size(), "Must log strictly the top 20 largest documents");
            assertTrue(topLines.get(0).contains("chunkId=AuditClass::METHOD::m59"));
            assertTrue(topLines.get(0).contains("estTokens="));
            assertTrue(topLines.get(19).contains("chunkId=AuditClass::METHOD::m40"));
            assertFalse(topLines.stream().anyMatch(m -> m.contains("chunkId=AuditClass::METHOD::m39")));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("Streaming validate(slice, accumulator) emits zero per-slice INFO top-20 logs and summarizes globally once")
    void streamingValidationSuppressesPerSliceInfoTablesAndLogsGlobalTopTwentyOnce() {
        ChunkingConfig chunkingConfig = new ChunkingConfig();
        EmbeddingBudgetConfig budgetConfig = new EmbeddingBudgetConfig(2048, 128);
        EmbeddingBudgetValidator validator = new EmbeddingBudgetValidator(
                new CharBasedBudgetEstimator(chunkingConfig, budgetConfig));
        EmbeddingBudgetValidator.AuditAccumulator accumulator = validator.createAuditAccumulator();

        Logger logger = (Logger) LoggerFactory.getLogger(EmbeddingBudgetValidator.class);
        Level previousLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int sliceIdx = 0; sliceIdx < 4; sliceIdx++) {
                List<Document> slice = new ArrayList<>(10);
                for (int j = 0; j < 10; j++) {
                    int docNum = sliceIdx * 10 + j; // 0..39
                    int size = (docNum + 1) * 25;
                    Map<String, Object> meta = docNum == 39
                            ? Map.of(
                                    "type", "FIELD",
                                    "className", "StreamClass",
                                    "elementName", "d" + docNum,
                                    "filePath", "src/StreamClass.java",
                                    "chunkId", "StreamClass::FIELD::d" + docNum + "#refrag0",
                                    "parent_chunk_id", "StreamClass::FIELD::d" + docNum)
                            : Map.of(
                                    "type", "METHOD",
                                    "className", "StreamClass",
                                    "elementName", "m" + docNum,
                                    "filePath", "src/StreamClass.java",
                                    "chunkId", "StreamClass::METHOD::m" + docNum);
                    slice.add(new Document("stream-doc-" + docNum, "b".repeat(size), meta));
                }
                validator.validate(slice, accumulator);
            }

            List<ILoggingEvent> preSummaryInfoTop = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.INFO)
                    .filter(e -> e.getFormattedMessage().contains("TOP-")
                            || e.getFormattedMessage().contains("EMBEDDING BUDGET OBSERVABILITY LOG"))
                    .toList();
            assertTrue(preSummaryInfoTop.isEmpty(),
                    "Per-slice validate() must emit zero INFO top-20 tables, found: " + preSummaryInfoTop);

            appender.list.clear();
            validator.logAuditSummary("streaming-repo", accumulator);

            List<String> summaryInfoLines = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.INFO)
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
            assertEquals(1, summaryInfoLines.size(), "logAuditSummary must emit exactly one INFO line");
            String summaryLine = summaryInfoLines.get(0);
            assertTrue(summaryLine.contains("repo='streaming-repo'"));
            assertTrue(summaryLine.contains("validatedDocs=40"));
            assertTrue(summaryLine.contains("refragmentedDocs=1"));
            assertTrue(summaryLine.contains("peakChars=1000"));
            assertTrue(summaryLine.contains("topChunkId='StreamClass::FIELD::d39#refrag0'"));

            List<String> debugTopLines = appender.list.stream()
                    .filter(e -> e.getLevel() == Level.DEBUG)
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(msg -> msg.startsWith("TOP-"))
                    .toList();
            assertEquals(20, debugTopLines.size(),
                    "logAuditSummary must log exact global top-20 at DEBUG");
            assertTrue(debugTopLines.get(0).contains("chunkId=StreamClass::FIELD::d39#refrag0"));
            assertTrue(debugTopLines.get(19).contains("chunkId=StreamClass::METHOD::m20"));
            assertFalse(debugTopLines.stream().anyMatch(m -> m.contains("chunkId=StreamClass::METHOD::m19")));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
    }
}
