package com.shravan.jcode_intelligence.parser;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.shravan.jcode_intelligence.model.ChunkType;
import com.shravan.jcode_intelligence.model.CodeChunk;
import com.shravan.jcode_intelligence.parser.spi.ChunkBudgetEstimator;
import com.shravan.jcode_intelligence.parser.spi.CodeFragmenter;
import com.shravan.jcode_intelligence.parser.spi.TypeSummaryBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Orchestrates hierarchical AST-aware chunk generation for Java source code.
 *
 * <h3>Chunk ID Scheme (Identity Version: v2)</h3>
 * <ul>
 *   <li><b>Type chunks (CLASS, INTERFACE, ENUM, RECORD)</b>:
 *       Format: {@code [package.][EnclosingClass$...$]ClassName::TYPE}.
 *       Deeply nested types include their complete outer enclosing ancestor chain.</li>
 *   <li><b>Callable chunks (METHOD, CONSTRUCTOR)</b>:
 *       Format: {@code parentChunkId::TYPE::name(paramType1,paramType2,...)}.
 *       Callable identities exclude modifiers (e.g. {@code synchronized}), throws clauses,
 *       and parameter names to maintain invariant chunk IDs across harmless signature edits.</li>
 *   <li><b>Field chunks</b>:
 *       Format: {@code parentChunkId::FIELD::fieldName}.</li>
 * </ul>
 *
 * <h3>Compatibility & Store Reindexing</h3>
 * <p>Transitioning across identity versions (v1/v2 to v3) changes chunk IDs and storage UUIDs for callables and nested types.
 * Dense stores require reindexing or a sweep of superseded documents lacking {@code identity_version="v3"};
 * sparse Lucene stores switch atomically on generation commit. See {@link com.shravan.jcode_intelligence.util.DocumentIdGenerator} for details.
 */
@Component
public class ChunkGenerator {

    private static final Logger log = LoggerFactory.getLogger(ChunkGenerator.class);

    private final MetadataExtractor extractor;
    private final TypeSummaryBuilder summaryBuilder;
    private final CodeFragmenter methodFragmenter;
    private final ChunkBudgetEstimator budgetEstimator;

    public ChunkGenerator(MetadataExtractor extractor,
                          TypeSummaryBuilder summaryBuilder,
                          CodeFragmenter methodFragmenter,
                          ChunkBudgetEstimator budgetEstimator) {
        this.extractor = extractor;
        this.summaryBuilder = summaryBuilder;
        this.methodFragmenter = methodFragmenter;
        this.budgetEstimator = budgetEstimator;
    }

    // ── Public API ────────────────────────────────────────────

    public List<CodeChunk> generateChunksForType(ClassOrInterfaceDeclaration declaration,
                                                  CompilationUnit cu) {

        return generateChunksForTypeDeclaration(declaration, cu, 0, null);
    }

    public List<CodeChunk> generateChunksForEnum(EnumDeclaration declaration,
                                                  CompilationUnit cu) {

        String summary = summaryBuilder.buildEnumSummary(declaration, cu);
        String chunkId = buildChunkId(declaration, cu, ChunkType.ENUM);

        CodeChunk typeChunk = buildTypeChunk(declaration, cu, ChunkType.ENUM, summary, chunkId, null, 0, null);

        List<CodeChunk> chunks = new ArrayList<>();
        chunks.add(typeChunk);

        generateFieldChunks(declaration, cu, chunkId, chunks);
        generateConstructorChunks(declaration, cu, chunkId, chunks);
        generateMethodChunks(declaration, cu, chunkId, chunks);
        generateNestedTypeChunks(declaration, cu, chunkId, 1, chunks);

        log.info("Generated {} chunk(s) for ENUM '{}'", chunks.size(), declaration.getNameAsString());
        return chunks;
    }

