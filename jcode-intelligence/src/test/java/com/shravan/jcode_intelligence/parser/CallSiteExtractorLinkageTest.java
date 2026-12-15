package com.shravan.jcode_intelligence.parser;

import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import com.shravan.jcode_intelligence.model.calls.CallKind;
import com.shravan.jcode_intelligence.model.calls.CallSiteRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CallSiteExtractorLinkageTest {

    @TempDir
    Path tempDir;

    @Test
    void linkageErrorDuringTypeSolverResolutionDowngradesToUnresolvedWithoutAbortingFile() throws Exception {
        Path srcRoot = tempDir.resolve("src/main/java");
        Path callerFile = srcRoot.resolve("com/example/BrokenJCacheCaller.java");
        Files.createDirectories(callerFile.getParent());
        Files.writeString(callerFile, """
                package com.example;

                import com.missing.JCacheSupport;
                import java.util.function.Function;

                public class BrokenJCacheCaller {
                    public void invoke(JCacheSupport support) {
                        support.getDetails();
                        Function<JCacheSupport, Object> fn = JCacheSupport::getDetails;
                        new BrokenJCacheCaller().healthyLocal();
                    }

                    public void healthyLocal() {}
                }
                """, StandardCharsets.UTF_8);

        CombinedTypeSolver combined = new CombinedTypeSolver(
                linkageFailingSolver("com.missing.JCacheSupport", "javax/cache/annotation/CacheMethodDetails"),
                new JavaParserTypeSolver(srcRoot),
                new ReflectionTypeSolver(true));

        CallSiteExtractor extractor = new CallSiteExtractor();
        CallSiteExtractor.ExtractionContext ctx = extractor.createContextWithSolver(
                tempDir, combined, "spring-test", "gen-1", "rev-1");

        List<CallSiteRecord> records = extractor.extractFromFile(ctx, callerFile);

        assertFalse(records.isEmpty());
        assertTrue(records.stream().anyMatch(r ->
                        r.kind() == CallKind.UNRESOLVED_CALL
                                && !r.resolved()
                                && "getDetails".equals(r.calleeName())),
                () -> "Expected unresolved call record for getDetails in " + records);
        assertTrue(records.stream().anyMatch(r ->
                        r.kind() == CallKind.UNRESOLVED_METHOD_REFERENCE
                                && !r.resolved()
                                && "getDetails".equals(r.calleeName())),
                () -> "Expected unresolved method reference record for getDetails in " + records);
        assertTrue(records.stream().anyMatch(r ->
                        r.kind() == CallKind.METHOD_CALL
                                && r.resolved()
                                && "healthyLocal".equals(r.calleeName())),
                () -> "Expected resolved local call record for healthyLocal in " + records);
    }

    private static TypeSolver linkageFailingSolver(String targetFqn, String missingBinaryName) {
        return new TypeSolver() {
            private TypeSolver parent;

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
                if (targetFqn.equals(name) || "JCacheSupport".equals(name)) {
                    throw new NoClassDefFoundError(missingBinaryName);
                }
                return SymbolReference.unsolved();
            }

            @Override
            public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveTypeInModule(
                    String qualifiedModuleName, String simpleTypeName) {
                return SymbolReference.unsolved();
            }
        };
    }
}
