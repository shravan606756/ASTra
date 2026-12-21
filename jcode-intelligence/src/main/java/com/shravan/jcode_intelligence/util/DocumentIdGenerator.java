package com.shravan.jcode_intelligence.util;

import com.shravan.jcode_intelligence.model.CodeChunk;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Utility for generating deterministic document identifiers.
 *
 * <p>Produces an RFC-4122 type 3 deterministic UUID string from repository coordinates
 * and chunk identity. Identical coordinates produce the same UUID across re-indexing runs,
 * streaming passes, vector storage, and Lucene sparse index documents.
 */
public final class DocumentIdGenerator {

    /**
     * Current storage identity scheme version.
     *
     * <p><b>Identity Scheme Version History:</b>
     * <ul>
     *   <li><b>v1</b>: Legacy scheme using heuristic path prefix stripping (which stripped legitimate
     *       repo folders like {@code temp/}, {@code tmp/}, {@code repo-*}) and unnormalized callable
     *       signatures in chunk IDs and seeds (which included volatile modifiers, throws clauses,
     *       and parameter names).</li>
     *   <li><b>v2</b>: Relativized source paths against known checkout roots and introduced
     *       callable {@code identityKey} metadata ({@code name(paramType1,paramType2,...)}), while
     *       keeping unprefixed seed strings.</li>
     *   <li><b>v3 (current)</b>: Incorporates AST-erased callable parameter types, omits volatile
     *       line ranges whenever a chunk ID is present, and prefixes disambiguated UUID seeds with
     *       {@code v3:} so {@code v3} UUIDs remain distinct from legacy {@code v1}/{@code v2} rows.</li>
     * </ul>
     *
     * <p><b>Compatibility, Deduplication, and Store Migration:</b>
     * <ul>
     *   <li><b>Dense Store (pgvector / {@code vector_store} table)</b>:
     *       Documents are keyed by deterministic UUID. Because v3 prefixes disambiguated seeds with
     *       {@code v3:} and omits line ranges when {@code chunkId} is present, re-indexing an existing
     *       repository without cleaning up previous v1/v2 records will leave those superseded rows orphaned
     *       (they will not be deduplicated in-place because their UUIDs differ).
     *       <br><b>Migration / Reindex steps:</b>
     *       <ol>
     *         <li>Run a full repository reindex via {@code POST /api/v1/index} or CLI {@code astra index}.
     *             In streaming indexing, {@code StreamingIndexingService} removes stale dense vectors
     *             upon publish completion.</li>
     *         <li>Verify and sweep any remaining superseded rows directly after a successful reindex:
     *             {@code DELETE FROM vector_store WHERE metadata->>'repositoryId' = :repoId AND (metadata->>'identity_version' IS NULL OR metadata->>'identity_version' != 'v3');}</li>
     *       </ol>
     *   </li>
     *   <li><b>Sparse Store (Apache Lucene)</b>:
     *       Lucene indexes are managed by {@code LuceneGenerationStore} in generation-isolated directories
     *       ({@code gen_<timestamp>_<uuid>}). Re-indexing stages a new isolated v3 generation and atomically
     *       promotes it to {@code current}. Old generations are superseded and unreferenced without leaving
     *       orphaned documents in sparse search.</li>
     * </ul>
     */
    public static final String IDENTITY_VERSION = "v3";
    public static final String METADATA_IDENTITY_VERSION = "identity_version";

    private static final java.util.regex.Pattern KNOWN_CHECKOUT_ROOT_PATTERN = java.util.regex.Pattern.compile(
            "(?i)^(?:(?:[a-zA-Z]:)?/(?:Users/[^/]+/AppData/Local/Temp|tmp|temp|var/tmp|(?:private/)?(?:tmp|var/folders/[^/]+/[^/]+/t))|AppData/Local/Temp)/(?:astra-repo-[^/]+|checkout-[^/]+|junit-?[a-zA-Z0-9_-]+)/(.*)$"
    );
    private static final java.util.regex.Pattern TARGET_CHECKOUT_PATTERN = java.util.regex.Pattern.compile(
            "(?i)^(?:.*?[/\\\\])?target/checkout/(.*)$"
    );

    private DocumentIdGenerator() {}

    /**
     * Normalizes a file path for deterministic seed construction, replacing backslashes with
     * forward slashes, stripping known temporary checkout root prefixes, and removing leading slashes.
     *
     * @param path file path
     * @return normalized path, or empty string if null/blank
     */
    public static String normalizeFilePath(String path) {
        return normalizeFilePath(path, null);
    }

