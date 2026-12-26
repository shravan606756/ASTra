package com.shravan.jcode_intelligence.parser;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.ref.SoftReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MetadataExtractorCacheTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("MetadataExtractor PARSED_CU_CACHE stores CompilationUnits via SoftReference, treats cleared entries as misses, and invalidates on mtime change")
    @SuppressWarnings("unchecked")
    void testSoftCachedCuMissAndMtimeInvalidation() throws Exception {
        Path pkgDir = tempDir.resolve("src/main/java/com/acme");
        Files.createDirectories(pkgDir);
        Path helper = pkgDir.resolve("Helper.java");
        Path caller = pkgDir.resolve("Caller.java");

        Files.writeString(helper, """
                package com.acme;
                public class Helper {
                    public String label() { return "v1"; }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(caller, """
                package com.acme;
                public class Caller {
                    public void run(Helper h) { h.label(); }
                }
                """, StandardCharsets.UTF_8);

        JavaParser jp = new JavaParserConfig().javaParser();
        CompilationUnit callerCu = jp.parse(caller).getResult().orElseThrow();
        MetadataExtractor extractor = new MetadataExtractor();
        MethodCallExpr call = callerCu.findFirst(MethodCallExpr.class).orElseThrow();

        // Populate PARSED_CU_CACHE via package lookup / type inference
        var cacheField = MetadataExtractor.class.getDeclaredField("PARSED_CU_CACHE");
        cacheField.setAccessible(true);
        Map<Path, Object> cache = (Map<Path, Object>) cacheField.get(null);
        cache.remove(helper.toAbsolutePath().normalize());

        var parseCached = MetadataExtractor.class.getDeclaredMethod("parseCachedCu", Path.class);
        parseCached.setAccessible(true);
        CompilationUnit cu1 = (CompilationUnit) parseCached.invoke(null, helper);
        assertNotNull(cu1);
        assertEquals("com.acme.Helper", extractor.getPackageName(cu1) + ".Helper");

        // Hit returns same instance while SoftReference is intact
        CompilationUnit cuHit = (CompilationUnit) parseCached.invoke(null, helper);
        assertSame(cu1, cuHit);

        // Clear the SoftReference inside CachedParsedCu and confirm subsequent lookup treats it as miss & reparses cleanly
        Object entry = cache.get(helper.toAbsolutePath().normalize());
        assertNotNull(entry);
        var cuRefMethod = entry.getClass().getDeclaredMethod("cuRef");
        cuRefMethod.setAccessible(true);
        SoftReference<?> ref = (SoftReference<?>) cuRefMethod.invoke(entry);
        assertNotNull(ref);
        ref.clear();

        CompilationUnit cuRefilled = (CompilationUnit) parseCached.invoke(null, helper);
        assertNotNull(cuRefilled, "Cleared SoftReference must trigger re-parse rather than returning null");
        assertNotSame(cu1, cuRefilled);

        // Mtime invalidation reloads modified file
        Files.writeString(helper, """
                package com.acme;
                public class Helper {
                    public Integer label() { return 42; }
                }
                """, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(helper, FileTime.fromMillis(System.currentTimeMillis() + 5_000L));
        CompilationUnit cuModified = (CompilationUnit) parseCached.invoke(null, helper);
        assertNotNull(cuModified);
        assertNotSame(cuRefilled, cuModified);
        assertTrue(cuModified.toString().contains("Integer label()"));
        assertNotNull(call);
    }
}