    public List<CodeChunk> generateChunksForRecord(RecordDeclaration declaration,
                                                    CompilationUnit cu) {

        String summary = summaryBuilder.buildRecordSummary(declaration, cu);
        String chunkId = buildChunkId(declaration, cu, ChunkType.RECORD);

        CodeChunk typeChunk = buildTypeChunk(declaration, cu, ChunkType.RECORD, summary, chunkId, null, 0, null);

        List<CodeChunk> chunks = new ArrayList<>();
        chunks.add(typeChunk);

        generateFieldChunks(declaration, cu, chunkId, chunks);
        generateConstructorChunks(declaration, cu, chunkId, chunks);
        generateMethodChunks(declaration, cu, chunkId, chunks);
        generateNestedTypeChunks(declaration, cu, chunkId, 1, chunks);

        log.info("Generated {} chunk(s) for RECORD '{}'", chunks.size(), declaration.getNameAsString());
        return chunks;
    }

    // ── Unified Recursive Type Decomposition ─────────────────

    private List<CodeChunk> generateChunksForTypeDeclaration(ClassOrInterfaceDeclaration declaration,
                                                             CompilationUnit cu,
                                                             int nestingDepth,
                                                             String parentChunkId) {

        ChunkType chunkType = declaration.isInterface() ? ChunkType.INTERFACE : ChunkType.CLASS;
        String summary = summaryBuilder.buildSummary(declaration, cu);
        String chunkId = buildChunkId(declaration, cu, chunkType);

        String outerClassName = (nestingDepth > 0 && declaration.getParentNode().isPresent())
                ? declaration.findAncestor(TypeDeclaration.class)
                        .map(TypeDeclaration::getNameAsString).orElse(null)
                : null;

        CodeChunk typeChunk = buildTypeChunk(declaration, cu, chunkType, summary, chunkId, parentChunkId, nestingDepth, outerClassName);

        List<CodeChunk> chunks = new ArrayList<>();
        chunks.add(typeChunk);

        generateFieldChunks(declaration, cu, chunkId, chunks);
        generateConstructorChunks(declaration, cu, chunkId, chunks);
        generateMethodChunks(declaration, cu, chunkId, chunks);
        generateNestedTypeChunks(declaration, cu, chunkId, nestingDepth + 1, chunks);

        log.info("Generated {} chunk(s) for {} '{}' (depth {})",
                chunks.size(), chunkType, declaration.getNameAsString(), nestingDepth);

        return chunks;
    }

    // ── Member Chunks (Consolidated on TypeDeclaration) ───────

    private void generateFieldChunks(TypeDeclaration<?> declaration,
                                     CompilationUnit cu,
                                     String parentChunkId,
                                     List<CodeChunk> chunks) {

        String header = buildCallableContextHeader(declaration, cu);
        for (FieldDeclaration field : declaration.getFields()) {
            CodeChunk chunk = new CodeChunk();
            chunk.setType(ChunkType.FIELD.name());
            extractor.populateCommonMetadata(chunk, field, cu);

            String fieldName = extractor.getFieldName(field);
            chunk.setId(buildMemberChunkId(parentChunkId, ChunkType.FIELD, fieldName));
            chunk.setParentChunkId(parentChunkId);

            List<String> allVarNames = extractor.getAllFieldNames(field);
            if (allVarNames.size() > 1) {
                Map<String, List<String>> rels = chunk.getRelationships() != null
                        ? new HashMap<>(chunk.getRelationships()) : new HashMap<>();
                rels.put("declaresVariables", allVarNames);
                chunk.setRelationships(rels);
            }

            String fullDecl = extractor.getFieldDeclaration(field);
            int origLength = fullDecl.length();
            int maxFieldBudget = budgetEstimator.getMaxFieldBudget();
            String combinedText = header + fullDecl;

            // If a single field declaration (e.g. giant generated array) exceeds budget, summarize it safely
            if (combinedText.length() > maxFieldBudget) {
                log.info("Field '{}' in '{}' exceeds budget ({} chars > {}), generating summarized field chunk",
                        fieldName, declaration.getNameAsString(), combinedText.length(), maxFieldBudget);

                String summarizedDecl = buildSummarizedFieldDeclaration(field, fullDecl, maxFieldBudget);
                chunk.setContent(header + summarizedDecl);
                chunk.setSummarized(true);
            } else {
                chunk.setContent(combinedText);
                chunk.setSummarized(false);
            }

            chunk.setOriginalElementLength(origLength);
            chunk.setFragmented(false);

            chunks.add(chunk);
        }
    }

