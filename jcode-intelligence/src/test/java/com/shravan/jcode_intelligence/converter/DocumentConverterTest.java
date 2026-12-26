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
import java.util.Map;
import java.util.stream.Collectors;

import static org.mockito.Mockito.*;

import static org.junit.jupiter.api.Assertions.*;

class DocumentConverterTest {

    @Test
    void preservesSupplementaryCharactersAtBoundaryAndSingleLineBounds() {
        ChunkBudgetEstimator estimator = mock(ChunkBudgetEstimator.class);
        when(estimator.getMaxDocumentBudget()).thenReturn(5);
        when(estimator.getMaxDocumentTokens()).thenReturn(5);
        when(estimator.estimateTokens(anyString())).thenAnswer(inv -> ((String) inv.getArgument(0)).length());
        String body = "abcd😀efgh😀ijkl";
        List<Document> fragments = DocumentConverter.refragmentOversizedDocuments(
                List.of(new Document(body, Map.of("startLine", 7, "endLine", 7))), estimator);
        assertTrue(fragments.size() > 1);
        for (Document fragment : fragments) {
            assertTrue(fragment.getText().length() <= 5);
            assertTrue(java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(fragment.getText()));
            assertEquals(7, fragment.getMetadata().get("startLine"));
            assertEquals(7, fragment.getMetadata().get("endLine"));
        }
        assertEquals(body, fragments.stream().map(Document::getText).collect(Collectors.joining()));
    }

    @Test
    void assignsActualSourceLinesWithoutCountingRepeatedHeaders() {
        ChunkBudgetEstimator estimator = mock(ChunkBudgetEstimator.class);
        when(estimator.getMaxDocumentBudget()).thenReturn(80);
        when(estimator.getMaxDocumentTokens()).thenReturn(80);
        when(estimator.estimateTokens(anyString())).thenAnswer(inv -> ((String) inv.getArgument(0)).length());
        String header = "// Enclosing: Example\n";
        String body = ("x".repeat(39) + "\n").repeat(4);
        List<Document> fragments = DocumentConverter.refragmentOversizedDocuments(
                List.of(new Document(header + body, Map.of("startLine", 10, "endLine", 13))), estimator);
        assertEquals(4, fragments.size());
        for (int i = 0; i < fragments.size(); i++) {
            assertEquals(10 + i, fragments.get(i).getMetadata().get("startLine"));
            assertEquals(10 + i, fragments.get(i).getMetadata().get("endLine"));
        }
    }

    @Test
    void countsOnlyBodyLinesWhenHeaderIsTooLargeToRepeat() {
        ChunkBudgetEstimator estimator = mock(ChunkBudgetEstimator.class);
        when(estimator.getMaxDocumentBudget()).thenReturn(40);
        when(estimator.getMaxDocumentTokens()).thenReturn(40);
        when(estimator.estimateTokens(anyString())).thenAnswer(inv -> ((String) inv.getArgument(0)).length());
        String header = "// Enclosing: " + "x".repeat(65) + "\n";
        String body = ("y".repeat(39) + "\n").repeat(2);
        List<Document> fragments = DocumentConverter.refragmentOversizedDocuments(
                List.of(new Document(header + body, Map.of("startLine", 10, "endLine", 11))), estimator);
        List<Document> bodyFragments = fragments.stream()
                .filter(doc -> doc.getText().startsWith("y")).toList();
        assertEquals(2, bodyFragments.size());
        assertEquals(10, bodyFragments.get(0).getMetadata().get("startLine"));
        assertEquals(11, bodyFragments.get(1).getMetadata().get("startLine"));
        assertEquals(header + body, fragments.stream().map(Document::getText).collect(Collectors.joining()));
    }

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

    @Test
    @DisplayName("Synthesized summaries keep parent [startLine, endLine] while verbatim sources narrow per fragment")
    void refragmentingSynthesizedSummaryPreservesParentLineRangeAndNarrowsVerbatimSources() {
        ChunkBudgetEstimator estimator = mock(ChunkBudgetEstimator.class);
        when(estimator.getMaxDocumentBudget()).thenReturn(80);
        when(estimator.getMaxDocumentTokens()).thenReturn(80);
        when(estimator.estimateTokens(anyString())).thenAnswer(inv -> ((String) inv.getArgument(0)).length());

        // 1. Synthesized CLASS summary: rendered multi-line summary (4 lines) spanning source lines 10..200
        String summaryText = ("// Summary line " + "x".repeat(25) + "\n").repeat(4);
        Document classSummaryDoc = new Document("class-doc-id", summaryText, Map.of(
                "type", ChunkType.CLASS.name(),
                "summarized", true,
                "startLine", 10,
                "endLine", 200,
                "chunkId", "com.example.BigClass::CLASS"
        ));
        List<Document> summaryFrags = DocumentConverter.refragmentOversizedDocuments(List.of(classSummaryDoc), estimator);
        assertEquals(4, summaryFrags.size());
        for (Document child : summaryFrags) {
            assertEquals(10, child.getMetadata().get("startLine"),
                    "Synthesized CLASS summary child must retain parent startLine");
            assertEquals(200, child.getMetadata().get("endLine"),
                    "Synthesized CLASS summary child must retain parent endLine");
        }

        // 2. METHOD_FRAGMENT chunks contain synthetic signature/variable-context lines and must keep parent range
        String fragText = "// Fragment 0 of method\n"
                + "public void run() {\n"
                + ("// synthetic preamble\n")
                + ("System.out.println(\"frag_" + "z".repeat(20) + "\");\n").repeat(3)
                + "}\n";
        Document methodFragDoc = new Document("frag-doc-id", fragText, Map.of(
                "type", ChunkType.METHOD_FRAGMENT.name(),
                "summarized", false,
                "startLine", 40,
                "endLine", 45,
                "chunkId", "com.example.BigClass::METHOD_FRAGMENT::METHOD::run()#fragment0"
        ));
        List<Document> methodFragChildren = DocumentConverter.refragmentOversizedDocuments(List.of(methodFragDoc), estimator);
        assertTrue(methodFragChildren.size() > 1);
        for (Document child : methodFragChildren) {
            assertEquals(40, child.getMetadata().get("startLine"),
                    "METHOD_FRAGMENT child must retain parent startLine");
            assertEquals(45, child.getMetadata().get("endLine"),
                    "METHOD_FRAGMENT child must retain parent endLine");
        }

        // 3. Verbatim METHOD source: multi-line body matching exact source lines 25..28
        String methodText = ("System.out.println(\"line_" + "y".repeat(20) + "\");\n").repeat(4);
        Document methodDoc = new Document("method-doc-id", methodText, Map.of(
                "type", ChunkType.METHOD.name(),
                "summarized", false,
                "startLine", 25,
                "endLine", 28,
                "chunkId", "com.example.BigClass::CLASS::METHOD::run()"
        ));
        List<Document> methodFrags = DocumentConverter.refragmentOversizedDocuments(List.of(methodDoc), estimator);
        assertEquals(4, methodFrags.size());
        for (int i = 0; i < methodFrags.size(); i++) {
            assertEquals(25 + i, methodFrags.get(i).getMetadata().get("startLine"));
            assertEquals(25 + i, methodFrags.get(i).getMetadata().get("endLine"));
        }
    }
}
