package io.github.muthuishere.toolnexus.coderuntime;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * The shared, dependency-free engine driver. Its canonical source is
 * {@code conformance/code-runtime/driver.mjs}; the resource here is a byte-identical copy and a test asserts it.
 */
public final class Driver {
    private Driver() {}

    private static final String RESOURCE = "/io/github/muthuishere/toolnexus/coderuntime/driver.mjs";
    private static volatile byte[] source;

    /** A copy of the embedded driver. */
    public static byte[] source() {
        byte[] s = source;
        if (s == null) {
            try (InputStream in = Driver.class.getResourceAsStream(RESOURCE)) {
                if (in == null) throw new IllegalStateException("coderuntime: embedded driver resource missing: " + RESOURCE);
                s = in.readAllBytes();
            } catch (IOException e) {
                throw new IllegalStateException("coderuntime: reading the embedded driver: " + e.getMessage(), e);
            }
            source = s;
        }
        return s.clone();
    }

    /** The hex sha256 of the embedded driver. */
    public static String sha256() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source()));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Writes the embedded driver to {@code <stateDir>/driver-<sha256>.mjs} (atomically, once) and
     * returns its path. The engine is run by path so stdin stays free for the protocol.
     */
    public static Path ensure(String stateDir) throws IOException {
        Path dir = Path.of(stateDir == null || stateDir.isEmpty() ? StateDir.resolve() : stateDir);
        Files.createDirectories(dir);
        String sha = sha256();
        Path path = dir.resolve("driver-" + sha + ".mjs");
        if (Files.isRegularFile(path)) {
            try {
                byte[] b = Files.readAllBytes(path);
                if (HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)).equals(sha)) return path;
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
        atomicWrite(path, source());
        return path;
    }

    static void atomicWrite(Path path, byte[] data) throws IOException {
        Path tmp = Files.createTempFile(path.getParent(), ".tmp-", "");
        try {
            Files.write(tmp, data);
            try {
                Files.setPosixFilePermissions(tmp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            } catch (UnsupportedOperationException ignored) {
                // not a POSIX file system
            }
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { /* best effort */ }
            throw e;
        }
    }
}