    private String buildSummarizedFieldDeclaration(FieldDeclaration field, String fullDecl, int maxBudget) {
        StringBuilder sb = new StringBuilder();
        field.getAnnotations().forEach(a -> sb.append(a.toString().trim()).append("\n"));
        field.getModifiers().forEach(m -> sb.append(m.getKeyword().asString()).append(" "));
        sb.append(field.getElementType().asString()).append(" ");
        sb.append(field.getVariables().stream().map(VariableDeclarator::getNameAsString).reduce((a, b) -> a + ", " + b).orElse(""));
        sb.append(" = ");

        // Show first 200 chars of initializer then summarize
        if (fullDecl.length() > 200) {
            sb.append(fullDecl.substring(0, 200).replace("\n", " "));
            sb.append(String.format(" ... /* %d characters of oversized field initializer omitted */;", fullDecl.length() - 200));
        } else {
            sb.append("/* ... oversized field initializer omitted */;");
        }
        return sb.toString();
    }

    private void generateConstructorChunks(TypeDeclaration<?> declaration,
                                            CompilationUnit cu,
                                            String parentChunkId,
                                            List<CodeChunk> chunks) {

        String header = buildCallableContextHeader(declaration, cu);
        for (ConstructorDeclaration constructor : declaration.getConstructors()) {
            String bodyText = constructor.toString();
            int origLength = bodyText.length();
            String combinedText = header + bodyText;

            if (budgetEstimator.exceedsMethodBudget(combinedText)) {
                log.info("Constructor '{}' exceeds budget ({} units), fragmenting", constructor.getNameAsString(), combinedText.length());
                chunks.addAll(methodFragmenter.fragment(constructor, cu, parentChunkId));
            } else {
                CodeChunk chunk = new CodeChunk();
                chunk.setType(ChunkType.CONSTRUCTOR.name());
                extractor.populateCommonMetadata(chunk, constructor, cu);

                String identityKey = extractor.getConstructorIdentityKey(constructor);
                String memberKey = (identityKey != null && !identityKey.isBlank()) ? identityKey : constructor.getNameAsString();
                chunk.setId(buildMemberChunkId(parentChunkId, ChunkType.CONSTRUCTOR, memberKey));
                chunk.setParentChunkId(parentChunkId);
                chunk.setContent(combinedText);
                chunk.setOriginalElementLength(origLength);
                chunk.setSummarized(false);
                chunk.setFragmented(false);

                chunks.add(chunk);
            }
        }

        if (declaration instanceof RecordDeclaration recordDecl) {
            for (CompactConstructorDeclaration compactCtor : recordDecl.getCompactConstructors()) {
                String bodyText = compactCtor.toString();
                int origLength = bodyText.length();

                CodeChunk chunk = new CodeChunk();
                chunk.setType(ChunkType.CONSTRUCTOR.name());
                extractor.populateCommonMetadata(chunk, compactCtor, cu);

                String identityKey = extractor.getCompactConstructorIdentityKey(compactCtor);
                String memberKey = (identityKey != null && !identityKey.isBlank()) ? identityKey : compactCtor.getNameAsString();
                chunk.setId(buildMemberChunkId(parentChunkId, ChunkType.CONSTRUCTOR, memberKey));
                chunk.setParentChunkId(parentChunkId);
                chunk.setContent(header + bodyText);
                chunk.setOriginalElementLength(origLength);
                chunk.setSummarized(false);
                chunk.setFragmented(false);

                chunks.add(chunk);
            }
        }
    }