    /**
     * Normalizes a file path against an optional known repository checkout root, relativizing if the file
     * resides within the checkout root, or stripping anchored absolute temporary checkout root prefixes.
     *
     * @param path         file path
     * @param checkoutRoot known repository checkout root (optional, nullable)
     * @return normalized repository-relative path, or empty string if null/blank
     */
    public static String normalizeFilePath(String path, java.nio.file.Path checkoutRoot) {
        if (path == null || path.isBlank()) {
            return "";
        }
        String normalized = path.replace('\\', '/').trim();
        if (checkoutRoot != null) {
            String rawRoot = checkoutRoot.toString().replace('\\', '/').trim();
            String slashRoot = normalizeAbsolutePathSpelling(rawRoot);
            String normInput = normalizeAbsolutePathSpelling(normalized);
            if (!slashRoot.isEmpty()
                    && isAbsolutePathSpelling(slashRoot)
                    && isAbsolutePathSpelling(normInput)
                    && startsWithRootIgnoreWindowsDriveCase(normInput, slashRoot)) {
                if (normInput.length() == slashRoot.length()) {
                    return "";
                }
                if (slashRoot.endsWith("/")) {
                    // Drive root like "C:/" or POSIX "/"
                    String rel = normInput.substring(slashRoot.length());
                    return stripLeadingSlashes(normalizeDotSegments(rel));
                }
                if (normInput.charAt(slashRoot.length()) == '/') {
                    String rel = normInput.substring(slashRoot.length() + 1);
                    return stripLeadingSlashes(normalizeDotSegments(rel));
                }
            }
            try {
                java.nio.file.Path cp = java.nio.file.Path.of(normalized);
                java.nio.file.Path root = checkoutRoot.toAbsolutePath().normalize();
                java.nio.file.Path abs = cp.isAbsolute() ? cp.normalize() : root.resolve(cp).normalize();
                if (abs.startsWith(root)) {
                    String relStr = abs.equals(root) ? "" : root.relativize(abs).toString().replace('\\', '/').trim();
                    return stripLeadingSlashes(relStr);
                }
            } catch (Exception ignored) {
            }
        }
        java.util.regex.Matcher m = KNOWN_CHECKOUT_ROOT_PATTERN.matcher(normalized);
        if (m.matches() && m.group(1) != null && !m.group(1).isBlank()) {
            normalized = m.group(1);
        } else {
            java.util.regex.Matcher tm = TARGET_CHECKOUT_PATTERN.matcher(normalized);
            if (tm.matches() && tm.group(1) != null && !tm.group(1).isBlank()) {
                normalized = tm.group(1);
            }
        }
        if (normalized.length() >= 3 && Character.isLetter(normalized.charAt(0)) && normalized.charAt(1) == ':' && normalized.charAt(2) == '/') {
            normalized = normalized.substring(3);
        }
        return stripLeadingSlashes(normalized);
    }

    private static String normalizeAbsolutePathSpelling(String slashPath) {
        if (slashPath == null || slashPath.isEmpty()) {
            return "";
        }
        if (slashPath.length() >= 3
                && Character.isLetter(slashPath.charAt(0))
                && slashPath.charAt(1) == ':'
                && slashPath.charAt(2) == '/') {
            String prefix = slashPath.substring(0, 3);
            String rest = normalizeDotSegments(slashPath.substring(3));
            return rest.isEmpty() ? prefix : prefix + rest;
        }
        if (slashPath.startsWith("/")) {
            String rest = normalizeDotSegments(slashPath.substring(1));
            return rest.isEmpty() ? "/" : "/" + rest;
        }
        return slashPath;
    }

    private static boolean isAbsolutePathSpelling(String slashPath) {
        if (slashPath == null || slashPath.isEmpty()) {
            return false;
        }
        if (slashPath.startsWith("/")) {
            return true;
        }
        return slashPath.length() >= 3
                && Character.isLetter(slashPath.charAt(0))
                && slashPath.charAt(1) == ':'
                && slashPath.charAt(2) == '/';
    }

    private static boolean startsWithRootIgnoreWindowsDriveCase(String normalizedPath, String slashRoot) {
        if (normalizedPath.startsWith(slashRoot)) {
            return true;
        }
        if (slashRoot.length() >= 3
                && Character.isLetter(slashRoot.charAt(0))
                && slashRoot.charAt(1) == ':'
                && normalizedPath.length() >= slashRoot.length()
                && Character.toLowerCase(normalizedPath.charAt(0)) == Character.toLowerCase(slashRoot.charAt(0))
                && normalizedPath.charAt(1) == ':') {
            return normalizedPath.regionMatches(2, slashRoot, 2, slashRoot.length() - 2);
        }
        return false;
    }

