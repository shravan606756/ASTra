package com.shravan.jcode_intelligence;

import com.shravan.jcode_intelligence.converter.DocumentConverter;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.util.DocumentIdGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

public class DocumentConverterNullMetadataTest {

    @Test
    public void testEmptyCodeChunkConversionHasZeroNullMetadataValues() {
        DocumentConverter converter = new DocumentConverter();
        CodeChunk emptyChunk = new CodeChunk();

        Document doc = converter.convert(emptyChunk);

        assertNotNull(doc);
        assertNotNull(doc.getMetadata());

        // Verify NO metadata value is null
        for (Map.Entry<String, Object> entry : doc.getMetadata().entrySet()) {
            assertNotNull(entry.getValue(),
                    "Metadata key '" + entry.getKey() + "' MUST NOT have a null value");
        }
    }

    @Test
    public void testPackageChunkWithNullListsHasZeroNullMetadataValues() {
        DocumentConverter converter = new DocumentConverter();

        CodeChunk pkgChunk = new CodeChunk();
        pkgChunk.setType("PACKAGE");
        pkgChunk.setPackageName("com.example");
        pkgChunk.setElementName("com.example");
        pkgChunk.setContent("Package summary content");
        // imports, annotations, modifiers are left null

        Document doc = converter.convert(pkgChunk);

        assertNotNull(doc);
        for (Map.Entry<String, Object> entry : doc.getMetadata().entrySet()) {
            assertNotNull(entry.getValue(),
                    "Metadata key '" + entry.getKey() + "' MUST NOT have a null value");
        }
    }

    @Test
    public void testChunkWithNestedRelationshipsHasZeroNullMetadataValues() {
        DocumentConverter converter = new DocumentConverter();

        CodeChunk chunk = new CodeChunk();
        chunk.setType("CLASS");
        chunk.setClassName("TestClass");

        Map<String, List<String>> rels = new HashMap<>();
        rels.put("extends", List.of("Base"));
        rels.put("nullRel", null);
        chunk.setRelationships(rels);

        Document doc = converter.convert(chunk);

        assertNotNull(doc);
        for (Map.Entry<String, Object> entry : doc.getMetadata().entrySet()) {
            assertNotNull(entry.getValue(),
                    "Metadata key '" + entry.getKey() + "' MUST NOT have a null value");
        }

        if (doc.getMetadata().containsKey("relationships")) {
            @SuppressWarnings("unchecked")
            Map<String, List<String>> docRels = (Map<String, List<String>>) doc.getMetadata().get("relationships");
            assertFalse(docRels.containsKey("nullRel"), "Null relationships should be filtered out");
        }
    }

    @Test
    public void testConvertedDocumentHasDeterministicExplicitId() {
        DocumentConverter converter = new DocumentConverter();

        CodeChunk chunk = new CodeChunk();
        chunk.setId("chunk:com.example.Service::METHOD");
        chunk.setRepositoryId("my-repo");
        chunk.setContent("public void test() {}");

        Document doc = converter.convert(chunk);

        assertNotNull(doc.getId(), "Document ID must not be null");
        String expectedId = DocumentIdGenerator.generateDeterministicId("my-repo", chunk.getId(), chunk.getContent());
        assertEquals(expectedId, doc.getId(), "Document ID must match deterministic ID formula");
        assertEquals(3, UUID.fromString(doc.getId()).version(), "Document ID must be RFC-4122 v3 UUID");
    }

    @Test
    public void testFragmentConversionPropagatesLogicalAndParentCallableIds() {
        DocumentConverter converter = new DocumentConverter();

        CodeChunk fragChunk = new CodeChunk();
        fragChunk.setType("METHOD_FRAGMENT");
        fragChunk.setRepositoryId("my-repo");
        fragChunk.setClassName("Calculator");
        fragChunk.setMethodName("compute");
        fragChunk.setParentChunkId("com.example.Calculator::CLASS");
        fragChunk.setParentCallableId("com.example.Calculator::CLASS::METHOD::compute(int, int)");
        fragChunk.setLogicalId("com.example.Calculator::CLASS::METHOD::compute(int, int)#fragment0");
        fragChunk.setId("com.example.Calculator::CLASS::METHOD_FRAGMENT::compute(int, int)#fragment0");
        fragChunk.setFragmentIndex(0);
        fragChunk.setContent("return a + b;");

        Document doc = converter.convert(fragChunk);

        assertNotNull(doc);
        assertEquals("com.example.Calculator::CLASS::METHOD::compute(int, int)", doc.getMetadata().get("parentCallableId"));
        assertEquals("com.example.Calculator::CLASS::METHOD::compute(int, int)#fragment0", doc.getMetadata().get("logicalId"));
        assertEquals("com.example.Calculator::CLASS::METHOD_FRAGMENT::compute(int, int)#fragment0", doc.getMetadata().get("chunkId"));

        for (Map.Entry<String, Object> entry : doc.getMetadata().entrySet()) {
            assertNotNull(entry.getValue(), "Metadata key '" + entry.getKey() + "' must not have a null value");
        }
    }
}
