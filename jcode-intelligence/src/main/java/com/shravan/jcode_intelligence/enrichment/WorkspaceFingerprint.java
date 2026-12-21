package com.shravan.jcode_intelligence.enrichment;

import com.shravan.jcode_intelligence.parser.IndexableJavaFileFilter;
import com.shravan.jcode_intelligence.parser.JavaSourceDiscovery;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic, streaming SHA-256 tree fingerprint over indexable Java source files.
 *
 * <p>Each indexable file is hashed as {@code normalizedRelativePath + '\0' + byteLength + '\0' + sha256(canonicalBytes)}
 * in ascending {@code normalizedRelativePath} order using fixed 8 KB stream buffers ($O(1)$ memory per file),
 * normalizing CRLF ({@code \r\n}) line endings to LF ({@code \n}) so identical Git checkouts across
 * Windows ({@code core.autocrlf=true}) and POSIX filesystems produce a canonical {@code sha256:<hex>}
 * workspace digest.
 */
public final class WorkspaceFingerprint {

    public static final String DIGEST_PREFIX = "sha256:";
    private static final int STREAM_BUFFER_SIZE = 8192;
    private static final JavaSourceDiscovery DEFAULT_DISCOVERY = new JavaSourceDiscovery(new IndexableJavaFileFilter());

    /**
     * Digest metadata for a single indexable file relative to the workspace root.
     */
    public record FileEntry(String relativePath, long byteLength, String sha256Hex) implements Comparable<FileEntry> {
        public FileEntry {
            Objects.requireNonNull(relativePath, "relativePath must not be null");
            Objects.requireNonNull(sha256Hex, "sha256Hex must not be null");
            if (byteLength < 0) {
                throw new IllegalArgumentException("byteLength must not be negative");
            }
        }

        @Override
        public int compareTo(FileEntry other) {
            return this.relativePath.compareTo(other.relativePath);
        }
    }

    /**
     * Computed workspace tree fingerprint and exact count of fingerprinted files.
     */
    public record Result(String fingerprint, int fileCount) {
    }

    private WorkspaceFingerprint() {
    }

    /**
     * Discovers indexable Java files under {@code workspaceRoot} using {@link JavaSourceDiscovery}
     * and computes a deterministic streaming {@code WorkspaceFingerprint}.
     */
    public static Result compute(Path workspaceRoot) throws IOException {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        List<Path> files = DEFAULT_DISCOVERY.discover(workspaceRoot);
        return compute(workspaceRoot, files);
    }

    /**
     * Computes a deterministic streaming {@code WorkspaceFingerprint} over {@code files}
     * using fixed 8 KB stream buffers so memory stays bounded per file.
     */
    public static Result compute(Path workspaceRoot, List<Path> files) throws IOException {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        if (files == null || files.isEmpty()) {
            return computeFromEntries(List.of());
        }
        Path normRoot = workspaceRoot.toAbsolutePath().normalize();
        Map<String, FileEntry> entriesByRelPath = new LinkedHashMap<>();
        byte[] buffer = new byte[STREAM_BUFFER_SIZE];

        for (Path file : files) {
            if (file == null) {
                continue;
            }
            String relPath = normalizeRelativePath(normRoot, file);
            FileEntry entry = digestStreaming(relPath, file, buffer);
            entriesByRelPath.put(relPath, entry);
        }
        return computeFromEntries(entriesByRelPath.values());
    }

    /**
     * Hashes an exact in-memory file byte array (e.g., exact bytes passed to JavaParser)
     * into a {@link FileEntry} compatible with {@link #computeFromEntries(Collection)}.
     */
    public static FileEntry digestBytes(Path workspaceRoot, Path file, byte[] fileBytes) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        Objects.requireNonNull(file, "file must not be null");
        Objects.requireNonNull(fileBytes, "fileBytes must not be null");

        String relPath = normalizeRelativePath(workspaceRoot.toAbsolutePath().normalize(), file);
        CanonicalHasher hasher = new CanonicalHasher();
        hasher.update(fileBytes, 0, fileBytes.length);
        return hasher.finish(relPath);
    }

    /**
     * Folds precomputed per-file digests into the exact canonical {@code sha256:<hex>} tree digest.
     */
    public static Result computeFromEntries(Collection<FileEntry> entries) {
        MessageDigest treeMd = newSha256();
        if (entries == null || entries.isEmpty()) {
            return new Result(DIGEST_PREFIX + toHex(treeMd.digest()), 0);
        }

        List<FileEntry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(FileEntry::relativePath));

        for (FileEntry entry : sorted) {
            treeMd.update(entry.relativePath().getBytes(StandardCharsets.UTF_8));
            treeMd.update((byte) '\0');
            treeMd.update(Long.toString(entry.byteLength()).getBytes(StandardCharsets.US_ASCII));
            treeMd.update((byte) '\0');
            treeMd.update(entry.sha256Hex().getBytes(StandardCharsets.US_ASCII));
            treeMd.update((byte) '\0');
        }
        return new Result(DIGEST_PREFIX + toHex(treeMd.digest()), sorted.size());
    }

    /**
     * Normalizes {@code file} relative to {@code normRoot} using POSIX forward-slash separators.
     */
    public static String normalizeRelativePath(Path normRoot, Path file) {
        Path absRoot = normRoot.toAbsolutePath().normalize();
        Path absFile = file.toAbsolutePath().normalize();
        if (!absFile.startsWith(absRoot)) {
            throw new IllegalArgumentException(
                    "Indexable file '" + absFile + "' lies outside workspace root '" + absRoot + "'");
        }
        String rel = absRoot.relativize(absFile).toString().replace('\\', '/');
        while (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        if (rel.isEmpty() && absFile.getFileName() != null) {
            rel = absFile.getFileName().toString();
        }
        return rel;
    }

    private static FileEntry digestStreaming(String relPath, Path file, byte[] buffer) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return digestStream(relPath, in, buffer);
        }
    }

    static FileEntry digestStream(String relPath, InputStream in, byte[] buffer) throws IOException {
        CanonicalHasher hasher = new CanonicalHasher();
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (read > 0) {
                hasher.update(buffer, 0, read);
            }
        }
        return hasher.finish(relPath);
    }

    private static final class CanonicalHasher {
        private static final byte[] CR_BYTES = new byte[]{'\r'};
        private final MessageDigest md = newSha256();
        private long canonicalLength = 0L;
        private boolean pendingCr = false;

        void update(byte[] data, int off, int len) {
            int spanStart = off;
            int end = off + len;
            for (int i = off; i < end; i++) {
                byte b = data[i];
                if (pendingCr) {
                    if (b == '\n') {
                        pendingCr = false;
                        spanStart = i;
                        continue;
                    }
                    md.update(CR_BYTES, 0, 1);
                    canonicalLength++;
                    pendingCr = false;
                    spanStart = i;
                }
                if (b == '\r') {
                    if (i > spanStart) {
                        int spanLen = i - spanStart;
                        md.update(data, spanStart, spanLen);
                        canonicalLength += spanLen;
                    }
                    pendingCr = true;
                    spanStart = i + 1;
                }
            }
            if (!pendingCr && end > spanStart) {
                int spanLen = end - spanStart;
                md.update(data, spanStart, spanLen);
                canonicalLength += spanLen;
            }
        }

        FileEntry finish(String relPath) {
            if (pendingCr) {
                md.update(CR_BYTES, 0, 1);
                canonicalLength++;
                pendingCr = false;
            }
            return new FileEntry(relPath, canonicalLength, toHex(md.digest()));
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    private static String toHex(byte[] digest) {
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            int v = b & 0xff;
            if (v < 0x10) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }
}