    private void generateMethodChunks(TypeDeclaration<?> declaration,
                                       CompilationUnit cu,
                                       String parentChunkId,
                                       List<CodeChunk> chunks) {

        String header = buildCallableContextHeader(declaration, cu);
        for (MethodDeclaration method : declaration.getMethods()) {
            String bodyText = method.toString();
            int origLength = bodyText.length();
            String combinedText = header + bodyText;

            if (budgetEstimator.exceedsMethodBudget(combinedText)) {
                log.info("Method '{}' exceeds budget ({} units), fragmenting", method.getNameAsString(), combinedText.length());
                chunks.addAll(methodFragmenter.fragment(method, cu, parentChunkId));
            } else {
                CodeChunk chunk = new CodeChunk();
                chunk.setType(ChunkType.METHOD.name());
                extractor.populateCommonMetadata(chunk, method, cu);

                String identityKey = extractor.getMethodIdentityKey(method);
                String memberKey = (identityKey != null && !identityKey.isBlank()) ? identityKey : method.getNameAsString();
                chunk.setId(buildMemberChunkId(parentChunkId, ChunkType.METHOD, memberKey));
                chunk.setParentChunkId(parentChunkId);
                chunk.setContent(combinedText);
                chunk.setOriginalElementLength(origLength);
                chunk.setSummarized(false);
                chunk.setFragmented(false);

                chunks.add(chunk);
            }
        }
    }

    private void generateNestedTypeChunks(TypeDeclaration<?> declaration,
                                           CompilationUnit cu,
                                           String parentChunkId,
                                           int nestingDepth,
                                           List<CodeChunk> chunks) {

        for (BodyDeclaration<?> member : declaration.getMembers()) {
            if (member instanceof ClassOrInterfaceDeclaration innerClass) {
                chunks.addAll(generateChunksForTypeDeclaration(innerClass, cu, nestingDepth, parentChunkId));
            } else if (member instanceof EnumDeclaration innerEnum) {
                String enumSummary = summaryBuilder.buildEnumSummary(innerEnum, cu);
                String enumChunkId = buildChunkId(innerEnum, cu, ChunkType.ENUM);

                CodeChunk enumChunk = buildTypeChunk(innerEnum, cu, ChunkType.ENUM, enumSummary, enumChunkId, parentChunkId, nestingDepth, declaration.getNameAsString());
                chunks.add(enumChunk);

                generateFieldChunks(innerEnum, cu, enumChunkId, chunks);
                generateConstructorChunks(innerEnum, cu, enumChunkId, chunks);
                generateMethodChunks(innerEnum, cu, enumChunkId, chunks);
                generateNestedTypeChunks(innerEnum, cu, enumChunkId, nestingDepth + 1, chunks);
            } else if (member instanceof RecordDeclaration innerRecord) {
                String recordSummary = summaryBuilder.buildRecordSummary(innerRecord, cu);
                String recordChunkId = buildChunkId(innerRecord, cu, ChunkType.RECORD);

                CodeChunk recordChunk = buildTypeChunk(innerRecord, cu, ChunkType.RECORD, recordSummary, recordChunkId, parentChunkId, nestingDepth, declaration.getNameAsString());
                chunks.add(recordChunk);

                generateFieldChunks(innerRecord, cu, recordChunkId, chunks);
                generateConstructorChunks(innerRecord, cu, recordChunkId, chunks);
                generateMethodChunks(innerRecord, cu, recordChunkId, chunks);
                generateNestedTypeChunks(innerRecord, cu, recordChunkId, nestingDepth + 1, chunks);
            }
        }
    }

