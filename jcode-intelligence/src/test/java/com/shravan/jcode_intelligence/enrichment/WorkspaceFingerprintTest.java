package com.shravan.jcode_intelligence.enrichment;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceFingerprintTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("Identical directory trees at different root paths produce the exact same WorkspaceFingerprint")
    void testDeterminismAcrossDifferentRoots() throws Exception {
        Path rootA = tempDir.resolve("copy-a");
        Path rootB = tempDir.resolve("nested/deep/copy-b");

        writeTree(rootA);
        writeTree(rootB);

        WorkspaceFingerprint.Result resA = WorkspaceFingerprint.compute(rootA);
        WorkspaceFingerprint.Result resB = WorkspaceFingerprint.compute(rootB);

        assertEquals(2, resA.fileCount());
        assertTrue(resA.fingerprint().startsWith("sha256:"));
        assertEquals(resA.fingerprint(), resB.fingerprint());
        assertEquals(resA.fileCount(), resB.fileCount());
    }

    @Test
    @DisplayName("Modifying 1 byte, adding, renaming, or deleting an indexable .java file changes WorkspaceFingerprint")
    void testSensitivityToByteAddRenameAndDelete() throws Exception {
        Path root = tempDir.resolve("mut-tree");
        writeTree(root);

        WorkspaceFingerprint.Result base = WorkspaceFingerprint.compute(root);

        // 1. Modify 1 byte in a .java file
        Path alpha = root.resolve("src/main/java/com/acme/Alpha.java");
        String origAlpha = Files.readString(alpha, StandardCharsets.UTF_8);
        Files.writeString(alpha, origAlpha.replace("ping()", "pong()"), StandardCharsets.UTF_8);
        WorkspaceFingerprint.Result edited = WorkspaceFingerprint.compute(root);
        assertNotEquals(base.fingerprint(), edited.fingerprint());

        // Restore original bytes -> matches baseline again
        Files.writeString(alpha, origAlpha, StandardCharsets.UTF_8);
        assertEquals(base.fingerprint(), WorkspaceFingerprint.compute(root).fingerprint());

        // 2. Add a new .java file
        Path gamma = root.resolve("src/main/java/com/acme/Gamma.java");
        Files.writeString(gamma, "package com.acme; public class Gamma {}\n", StandardCharsets.UTF_8);
        WorkspaceFingerprint.Result added = WorkspaceFingerprint.compute(root);
        assertEquals(3, added.fileCount());
        assertNotEquals(base.fingerprint(), added.fingerprint());

        // 3. Rename a .java file with identical contents
        Path renamed = root.resolve("src/main/java/com/acme/GammaRenamed.java");
        Files.move(gamma, renamed);
        WorkspaceFingerprint.Result renamedRes = WorkspaceFingerprint.compute(root);
        assertNotEquals(added.fingerprint(), renamedRes.fingerprint());

        // 4. Delete the added file -> returns to baseline
        Files.delete(renamed);
        assertEquals(base.fingerprint(), WorkspaceFingerprint.compute(root).fingerprint());
    }

    @Test
    @DisplayName("Modifying excluded files under /target/, /.git/, or /src/test/resources/ does not change WorkspaceFingerprint")
    void testExcludedPathsDoNotAffectFingerprint() throws Exception {
        Path root = tempDir.resolve("excluded-tree");
        writeTree(root);
        WorkspaceFingerprint.Result base = WorkspaceFingerprint.compute(root);

        Files.createDirectories(root.resolve("target/classes/com/acme"));
        Files.writeString(root.resolve("target/classes/com/acme/Generated.java"),
                "public class Generated {}", StandardCharsets.UTF_8);
        Files.createDirectories(root.resolve(".git/objects"));
        Files.writeString(root.resolve(".git/objects/Sample.java"),
                "public class Sample {}", StandardCharsets.UTF_8);
        Files.createDirectories(root.resolve("src/test/resources/fixtures"));
        Files.writeString(root.resolve("src/test/resources/fixtures/TestFixture.java"),
                "public class TestFixture {}", StandardCharsets.UTF_8);

        WorkspaceFingerprint.Result afterExcluded = WorkspaceFingerprint.compute(root);
        assertEquals(base.fileCount(), afterExcluded.fileCount());
        assertEquals(base.fingerprint(), afterExcluded.fingerprint());
    }

    @Test
    @DisplayName("Streaming digest and digestBytes + computeFromEntries produce bit-for-bit identical digests")
    void testStreamingAndInMemoryBytesParity() throws Exception {
        Path root = tempDir.resolve("parity-bytes");
        writeTree(root);

        Path alpha = root.resolve("src/main/java/com/acme/Alpha.java");
        Path beta = root.resolve("src/main/java/com/acme/Beta.java");

        WorkspaceFingerprint.Result streaming = WorkspaceFingerprint.compute(root);
        WorkspaceFingerprint.Result fromBytes = WorkspaceFingerprint.computeFromEntries(List.of(
                WorkspaceFingerprint.digestBytes(root, beta, Files.readAllBytes(beta)),
                WorkspaceFingerprint.digestBytes(root, alpha, Files.readAllBytes(alpha))));

        assertEquals(streaming.fingerprint(), fromBytes.fingerprint());
        assertEquals(streaming.fileCount(), fromBytes.fileCount());
    }

    @Test
    @DisplayName("CRLF and LF line endings (including CRLF straddling the 8 KB stream buffer) produce identical fingerprints")
    void testCrlfAndLfLineEndingNormalizationAcrossStreamBoundary() throws Exception {
        Path lfTree = tempDir.resolve("lf-tree");
        Path crlfTree = tempDir.resolve("crlf-tree");
        Path lfPkg = lfTree.resolve("src/main/java/com/acme");
        Path crlfPkg = crlfTree.resolve("src/main/java/com/acme");
        Files.createDirectories(lfPkg);
        Files.createDirectories(crlfPkg);

        String padding = "a".repeat(8190 - "package com.acme;\n// ".length());
        String lfContent = "package com.acme;\n// " + padding + "\npublic class Boundary { void run() {} }\n";
        String crlfContent = lfContent.replace("\n", "\r\n");
        byte[] crlfBytes = crlfContent.getBytes(StandardCharsets.UTF_8);
        assertEquals((byte) '\r', crlfBytes[8191], "Target CR must sit at offset 8191 (end of first 8 KB chunk)");
        assertEquals((byte) '\n', crlfBytes[8192], "Target LF must sit at offset 8192 (start of second 8 KB chunk)");

        Path lfFile = lfPkg.resolve("Boundary.java");
        Path crlfFile = crlfPkg.resolve("Boundary.java");
        Files.writeString(lfFile, lfContent, StandardCharsets.UTF_8);
        Files.write(crlfFile, crlfBytes);

        WorkspaceFingerprint.Result lfRes = WorkspaceFingerprint.compute(lfTree);
        WorkspaceFingerprint.Result crlfRes = WorkspaceFingerprint.compute(crlfTree);
        assertEquals(lfRes.fingerprint(), crlfRes.fingerprint());

        WorkspaceFingerprint.Result inMemCrlf = WorkspaceFingerprint.computeFromEntries(
                List.of(WorkspaceFingerprint.digestBytes(crlfTree, crlfFile, Files.readAllBytes(crlfFile))));
        assertEquals(lfRes.fingerprint(), inMemCrlf.fingerprint());

        // Force exact 8192-byte + 1-byte + tail reads independently of OS buffer sizes
        java.io.InputStream splitStream = new java.io.InputStream() {
            private final int[] chunkLimits = {8192, 1};
            private int pos = 0;
            private int readIdx = 0;

            @Override
            public int read() {
                if (pos >= crlfBytes.length) return -1;
                return crlfBytes[pos++] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= crlfBytes.length) return -1;
                int maxChunk = readIdx < chunkLimits.length ? chunkLimits[readIdx++] : len;
                int toCopy = Math.min(len, Math.min(maxChunk, crlfBytes.length - pos));
                System.arraycopy(crlfBytes, pos, b, off, toCopy);
                pos += toCopy;
                return toCopy;
            }
        };
        WorkspaceFingerprint.FileEntry splitEntry = WorkspaceFingerprint.digestStream(
                "src/main/java/com/acme/Boundary.java", splitStream, new byte[8192]);
        assertEquals(lfRes.fingerprint(), WorkspaceFingerprint.computeFromEntries(List.of(splitEntry)).fingerprint());
    }

    @Test
    @DisplayName("Relative paths preserve leading and trailing spaces as distinct map keys and accurate file counts")
    void testPreservesLeadingAndTrailingSpacesInRelativePaths() throws Exception {
        Path root = tempDir.resolve("space-tree");
        Path pkg = root.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);

        Path plain = pkg.resolve("Sample.java");
        Path leadingSpace = pkg.resolve(" Sample.java");
        byte[] trailingBytes = "package com.acme; public class Trailing {}\n".getBytes(StandardCharsets.UTF_8);
        Files.writeString(plain, "package com.acme; public class Sample {}\n", StandardCharsets.UTF_8);
        Files.writeString(leadingSpace, "package com.acme; public class Leading {}\n", StandardCharsets.UTF_8);

        assertEquals("src/main/java/com/acme/Sample.java", WorkspaceFingerprint.normalizeRelativePath(root, plain));
        assertEquals("src/main/java/com/acme/ Sample.java", WorkspaceFingerprint.normalizeRelativePath(root, leadingSpace));

        WorkspaceFingerprint.FileEntry plainEntry = WorkspaceFingerprint.digestBytes(root, plain, Files.readAllBytes(plain));
        WorkspaceFingerprint.FileEntry leadingEntry = WorkspaceFingerprint.digestBytes(root, leadingSpace, Files.readAllBytes(leadingSpace));
        WorkspaceFingerprint.FileEntry trailingEntry = WorkspaceFingerprint.digestStream(
                "src/main/java/com/acme/Sample.java ",
                new java.io.ByteArrayInputStream(trailingBytes),
                new byte[8192]);

        // On POSIX filesystems that allow trailing spaces in filenames, also exercise normalizeRelativePath
        try {
            Path trailingSpace = pkg.resolve("Sample.java ");
            Files.write(trailingSpace, trailingBytes);
            assertEquals("src/main/java/com/acme/Sample.java ", WorkspaceFingerprint.normalizeRelativePath(root, trailingSpace));
            trailingEntry = WorkspaceFingerprint.digestBytes(root, trailingSpace, Files.readAllBytes(trailingSpace));
        } catch (java.nio.file.InvalidPathException ignored) {
            // Windows forbids trailing space characters in filesystem paths
        }

        assertEquals("src/main/java/com/acme/Sample.java ", trailingEntry.relativePath());
        WorkspaceFingerprint.Result computed = WorkspaceFingerprint.computeFromEntries(List.of(
                plainEntry, leadingEntry, trailingEntry));
        assertEquals(3, computed.fileCount());
        assertNotEquals(
                WorkspaceFingerprint.computeFromEntries(List.of(plainEntry, WorkspaceFingerprint.digestStream(
                        "src/main/java/com/acme/Sample.java",
                        new java.io.ByteArrayInputStream(trailingBytes),
                        new byte[8192]))).fingerprint(),
                WorkspaceFingerprint.computeFromEntries(List.of(plainEntry, trailingEntry)).fingerprint());
    }

    private static void writeTree(Path root) throws Exception {
        Path pkg = root.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Alpha.java"),
                "package com.acme;\npublic class Alpha { public void ping() {} }\n", StandardCharsets.UTF_8);
        Files.writeString(pkg.resolve("Beta.java"),
                "package com.acme;\npublic class Beta { private final Alpha a = new Alpha(); }\n", StandardCharsets.UTF_8);
    }
}
