package com.shravan.jcode_intelligence.converter;

import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingBudgetConfig;
import com.shravan.jcode_intelligence.model.ChunkType;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.parser.CharBasedBudgetEstimator;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DocumentConverterTest {

    @Test
    @DisplayName("Pre-staging refragmentation emits deterministic fragment IDs and parent metadata across runs")
    void fragmentIdsRemainDeterministicAcrossRuns() {
        DocumentConverter converter = new DocumentConverter();
        ChunkBudgetEstimator estimator = new CharBasedBudgetEstimator(
                new ChunkingConfig(),
                new EmbeddingBudgetConfig(512, 64)); // effective = 448 tokens

        StringBuilder denseArray = new StringBuilder("public static final int[] TABLE = {\n");
        for (int i = 0; i < 600; i++) {
            denseArray.append("    0x1f00,\n");
        }
        denseArray.append("};");

        CodeChunk chunk = new CodeChunk();
        chunk.setId("com.example.Tables::FIELD::TABLE");
        chunk.setType(ChunkType.FIELD.name());
        chunk.setRepositoryId("repo-det");
        chunk.setPackageName("com.example");
        chunk.setClassName("Tables");
        chunk.setElementName("TABLE");
        chunk.setLogicalId("com.example.Tables::FIELD::TABLE");
        chunk.setFilePath("src/com/example/Tables.java");
        chunk.setStartLine(5);
        chunk.setEndLine(607);
        chunk.setContent(denseArray.toString());

        List<Document> run1 = converter.convertAndRefragment(List.of(chunk), estimator);
        List<Document> run2 = converter.convertAndRefragment(List.of(chunk), estimator);

        assertTrue(run1.size() >= 3, "Dense field should refragment into multiple child documents");
        assertEquals(run1.size(), run2.size(), "Refragment count must be deterministic");

        StringBuilder reconstructedBody = new StringBuilder();
        for (int i = 0; i < run1.size(); i++) {
            Document d1 = run1.get(i);
            Document d2 = run2.get(i);

            assertEquals(d1.getId(), d2.getId(), "Child document UUID must be deterministic at index " + i);
            assertEquals(d1.getText(), d2.getText());
            assertTrue(estimator.estimateTokens(d1.getText()) <= estimator.getMaxDocumentTokens(),
                    "Every refragmented child including header prefix must fit within effectiveTokenBudget");
            assertEquals("com.example.Tables::FIELD::TABLE", d1.getMetadata().get("parent_chunk_id"));
            assertEquals(i, d1.getMetadata().get("fragment_index"));
            assertEquals(run1.size(), d1.getMetadata().get("fragment_count"));
            assertEquals("src/com/example/Tables.java", d1.getMetadata().get("filePath"));
            assertEquals("FIELD", d1.getMetadata().get("chunkType"));

            String text = d1.getText();
            assertTrue(text.contains("// Package: com.example"));
            assertTrue(text.contains("// Enclosing: Tables"));
            String headerEndMarker = "// Logical ID: com.example.Tables::FIELD::TABLE\n";
            int bodyStart = text.indexOf(headerEndMarker);
            assertTrue(bodyStart >= 0);
            reconstructedBody.append(text.substring(bodyStart + headerEndMarker.length()));
        }

        assertEquals(denseArray.toString(), reconstructedBody.toString(),
                "100% of original body content must be preserved across child fragments");
    }
}
