package com.shravan.jcode_intelligence.parser;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.shravan.jcode_intelligence.config.ChunkingConfig;
import com.shravan.jcode_intelligence.config.EmbeddingBudgetConfig;
import com.shravan.jcode_intelligence.config.JavaParserConfig;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MethodFragmenterTest {

    private final JavaParser javaParser = new JavaParserConfig().javaParser();
    private final MetadataExtractor extractor = new MetadataExtractor();

    @Test
    void includesSignatureAndVariableContextInBudget() {
        int fragmentLimit = 450;
        ChunkingConfig chunkingConfig = new ChunkingConfig() {
            @Override
            public int getMaxMethodChars() {
                return 300;
            }

            @Override
            public int getMaxFragmentChars() {
                return fragmentLimit;
            }

            @Override
            public int getMaxDocumentChars() {
                return 2000;
            }
        };
        EmbeddingBudgetConfig budgetConfig = new EmbeddingBudgetConfig(1024, 64);
        ChunkBudgetEstimator estimator = new CharBasedBudgetEstimator(chunkingConfig, budgetConfig);
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, estimator);

        String code = """
                package com.example.service;

                public class AccountLedgerProcessor {
                    public void processTransactionLedgerWithLongSignature(String accountId, String currencyCode, long amountMinorUnits) {
                        String accountKey = "ACCT:" + accountId + ":" + currencyCode;
                        long normalizedAmount = amountMinorUnits * 100L;
                        System.out.println("Step 1 processing ledger entry for " + accountKey);
                        System.out.println("Step 2 verifying balance checksum " + normalizedAmount);
                        System.out.println("Step 3 committing audit trail for " + accountKey);
                        System.out.println("Step 4 notifying downstream settlement bus " + normalizedAmount);
                    }
                }
                """;

        CompilationUnit cu = javaParser.parse(code).getResult().orElseThrow();
        MethodDeclaration method = cu.findFirst(MethodDeclaration.class).orElseThrow();

        List<CodeChunk> fragments = fragmenter.fragment(method, cu, "com.example.service.AccountLedgerProcessor::CLASS");
        assertTrue(fragments.size() >= 2, "Method must split into multiple fragments under 450-char limit");

        for (CodeChunk frag : fragments) {
            assertTrue(frag.getContent().length() <= fragmentLimit,
                    "Formatted fragment (including header, signature, and preamble) exceeded "
                            + fragmentLimit + " chars: actual=" + frag.getContent().length()
                            + "\n" + frag.getContent());
        }
    }

    @Test
    void giantSingleStatementPreservesAllSourceContent() {
        assertGiantStatementPreserved(false);
    }

    @Test
    void giantSingleStatementPreservesSupplementaryCharacters() {
        assertGiantStatementPreserved(true);
    }

    private void assertGiantStatementPreserved(boolean supplementary) {
        int fragmentLimit = 450;
        ChunkingConfig chunkingConfig = new ChunkingConfig() {
            @Override
            public int getMaxMethodChars() {
                return 300;
            }

            @Override
            public int getMaxFragmentChars() {
                return fragmentLimit;
            }

            @Override
            public int getMaxDocumentChars() {
                return 2000;
            }
        };
        EmbeddingBudgetConfig budgetConfig = new EmbeddingBudgetConfig(1024, 64);
        StringBuilder payload = new StringBuilder();
        for (int i = 0; i < 120; i++) {
            payload.append("SEG").append(String.format("%03d", i));
            if (supplementary) {
                payload.append("😀");
            }
        }
        String tailMarker = "FINAL_TAIL_TOKEN_XYZ";
        String fullPayload = payload + tailMarker;

        String code = """
                package com.example.generated;

                public class LookupGenerator {
                    public String buildTable() {
                        String table = "%s";
                        return table;
                    }
                }
                """.formatted(fullPayload);

        CompilationUnit cu = javaParser.parse(code).getResult().orElseThrow();
        MethodDeclaration method = cu.findFirst(MethodDeclaration.class).orElseThrow();

        ChunkBudgetEstimator estimator = new CharBasedBudgetEstimator(chunkingConfig, budgetConfig);
        if (supplementary) {
            String statement = method.getBody().orElseThrow().getStatement(0).getTokenRange().orElseThrow().toString();
            String prefix = "// Fragment 0 of method\n// Enclosing type: "
                    + extractor.getPackageName(cu) + "." + extractor.getEnclosingClassName(method)
                    + "\n" + extractor.getMethodSignature(method) + " {\n";
            String continuation = "\n// ... [sub-fragment line continued in part 2]";
            // A length-based token estimator makes the unadjusted endpoint land
            // exactly between the first emoji's two UTF-16 code units.
            int tokenLimit = prefix.length() + statement.indexOf("😀") + 1 + continuation.length() + 2;
            estimator = new CharBasedBudgetEstimator(chunkingConfig, budgetConfig) {
                @Override
                public int getMaxFragmentTokens() {
                    return tokenLimit;
                }

                @Override
                public int estimateTokens(String content) {
                    return content.length();
                }
            };
        }
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, estimator);

        List<CodeChunk> fragments = fragmenter.fragment(method, cu, "com.example.generated.LookupGenerator::CLASS");
        assertTrue(fragments.size() >= 3, "Giant single-line statement must split cleanly across fragments");

        if (supplementary) {
            assertTrue(fragments.get(0).getContent().contains("SEG000\n// ... [sub-fragment line continued"));
        }
        StringBuilder reconstructedBody = new StringBuilder();
        for (CodeChunk frag : fragments) {
            assertTrue(frag.getContent().length() <= fragmentLimit,
                    "Each giant statement sub-fragment must stay within " + fragmentLimit
                            + " chars, got " + frag.getContent().length());
            String content = frag.getContent();
            assertTrue(java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(content));
            int sigEnd = content.indexOf("buildTable() {\n");
            assertTrue(sigEnd >= 0);
            String bodyPart = content.substring(sigEnd + "buildTable() {\n".length());
            int contIdx = bodyPart.indexOf("\n// ... [sub-fragment line continued");
            if (contIdx >= 0) {
                bodyPart = bodyPart.substring(0, contIdx);
            } else if (bodyPart.endsWith("}\n")) {
                bodyPart = bodyPart.substring(0, bodyPart.length() - "}\n".length());
            }
            reconstructedBody.append(bodyPart);
        }

        String joined = reconstructedBody.toString().replace("\n", "");
        assertTrue(joined.contains(fullPayload),
                "Full single-statement source payload including tail marker must be reconstructed losslessly");
        assertTrue(joined.contains("return table;"),
                "Trailing statement after giant single-line literal must be preserved");
    }

    @Test
    void tightBudgetWithNoBodyRoomTerminatesBoundedlyWithoutPerCharExplosion() {
        int maxFragmentChars = 90;
        int maxDocChars = 150;
        ChunkingConfig chunkingConfig = new ChunkingConfig() {
            @Override
            public int getMaxMethodChars() {
                return 80;
            }

            @Override
            public int getMaxFragmentChars() {
                return maxFragmentChars;
            }

            @Override
            public int getMaxDocumentChars() {
                return maxDocChars;
            }
        };
        EmbeddingBudgetConfig budgetConfig = new EmbeddingBudgetConfig(150, 20);
        ChunkBudgetEstimator estimator = new CharBasedBudgetEstimator(chunkingConfig, budgetConfig) {
            @Override
            public int estimateTokens(String content) {
                return content == null ? 0 : content.length();
            }
        };
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, estimator);

        String longPayload = "Z".repeat(300);
        String code = """
                package com.example.tight.enterprise.domain;

                public class TightOverheadProcessorService {
                    public void processWithVeryLongMethodNameAndParameters(String firstLongParameterName, String secondLongParameterName) {
                        String seedVar = "seed";
                        System.out.println(seedVar + "%s");
                    }
                }
                """.formatted(longPayload);

        CompilationUnit cu = javaParser.parse(code).getResult().orElseThrow();
        MethodDeclaration method = cu.findFirst(MethodDeclaration.class).orElseThrow();

        List<CodeChunk> fragments = fragmenter.fragment(method, cu, "com.example.tight.enterprise.domain.TightOverheadProcessorService::CLASS");
        // Document intentional fragment-budget exception: framing overhead alone exceeds maxFragmentChars,
        // triggering the bounded fallback step instead of enforcing per-fragment size <= maxFragmentChars.
        String firstBodyStripped = fragments.get(0).getContent().replace("String seedVar = \"seed\";\n", "");
        assertTrue(firstBodyStripped.length() > maxFragmentChars,
                "Fixture precondition: fragment framing overhead alone must exceed maxFragmentChars");

        // Without explicit no-fit guard, a 300-char line would explode to ~300 per-character fragments
        assertTrue(fragments.size() <= 10,
                "Expected bounded fragment count when overhead leaves 0 body budget, got: " + fragments.size());

        String combined = fragments.stream()
                .map(CodeChunk::getContent)
                .reduce("", String::concat);
        int zCount = 0;
        for (int i = 0; i < combined.length(); i++) {
            if (combined.charAt(i) == 'Z') {
                zCount++;
            }
        }
        assertEquals(300, zCount, "100% of body payload must still be preserved across bounded fragments");
    }

    @Test
    void whenOverheadFitsSingleLineSubFragmentationEnforcesPerFragmentBounds() {
        int maxFragmentChars = 220;
        int maxDocChars = 260;
        ChunkingConfig chunkingConfig = new ChunkingConfig() {
            @Override
            public int getMaxMethodChars() {
                return 100;
            }

            @Override
            public int getMaxFragmentChars() {
                return maxFragmentChars;
            }

            @Override
            public int getMaxDocumentChars() {
                return maxDocChars;
            }
        };
        EmbeddingBudgetConfig budgetConfig = new EmbeddingBudgetConfig(260, 20);
        ChunkBudgetEstimator estimator = new CharBasedBudgetEstimator(chunkingConfig, budgetConfig) {
            @Override
            public int estimateTokens(String content) {
                return content == null ? 0 : content.length();
            }
        };
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, estimator);

        String longPayload = "Q".repeat(260);
        String code = """
                package a;

                public class C {
                    public void m() {
                        System.out.println("%s");
                    }
                }
                """.formatted(longPayload);

        CompilationUnit cu = javaParser.parse(code).getResult().orElseThrow();
        MethodDeclaration method = cu.findFirst(MethodDeclaration.class).orElseThrow();

        List<CodeChunk> fragments = fragmenter.fragment(method, cu, "a.C::CLASS");
        assertTrue(fragments.size() > 1, "Expected oversized line to be split into multiple sub-fragments");
        for (CodeChunk fragment : fragments) {
            assertTrue(fragment.getContent().length() <= maxFragmentChars,
                    "Every sub-fragment must stay within maxFragmentChars when overhead fits, got: "
                            + fragment.getContent().length());
            assertTrue(estimator.estimateTokens(fragment.getContent()) <= estimator.getMaxFragmentTokens(),
                    "Every sub-fragment must stay within maxFragmentTokens when overhead fits");
        }

        String combined = fragments.stream()
                .map(CodeChunk::getContent)
                .reduce("", String::concat);
        int qCount = 0;
        for (int i = 0; i < combined.length(); i++) {
            if (combined.charAt(i) == 'Q') {
                qCount++;
            }
        }
        assertEquals(260, qCount, "100% of body payload must be preserved across sub-fragments");
    }

    @Test
    void reevaluatesStatementAfterNormalFlushAgainstRefreshedPreamble() {
        int maxFragmentChars = 260;
        int maxDocChars = 350;
        ChunkingConfig chunkingConfig = new ChunkingConfig() {
            @Override
            public int getMaxMethodChars() {
                return 80;
            }

            @Override
            public int getMaxFragmentChars() {
                return maxFragmentChars;
            }

            @Override
            public int getMaxDocumentChars() {
                return maxDocChars;
            }
        };
        EmbeddingBudgetConfig budgetConfig = new EmbeddingBudgetConfig(350, 20);
        ChunkBudgetEstimator estimator = new CharBasedBudgetEstimator(chunkingConfig, budgetConfig) {
            @Override
            public int estimateTokens(String content) {
                return content == null ? 0 : content.length();
            }
        };
        MethodFragmenter fragmenter = new MethodFragmenter(extractor, estimator);

        // Frag 0 (~139 chars with seed) + stmt1 (~130 chars) > maxFragmentChars (260), so stmt1 triggers a normal flush.
        // Alone with empty preamble, stmt1 (~194 chars) fits in 260, so only AFTER flush does the refreshed
        // preamble (+123 chars) push stmt1 (~317 chars) over maxFragmentChars while leaving room for sub-fragment slices.
        String payload = "X".repeat(115);
        String code = """
                package a;

                public class C {
                    public void m() {
                        String seed = "preamble_padding_1234567890123456789012345678901234567890";
                        runStep("%s");
                    }
                }
                """.formatted(payload);

        CompilationUnit cu = javaParser.parse(code).getResult().orElseThrow();
        MethodDeclaration method = cu.findFirst(MethodDeclaration.class).orElseThrow();

        List<CodeChunk> fragments = fragmenter.fragment(method, cu, "a.C::CLASS");
        assertTrue(fragments.size() >= 3,
                "Expected post-flush statement to be re-checked with refreshed preamble and sub-fragmented, got: "
                        + fragments.size());
        for (CodeChunk fragment : fragments) {
            assertTrue(fragment.getContent().length() <= maxFragmentChars,
                    "Fragment " + fragment.getFragmentIndex() + " exceeded maxFragmentChars ("
                            + fragment.getContent().length() + " > " + maxFragmentChars + "):\n"
                            + fragment.getContent());
        }
        String combined = fragments.stream().map(CodeChunk::getContent).reduce("", String::concat);
        int xCount = 0;
        for (int i = 0; i < combined.length(); i++) {
            if (combined.charAt(i) == 'X') {
                xCount++;
            }
        }
        assertEquals(115, xCount, "Post-flush statement payload must be preserved completely");
    }
}