    private String buildCallableContextHeader(TypeDeclaration<?> declaration, CompilationUnit cu) {
        StringBuilder sb = new StringBuilder();
        String pkg = extractor.getPackageName(cu);
        if (!pkg.isBlank()) {
            sb.append("// Package: ").append(pkg).append("\n");
        }
        sb.append("// Enclosing: ").append(declaration.getNameAsString());
        if (declaration instanceof ClassOrInterfaceDeclaration cid) {
            String superClass = extractor.getSuperClass(cid);
            if (!superClass.isBlank()) {
                sb.append(" extends ").append(superClass);
            }
            List<String> ifaces = extractor.getImplementedInterfaces(cid);
            if (!ifaces.isEmpty()) {
                sb.append(" implements ").append(String.join(", ", ifaces));
            }
        } else if (declaration instanceof RecordDeclaration rec) {
            if (!rec.getImplementedTypes().isEmpty()) {
                sb.append(" implements ").append(rec.getImplementedTypes().stream()
                        .map(com.github.javaparser.ast.type.ClassOrInterfaceType::getNameAsString)
                        .reduce((a, b) -> a + ", " + b).orElse(""));
            }
        }
        sb.append("\n");

        String classJavadoc = extractor.getJavadoc(declaration);
        if (classJavadoc != null && !classJavadoc.isBlank()) {
            String purpose = extractor.extractClassPurpose(classJavadoc);
            if (!purpose.isBlank()) {
                sb.append("// Class Purpose: ").append(purpose).append("\n");
            }
        }
        return sb.toString();
    }

    // ── Type Chunk Builder & Relationship Populator ───────────

    private CodeChunk buildTypeChunk(TypeDeclaration<?> declaration,
                                     CompilationUnit cu,
                                     ChunkType chunkType,
                                     String summaryContent,
                                     String chunkId,
                                     String parentChunkId,
                                     int nestingDepth,
                                     String outerClassName) {

        CodeChunk chunk = new CodeChunk();
        chunk.setType(chunkType.name());
        chunk.setId(chunkId);
        chunk.setParentChunkId(parentChunkId);
        chunk.setNestingDepth(nestingDepth);
        chunk.setOuterClassName(outerClassName);
        chunk.setContent(summaryContent);
        chunk.setOriginalElementLength(declaration.toString().length());
        chunk.setSummarized(true);
        chunk.setFragmented(false);

        extractor.populateCommonMetadata(chunk, declaration, cu);

        Map<String, List<String>> rels = new HashMap<>();
        String pkg = extractor.getPackageName(cu);
        if (!pkg.isBlank()) {
            rels.put("belongsTo", List.of(pkg));
        }

        if (declaration instanceof ClassOrInterfaceDeclaration classDecl) {
            String superClass = extractor.getSuperClass(classDecl);
            if (!superClass.isBlank()) {
                chunk.setSuperClass(superClass);
                rels.put("extends", List.of(superClass));
            }
            List<String> interfaces = extractor.getImplementedInterfaces(classDecl);
            if (!interfaces.isEmpty()) {
                chunk.setInterfaces(interfaces);
                rels.put("implements", interfaces);
            }
        }

        chunk.setRelationships(rels);
        return chunk;
    }

    // ── ID Generation ─────────────────────────────────────────

    private String buildChunkId(TypeDeclaration<?> declaration, CompilationUnit cu, ChunkType chunkType) {
        String packageName = extractor.getPackageName(cu);
        String className = declaration.getNameAsString();

        List<String> enclosingTypeNames = new ArrayList<>();
        Node current = declaration.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof TypeDeclaration<?> parentType) {
                enclosingTypeNames.add(0, parentType.getNameAsString());
            }
            current = current.getParentNode().orElse(null);
        }

        String fullOwner;
        if (!enclosingTypeNames.isEmpty()) {
            String outerChain = String.join(".", enclosingTypeNames);
            fullOwner = packageName.isBlank() ? outerChain + "." + className : packageName + "." + outerChain + "." + className;
        } else {
            fullOwner = packageName.isBlank() ? className : packageName + "." + className;
        }

        return fullOwner + "::" + chunkType.name();
    }

    private String buildMemberChunkId(String parentChunkId, ChunkType chunkType, String elementName) {
        return parentChunkId + "::" + chunkType.name() + "::" + elementName;
    }
}