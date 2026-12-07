package com.gitdb.core;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** File-backed object store at .gitdb/objects/ab/cdef... */
public final class ObjectStore {

    private static final int SHA1_HEX_LENGTH = 40;
    private final Path objectsDir;

    public ObjectStore(Path repositoryRoot) {
        this.objectsDir = repositoryRoot.resolve(".gitdb").resolve("objects");
        try {
            Files.createDirectories(objectsDir);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to create " + objectsDir, e);
        }
    }

    /** Writes the object and returns its content hash. */
    public String write(GitDBObject object) {
        String hash = Hashing.sha1(object);
        Path path = pathFor(hash);
        if (Files.exists(path)) return hash;
        try {
            Files.createDirectories(path.getParent());
            Files.write(path, object.serialize(), StandardOpenOption.CREATE_NEW);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write " + hash, e);
        }
        return hash;
    }

    /** Reads the object by hash, validating integrity on read. */
    public Optional<GitDBObject> read(String hash) {
        validateHash(hash);
        Path path = pathFor(hash);
        if (!Files.exists(path)) return Optional.empty();
        try {
            GitDBObject obj = deserialize(Files.readAllBytes(path));
            if (!Hashing.sha1(obj).equals(hash)) {
                throw new IllegalStateException("Integrity check failed for " + hash);
            }
            return Optional.of(obj);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read " + hash, e);
        }
    }

    public boolean exists(String hash) {
        validateHash(hash);
        return Files.exists(pathFor(hash));
    }

    private Path pathFor(String hash) {
        return objectsDir.resolve(hash.substring(0, 2)).resolve(hash.substring(2));
    }

    private static void validateHash(String hash) {
        if (hash == null || hash.length() != SHA1_HEX_LENGTH) {
            throw new IllegalArgumentException("SHA-1 hash must be 40 hex chars");
        }
        for (int i = 0; i < hash.length(); i++) {
            char c = hash.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) throw new IllegalArgumentException("Hash contains non-hex char: " + c);
        }
    }

    private static GitDBObject deserialize(byte[] bytes) {
        try (DataInputStream s = new DataInputStream(new ByteArrayInputStream(bytes))) {
            String type = s.readUTF();
            return switch (type) {
                case "blob" -> readBlob(s);
                case "tree" -> readTree(s);
                case "commit" -> readCommit(s);
                default -> throw new IllegalStateException("Unknown object type: " + type);
            };
        } catch (IOException e) {
            throw new IllegalStateException("Failed to deserialize", e);
        }
    }

    private static Blob readBlob(DataInputStream s) throws IOException {
        int len = s.readInt();
        if (len < 0) throw new IllegalStateException("Negative blob length");
        byte[] data = new byte[len];
        s.readFully(data);
        return new Blob(data);
    }

    private static Tree readTree(DataInputStream s) throws IOException {
        int n = s.readInt();
        if (n < 0) throw new IllegalStateException("Negative tree entry count");
        Map<String, String> entries = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) entries.put(s.readUTF(), s.readUTF());
        return new Tree(entries);
    }

    private static Commit readCommit(DataInputStream s) throws IOException {
        String treeHash = s.readUTF();
        String parentHash = s.readBoolean() ? s.readUTF() : null;
        String author = s.readUTF();
        long sec = s.readLong();
        int nano = s.readInt();
        String message = s.readUTF();
        return new Commit(treeHash, parentHash, author, Instant.ofEpochSecond(sec, nano), message);
    }
}