    private static String normalizeDotSegments(String relPath) {
        if (relPath == null || relPath.isEmpty()) {
            return "";
        }
        String[] parts = relPath.split("/");
        java.util.List<String> resolved = new java.util.ArrayList<>(parts.length);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (!resolved.isEmpty() && !"..".equals(resolved.get(resolved.size() - 1))) {
                    resolved.remove(resolved.size() - 1);
                } else {
                    resolved.add("..");
                }
            } else {
                resolved.add(part);
            }
        }
        return String.join("/", resolved);
    }

    private static String stripLeadingSlashes(String value) {
        String s = value;
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return s;
    }

    /**
     * Generates a unique, deterministic RFC-4122 type 3 UUID from chunk coordinates, disambiguating
     * overloaded methods, same-named classes in different files, and method fragments.
     *
     * @param repositoryId   repository identifier (nullable, defaults to "default")
     * @param filePath       source file path (nullable)
     * @param chunkId         stable chunk identifier (nullable)
     * @param signature      method/type signature (nullable)
     * @param startLine      element start line number
     * @param endLine        element end line number
     * @param fragmentIndex  fragment sequence index for fragmented methods (nullable)
     * @param content        fallback content when other disambiguating coordinates are absent
     * @return deterministic UUID string
     */
    public static String generateDeterministicId(
            String repositoryId,
            String filePath,
            String chunkId,
            String signature,
            int startLine,
            int endLine,
            Integer fragmentIndex,
            String content) {
        String repo = (repositoryId != null && !repositoryId.isBlank()) ? repositoryId.trim() : "default";
        String normPath = normalizeFilePath(filePath);
        String safeChunkId = (chunkId != null && !chunkId.isBlank()) ? chunkId.trim() : "";
        String safeSig = (signature != null && !signature.isBlank()) ? extractIdentityKeyFromSignature(signature.trim()) : "";
        String lineRange = (startLine > 0 || endLine > 0) ? (startLine + "-" + endLine) : "";
        String frag = (fragmentIndex != null) ? String.valueOf(fragmentIndex) : "";

        // Backward compatibility: if no disambiguating fields are provided, preserve simple seed
        if (normPath.isEmpty() && safeSig.isEmpty() && lineRange.isEmpty() && frag.isEmpty()) {
            return generateDeterministicId(repo, safeChunkId, content);
        }

        StringBuilder seed = new StringBuilder(IDENTITY_VERSION).append(':').append(repo);
        if (!normPath.isEmpty()) {
            seed.append(':').append(normPath);
        }
        if (!safeChunkId.isEmpty()) {
            seed.append(':').append(safeChunkId);
        }
        if (!safeSig.isEmpty()) {
            seed.append(':').append(safeSig);
        } else if (safeChunkId.isEmpty() && !lineRange.isEmpty()) {
            seed.append(':').append(lineRange);
        }
        if (!frag.isEmpty()) {
            seed.append(":frag").append(frag);
        }

        return UUID.nameUUIDFromBytes(seed.toString().getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * Generates a deterministic UUID directly from a {@link CodeChunk}.
     *
     * @param chunk code chunk
     * @return deterministic UUID string
     */
    public static String generateDeterministicId(CodeChunk chunk) {
        if (chunk == null) {
            return generateDeterministicId("default", null, "");
        }
        String repoId = (chunk.getRepositoryId() == null || chunk.getRepositoryId().isBlank())
                ? "default" : chunk.getRepositoryId();
        String chunkId = chunk.getId();
        if ((chunkId == null || chunkId.isBlank()) && chunk.getParentChunkId() != null && !chunk.getParentChunkId().isBlank()) {
            String elem = (chunk.getIdentityKey() != null && !chunk.getIdentityKey().isBlank())
                    ? chunk.getIdentityKey()
                    : (chunk.getElementName() != null ? chunk.getElementName() : "");
            chunkId = chunk.getParentChunkId() + "::" + (chunk.getType() != null ? chunk.getType() : "CHUNK") + "::" + elem;
        }
        String sigOrKey = (chunk.getIdentityKey() != null && !chunk.getIdentityKey().isBlank())
                ? chunk.getIdentityKey()
                : chunk.getSignature();
        return generateDeterministicId(
                repoId,
                chunk.getFilePath(),
                chunkId,
                sigOrKey,
                chunk.getStartLine(),
                chunk.getEndLine(),
                chunk.getFragmentIndex(),
                chunk.getContent()
        );
    }

    /**
     * Extracts a stable callable identity key {@code name(paramType1,paramType2,...)} from a
     * signature or full declaration string, omitting modifiers, throws clause, and parameter names.
     *
     * @param signature raw declaration string or identity key
     * @return stable identity key
     */
    public static String extractIdentityKeyFromSignature(String signature) {
        if (signature == null || signature.isBlank()) {
            return "";
        }
        String trimmed = signature.trim();
        int openParen = trimmed.indexOf('(');
        int closeParen = trimmed.lastIndexOf(')');
        if (openParen < 0 || closeParen < openParen) {
            // Not a callable signature (e.g. field declaration or type identifier)
            return trimmed;
        }

        // 1. Extract callable name (the token immediately preceding '(')
        String prefix = trimmed.substring(0, openParen).trim();
        int lastSpace = prefix.lastIndexOf(' ');
        int lastTab = prefix.lastIndexOf('\t');
        int splitIdx = Math.max(lastSpace, lastTab);
        String name = (splitIdx >= 0) ? prefix.substring(splitIdx + 1).trim() : prefix;
        if (name.contains(">")) {
            name = name.substring(name.lastIndexOf('>') + 1).trim();
        }

        // 2. Extract and sanitize parameter types
        String paramsInside = trimmed.substring(openParen + 1, closeParen).trim();
        if (paramsInside.isEmpty()) {
            return name + "()";
        }

        // Strip annotations across the full parameter list first so quoted literals or commas inside @Ann(...) never break splitting
        String strippedParamsInside = stripTypeAnnotations(paramsInside).trim();
        if (strippedParamsInside.isEmpty()) {
            return name + "()";
        }

        // Split parameters by comma respecting generics, parentheses, braces, and quoted literals
        List<String> rawParams = splitParametersSafely(strippedParamsInside);

        List<String> paramTypes = new ArrayList<>(rawParams.size());
        for (String param : rawParams) {
            String cleanParam = param.trim();
            cleanParam = cleanParam.replaceAll("^(?:final|volatile)\\s+", "").trim();
            if (cleanParam.isEmpty()) {
                continue;
            }

            // Capture post-identifier array dimensions such as "String a[]" or "int m [] []"
            StringBuilder trailingDims = new StringBuilder();
            String withoutTrailingDims = cleanParam;
            while (true) {
                java.util.regex.Matcher dimMatcher = java.util.regex.Pattern
                        .compile("^(.*?)\\s*(\\[\\s*\\])\\s*$")
                        .matcher(withoutTrailingDims);
                if (dimMatcher.matches() && !dimMatcher.group(1).trim().isEmpty()) {
                    withoutTrailingDims = dimMatcher.group(1).trim();
                    trailingDims.append("[]");
                } else {
                    break;
                }
            }

            int pDepth = 0;
            int lastSpaceOutsideGenerics = -1;
            for (int i = 0; i < withoutTrailingDims.length(); i++) {
                char c = withoutTrailingDims.charAt(i);
                if (c == '<') pDepth++;
                else if (c == '>') pDepth--;
                else if (Character.isWhitespace(c) && pDepth == 0) {
                    lastSpaceOutsideGenerics = i;
                }
            }

            String typeOnly;
            if (lastSpaceOutsideGenerics > 0) {
                String typePart = withoutTrailingDims.substring(0, lastSpaceOutsideGenerics).trim();
                String namePart = withoutTrailingDims.substring(lastSpaceOutsideGenerics + 1).trim();
                if (isValidJavaIdentifier(namePart)) {
                    typeOnly = typePart + trailingDims;
                } else {
                    typeOnly = cleanParam;
                }
            } else {
                typeOnly = cleanParam;
            }
            paramTypes.add(eraseRawParameterTypeString(typeOnly));
        }

        return name + "(" + String.join(",", paramTypes) + ")";
    }

    private static List<String> splitParametersSafely(String params) {
        List<String> rawParams = new ArrayList<>();
        int angleDepth = 0;
        int parenDepth = 0;
        int braceDepth = 0;
        int start = 0;
        int len = params.length();
        for (int i = 0; i < len; i++) {
            char c = params.charAt(i);
            if (c == '"' || c == '\'') {
                i = skipQuotedLiteral(params, i, c) - 1;
                continue;
            }
            if (c == '<') angleDepth++;
            else if (c == '>' && angleDepth > 0) angleDepth--;
            else if (c == '(') parenDepth++;
            else if (c == ')' && parenDepth > 0) parenDepth--;
            else if (c == '{') braceDepth++;
            else if (c == '}' && braceDepth > 0) braceDepth--;
            else if (c == ',' && angleDepth == 0 && parenDepth == 0 && braceDepth == 0) {
                rawParams.add(params.substring(start, i).trim());
                start = i + 1;
            }
        }
        if (start < len) {
            rawParams.add(params.substring(start).trim());
        }
        return rawParams;
    }

    private static int skipQuotedLiteral(String input, int openIndex, char quoteChar) {
        int i = openIndex + 1;
        int len = input.length();
        while (i < len) {
            char ch = input.charAt(i++);
            if (ch == '\\' && i < len) {
                i++;
            } else if (ch == quoteChar) {
                break;
            }
        }
        return i;
    }

    private static String stripTypeAnnotations(String input) {
        if (input == null || input.indexOf('@') < 0) {
            return input == null ? "" : input;
        }
        StringBuilder out = new StringBuilder(input.length());
        int i = 0;
        int len = input.length();
        while (i < len) {
            char c = input.charAt(i);
            if (c == '"' || c == '\'') {
                int end = skipQuotedLiteral(input, i, c);
                out.append(input, i, end);
                i = end;
                continue;
            }
            if (c == '@') {
                i++;
                while (i < len && (Character.isJavaIdentifierPart(input.charAt(i)) || input.charAt(i) == '.')) {
                    i++;
                }
                while (i < len && Character.isWhitespace(input.charAt(i))) {
                    i++;
                }
                if (i < len && input.charAt(i) == '(') {
                    int parenDepth = 1;
                    i++;
                    while (i < len && parenDepth > 0) {
                        char pc = input.charAt(i++);
                        if (pc == '"' || pc == '\'') {
                            i = skipQuotedLiteral(input, i - 1, pc);
                        } else if (pc == '(') {
                            parenDepth++;
                        } else if (pc == ')') {
                            parenDepth--;
                        }
                    }
                }
                while (i < len && Character.isWhitespace(input.charAt(i))) {
                    i++;
                }
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static String eraseRawParameterTypeString(String typeStr) {
        if (typeStr == null || typeStr.isEmpty()) {
            return "";
        }
        StringBuilder noGenerics = new StringBuilder(typeStr.length());
        int angleDepth = 0;
        for (int i = 0; i < typeStr.length(); i++) {
            char c = typeStr.charAt(i);
            if (c == '<') {
                angleDepth++;
            } else if (c == '>') {
                if (angleDepth > 0) {
                    angleDepth--;
                }
            } else if (angleDepth == 0) {
                noGenerics.append(c);
            }
        }
        String normalized = noGenerics.toString().replaceAll("\\s+", "");
        if (normalized.endsWith("...")) {
            normalized = normalized.substring(0, normalized.length() - 3) + "[]";
        }
        return normalized;
    }

    private static boolean isValidJavaIdentifier(String s) {
        if (s == null || s.isEmpty()) return false;
        if (!Character.isJavaIdentifierStart(s.charAt(0))) return false;
        for (int i = 1; i < s.length(); i++) {
            if (!Character.isJavaIdentifierPart(s.charAt(i))) return false;
        }
        return true;
    }

    /**
     * Generates an RFC-4122 type 3 deterministic UUID string from repository coordinates and chunk identity.
     * Identical inputs produce the same ID across indexing attempts and network retries.
     * A nonblank chunk ID takes precedence over content. Nonblank repository and chunk IDs are
     * used unchanged (not trimmed); a null or blank repository ID uses {@code default}.
     *
     * @param repositoryId repository identifier
     * @param chunkId      stable chunk identifier (nullable)
     * @param content      fallback when chunkId is null or blank; null becomes an empty string
     * @return deterministic UUID string
     */
    public static String generateDeterministicId(String repositoryId, String chunkId, String content) {
        String repo = (repositoryId != null && !repositoryId.isBlank()) ? repositoryId : "default";
        String seed;
        if (chunkId != null && !chunkId.isBlank()) {
            seed = repo + ":" + chunkId;
        } else {
            seed = repo + ":" + (content != null ? content : "");
        }
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
    }
}
