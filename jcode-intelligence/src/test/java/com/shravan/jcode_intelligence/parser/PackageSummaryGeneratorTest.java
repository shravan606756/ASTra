package com.shravan.jcode_intelligence.parser;

import com.shravan.jcode_intelligence.model.ChunkType;
import com.shravan.jcode_intelligence.model.CodeChunk;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PackageSummaryGeneratorTest {

    private final PackageSummaryGenerator generator = new PackageSummaryGenerator();

    @Test
    @DisplayName("Accumulator retains nonblank packages and produces summary with qualifying depth-zero types")
    void testAccumulatorBasic() {
        PackageSummaryGenerator.Accumulator acc = generator.createAccumulator();

        CodeChunk classChunk = createChunk("com.example.service", "CLASS", "UserService", 0);
        CodeChunk methodChunk = createChunk("com.example.service", "METHOD", "findUser", 1);
        CodeChunk interfaceChunk = createChunk("com.example.service", "INTERFACE", "UserRepository", 0);

        acc.accumulate(List.of(classChunk, methodChunk, interfaceChunk));

        List<CodeChunk> summaries = acc.generateSummaries();
        assertEquals(1, summaries.size());

        CodeChunk summary = summaries.get(0);
        assertEquals("package:com.example.service::PACKAGE", summary.getId());
        assertEquals("PACKAGE", summary.getType());
        assertEquals("com.example.service", summary.getPackageName());
        assertEquals("com.example.service", summary.getElementName());
        assertEquals("", summary.getClassName());
        assertEquals("", summary.getFilePath());
        assertEquals(1, summary.getStartLine());
        assertEquals(1, summary.getEndLine());
        assertEquals("Java", summary.getLanguage());
        assertTrue(summary.isSummarized());
        assertFalse(summary.isFragmented());

        String content = summary.getContent();
        assertTrue(content.contains("Package: com.example.service"));
        assertTrue(content.contains("Total 2 top-level types"));
        assertTrue(content.contains("- CLASS UserService"));
        assertTrue(content.contains("- INTERFACE UserRepository"));
        assertFalse(content.contains("findUser"));
        assertTrue(content.contains("CLASS: 1"));
        assertTrue(content.contains("INTERFACE: 1"));
    }

    @Test
    @DisplayName("Packages with no qualifying depth-zero types are still retained")
    void testPackageWithNoQualifyingTypes() {
        PackageSummaryGenerator.Accumulator acc = generator.createAccumulator();

        // Only method chunks and inner classes (depth > 0)
        CodeChunk methodChunk = createChunk("com.example.empty", "METHOD", "doSomething", 1);
        CodeChunk innerClass = createChunk("com.example.empty", "CLASS", "InnerHelper", 1);

        acc.accumulate(List.of(methodChunk, innerClass));

        List<CodeChunk> summaries = acc.generateSummaries();
        assertEquals(1, summaries.size());

        CodeChunk summary = summaries.get(0);
        assertEquals("package:com.example.empty::PACKAGE", summary.getId());
        assertTrue(summary.getContent().contains("Total 0 top-level types"));
    }

    @Test
    @DisplayName("Blank or null package names are ignored")
    void testBlankPackagesIgnored() {
        PackageSummaryGenerator.Accumulator acc = generator.createAccumulator();

        CodeChunk nullPkg = createChunk(null, "CLASS", "A", 0);
        CodeChunk blankPkg = createChunk("   ", "CLASS", "B", 0);

        acc.accumulate(List.of(nullPkg, blankPkg));

        List<CodeChunk> summaries = acc.generateSummaries();
        assertTrue(summaries.isEmpty());
    }

    @Test
    @DisplayName("First 100 type entries are retained in encounter order and excess types are omitted with comment")
    void testFirst100TypesLimit() {
        PackageSummaryGenerator.Accumulator acc = generator.createAccumulator();

        List<CodeChunk> chunks = new ArrayList<>();
        for (int i = 1; i <= 120; i++) {
            chunks.add(createChunk("com.example.huge", "CLASS", "Type" + i, 0));
        }

        acc.accumulate(chunks);

        List<CodeChunk> summaries = acc.generateSummaries();
        assertEquals(1, summaries.size());

        CodeChunk summary = summaries.get(0);
        String content = summary.getContent();

        assertTrue(content.contains("Total 120 top-level types"));
        assertTrue(content.contains("- CLASS Type1\n"));
        assertTrue(content.contains("- CLASS Type100\n"));
        assertFalse(content.contains("- CLASS Type101\n"));
        assertTrue(content.contains("// ... 20 additional top-level types omitted from package summary"));
        assertTrue(content.contains("CLASS: 120"));
    }

    @Test
    @DisplayName("generatePackageSummaries(List) produces identical output to Accumulator")
    void testParityBetweenGenerateListAndAccumulator() {
        List<CodeChunk> chunks = List.of(
                createChunk("com.shravan.test", "CLASS", "App", 0),
                createChunk("com.shravan.test", "ENUM", "Status", 0),
                createChunk("com.shravan.test", "RECORD", "Point", 0),
                createChunk("com.shravan.other", "INTERFACE", "Runner", 0)
        );

        List<CodeChunk> listSummaries = generator.generatePackageSummaries(chunks);

        PackageSummaryGenerator.Accumulator acc = generator.createAccumulator();
        acc.accumulate(chunks);
        List<CodeChunk> accSummaries = acc.generateSummaries();

        assertEquals(listSummaries.size(), accSummaries.size());
        for (int i = 0; i < listSummaries.size(); i++) {
            CodeChunk c1 = listSummaries.get(i);
            CodeChunk c2 = accSummaries.get(i);
            assertEquals(c1.getId(), c2.getId());
            assertEquals(c1.getType(), c2.getType());
            assertEquals(c1.getPackageName(), c2.getPackageName());
            assertEquals(c1.getContent(), c2.getContent());
        }
    }

    @Test
    @DisplayName("Package summary respects character budget when type names are exceptionally large")
    void testPackageSummaryBudgetTruncation() {
        PackageSummaryGenerator.Accumulator acc = generator.createAccumulator();

        List<CodeChunk> chunks = new ArrayList<>();
        String longTypeName = "A".repeat(200);
        for (int i = 1; i <= 50; i++) {
            chunks.add(createChunk("com.example.budget", "CLASS", longTypeName + i, 0));
        }

        acc.accumulate(chunks);

        List<CodeChunk> summaries = acc.generateSummaries();
        assertEquals(1, summaries.size());

        CodeChunk summary = summaries.get(0);
        assertTrue(summary.getContent().length() <= 8000, "Summary must fit within 8000 chars");
        assertTrue(summary.getContent().contains("Total 50 top-level types"));
        assertTrue(summary.getContent().contains("CLASS: 50"), "All type counts must be preserved");
        assertTrue(summary.getContent().contains("additional top-level types omitted from package summary"));
    }

    @Test
    @DisplayName("Package summary includes records, enums, interfaces and classes with census and budget invariants")
    void testPackageSummaryWithRecordsAndEnums() {
        PackageSummaryGenerator.Accumulator acc = generator.createAccumulator();

        CodeChunk classChunk = createChunk("com.example.types", "CLASS", "User", 0);
        CodeChunk recordChunk = createChunk("com.example.types", "RECORD", "Point", 0);
        CodeChunk enumChunk = createChunk("com.example.types", "ENUM", "Role", 0);
        CodeChunk ifaceChunk = createChunk("com.example.types", "INTERFACE", "Identifiable", 0);

        acc.accumulate(List.of(classChunk, recordChunk, enumChunk, ifaceChunk));

        List<CodeChunk> summaries = acc.generateSummaries();
        assertEquals(1, summaries.size());

        CodeChunk summary = summaries.get(0);
        String content = summary.getContent();
        assertTrue(content.contains("Total 4 top-level types"));
        assertTrue(content.contains("- CLASS User"));
        assertTrue(content.contains("- RECORD Point"));
        assertTrue(content.contains("- ENUM Role"));
        assertTrue(content.contains("- INTERFACE Identifiable"));
        assertTrue(content.contains("CLASS: 1"));
        assertTrue(content.contains("RECORD: 1"));
        assertTrue(content.contains("ENUM: 1"));
        assertTrue(content.contains("INTERFACE: 1"));
    }

    private CodeChunk createChunk(String pkg, String type, String name, int depth) {
        CodeChunk chunk = new CodeChunk();
        chunk.setId("chunk-" + name);
        chunk.setPackageName(pkg);
        chunk.setType(type);
        chunk.setElementName(name);
        chunk.setNestingDepth(depth);
        return chunk;
    }
}
