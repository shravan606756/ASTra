package com.shravan.astra.llm;

import com.shravan.astra.dto.response.ChunkResponse;
import com.shravan.astra.dto.response.GroupedSourceResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LiveCitationResolverTest {

    private final LiveCitationResolver resolver = new LiveCitationResolver();

    private static GroupedSourceResponse fileGroup(String path, String pkg, String cls, String elem, int start, int end) {
        ChunkResponse chunk = new ChunkResponse("METHOD", "repo-1", pkg, cls, elem, elem + "()", path, start, end, "code");
        GroupedSourceResponse group = new GroupedSourceResponse(path, "repo-1", cls);
        group.setSourceType("FILE");
        group.setPackageName(pkg);
        group.setLineRanges(List.of(start + "-" + end));
        group.setSymbols(List.of(elem));
        group.setChunks(List.of(chunk));
        return group;
    }

    @Test
    @DisplayName("Preserves citation markers inside fenced code blocks (``` and ~~~) and inline backticks while resolving prose")
    void testPreservesCodeBlocksAndInlineSpans() {
        GroupedSourceResponse foo = fileGroup("src/main/java/com/example/Foo.java", "com.example", "Foo", "bar", 10, 25);

        String answer = ""
                + "Real prose claim [cite: src/main/java/com/example/Foo.java:10-25#bar].\n"
                + "Inline example: `[cite: src/main/java/com/example/Foo.java:10-25#bar]` and ``[cite: Fake.java:1-5]``.\n"
                + "```java\n"
                + "// [cite: src/main/java/com/example/Foo.java:10-25#bar]\n"
                + "String tag = \"[cite: Fake.java:1-5]\";\n"
                + "```\n"
                + "~~~text\n"
                + "[cite: src/main/java/com/example/Foo.java:10-25#bar]\n"
                + "~~~\n"
                + "Trailing prose [cite: src/main/java/com/example/Foo.java:10-25#bar].";

        LiveCitationResolver.ResolvedAnswer resolved = resolver.resolve(answer, List.of(foo));

        assertEquals(1, resolved.citedCount());
        assertEquals(1, foo.getCitationIndex());
        assertEquals(
                "Real prose claim [1].\n"
                        + "Inline example: `[cite: src/main/java/com/example/Foo.java:10-25#bar]` and ``[cite: Fake.java:1-5]``.\n"
                        + "```java\n"
                        + "// [cite: src/main/java/com/example/Foo.java:10-25#bar]\n"
                        + "String tag = \"[cite: Fake.java:1-5]\";\n"
                        + "```\n"
                        + "~~~text\n"
                        + "[cite: src/main/java/com/example/Foo.java:10-25#bar]\n"
                        + "~~~\n"
                        + "Trailing prose [1].",
                resolved.answer()
        );
    }

    @Test
    @DisplayName("Unterminated [cite: blocks before newline, another [cite:, or EOF preserve prose and do not swallow later citations")
    void testUnterminatedCitationDoesNotSwallowLaterText() {
        GroupedSourceResponse foo = fileGroup("src/Foo.java", "com.example", "Foo", "run", 10, 20);
        GroupedSourceResponse bar = fileGroup("src/Bar.java", "com.example", "Bar", "exec", 30, 40);

        String answer = ""
                + "Broken before newline [cite: Foo.java:1-10 and important prose\n"
                + "Valid next line [cite: src/Foo.java:10-20#run].\n"
                + "Broken before next opener [cite: Foo.java:1-5 middle text [cite: src/Bar.java:30-40#exec].\n"
                + "Trailing unterminated [cite: Bar.java:30-40";

        LiveCitationResolver.ResolvedAnswer resolved = resolver.resolve(answer, List.of(foo, bar));

        assertEquals(2, resolved.citedCount());
        assertEquals(
                "Broken before newline [cite: Foo.java:1-10 and important prose\n"
                        + "Valid next line [1].\n"
                        + "Broken before next opener [cite: Foo.java:1-5 middle text [2].\n"
                        + "Trailing unterminated [cite: Bar.java:30-40",
                resolved.answer()
        );
        assertEquals("src/Foo.java", resolved.groupedSources().get(0).getFilePath());
        assertEquals(1, resolved.groupedSources().get(0).getCitationIndex());
        assertEquals("src/Bar.java", resolved.groupedSources().get(1).getFilePath());
        assertEquals(2, resolved.groupedSources().get(1).getCitationIndex());
    }

    @Test
    @DisplayName("Exact normalized path wins over suffix match, normalizing separators and leading prefixes")
    void testExactPathWinsOverSuffixMatch() {
        GroupedSourceResponse nested = fileGroup("mod-a/Foo.java", "com.a", "Foo", "doWork", 10, 20);
        GroupedSourceResponse exact = fileGroup("Foo.java", "com.root", "Foo", "doWork", 10, 20);

        LiveCitationResolver.ResolvedAnswer resolved = resolver.resolve(
                "Root claim [cite: ./Foo.java:10-20#doWork] and nested [cite: mod-a\\Foo.java:10-20#doWork].",
                List.of(nested, exact)
        );

        assertEquals(2, resolved.citedCount());
        assertEquals("Root claim [1] and nested [2].", resolved.answer());
        assertEquals(exact, resolved.groupedSources().get(0));
        assertEquals(nested, resolved.groupedSources().get(1));
    }

    @Test
    @DisplayName("Ambiguous suffix match across multiple modules is rejected while non-segment suffixes do not match")
    void testAmbiguousAndNonSegmentSuffixMatchesRejected() {
        GroupedSourceResponse modA = fileGroup("mod-a/Foo.java", "com.a", "Foo", "doWork", 10, 20);
        GroupedSourceResponse modB = fileGroup("mod-b/Foo.java", "com.b", "Foo", "doWork", 10, 20);

        LiveCitationResolver.ResolvedAnswer ambiguous = resolver.resolve(
                "Ambiguous [cite: Foo.java:10-20#doWork].",
                List.of(modA, modB)
        );
        assertEquals(0, ambiguous.citedCount());
        assertEquals("Ambiguous.", ambiguous.answer());
        assertNull(modA.getCitationIndex());
        assertNull(modB.getCitationIndex());

        GroupedSourceResponse single = fileGroup("mod-a/Foo.java", "com.a", "Foo", "doWork", 10, 20);
        LiveCitationResolver.ResolvedAnswer partialSegment = resolver.resolve(
                "Bad suffix [cite: oo.java:10-20#doWork] and good suffix [cite: Foo.java:10-20#doWork].",
                List.of(single)
        );
        assertEquals(1, partialSegment.citedCount());
        assertEquals("Bad suffix and good suffix [1].", partialSegment.answer());
    }
}
