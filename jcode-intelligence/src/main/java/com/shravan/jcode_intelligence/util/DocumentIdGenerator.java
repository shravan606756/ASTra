package com.shravan.jcode_intelligence.util;

import com.shravan.jcode_intelligence.model.CodeChunk;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Utility for generating deterministic document identifiers.
 *
 * <p>Produces an RFC-4122 type 3 deterministic UUID string from repository coordinates
 * and chunk identity. Identical coordinates produce the same UUID across re-indexing runs,
 * streaming passes, vector storage, and Lucene sparse index documents.
 */
public final class DocumentIdGenerator {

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
        if (checkoutRoot != null) {
            try {
                java.nio.file.Path cp = java.nio.file.Path.of(path);
                java.nio.file.Path root = checkoutRoot.toAbsolutePath().normalize();
                java.nio.file.Path abs = cp.isAbsolute() ? cp.normalize() : root.resolve(cp).normalize();
                if (abs.startsWith(root)) {
                    java.nio.file.Path rel = root.relativize(abs);
                    String relStr = rel.toString().replace('\\', '/').trim();
                    while (relStr.startsWith("/")) {
                        relStr = relStr.substring(1);
                    }
                    return relStr;
                }
            } catch (Exception ignored) {
            }
        }
        String normalized = path.replace('\\', '/').trim();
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
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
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
        String safeSig = (signature != null && !signature.isBlank()) ? signature.trim() : "";
        String lineRange = (startLine > 0 || endLine > 0) ? (startLine + "-" + endLine) : "";
        String frag = (fragmentIndex != null) ? String.valueOf(fragmentIndex) : "";

        // Backward compatibility: if no disambiguating fields are provided, preserve simple seed
        if (normPath.isEmpty() && safeSig.isEmpty() && lineRange.isEmpty() && frag.isEmpty()) {
            return generateDeterministicId(repo, safeChunkId, content);
        }

        StringBuilder seed = new StringBuilder(repo);
        if (!normPath.isEmpty()) {
            seed.append(':').append(normPath);
        }
        if (!safeChunkId.isEmpty()) {
            seed.append(':').append(safeChunkId);
        }
        if (!safeSig.isEmpty()) {
            seed.append(':').append(safeSig);
        } else if (!lineRange.isEmpty()) {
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
            String elem = chunk.getElementName() != null ? chunk.getElementName() : "";
            chunkId = chunk.getParentChunkId() + "::" + (chunk.getType() != null ? chunk.getType() : "CHUNK") + "::" + elem;
        }
        return generateDeterministicId(
                repoId,
                chunk.getFilePath(),
                chunkId,
                chunk.getSignature(),
                chunk.getStartLine(),
                chunk.getEndLine(),
                chunk.getFragmentIndex(),
                chunk.getContent()
        );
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
