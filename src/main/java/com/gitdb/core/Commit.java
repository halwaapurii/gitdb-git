package com.gitdb.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.Objects;

/** Commit linking a tree to history. parentHash is null for the root commit. */
public record Commit(String treeHash, String parentHash, String author, Instant timestamp, String message)
        implements GitDBObject {

    public Commit {
        Objects.requireNonNull(treeHash, "treeHash is required");
        Objects.requireNonNull(author, "author is required");
        Objects.requireNonNull(timestamp, "timestamp is required");
        Objects.requireNonNull(message, "message is required");
    }

    @Override
    public byte[] serialize() {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             DataOutputStream s = new DataOutputStream(out)) {
            s.writeUTF("commit");
            s.writeUTF(treeHash);
            s.writeBoolean(parentHash != null);
            if (parentHash != null) s.writeUTF(parentHash);
            s.writeUTF(author);
            s.writeLong(timestamp.getEpochSecond());
            s.writeInt(timestamp.getNano());
            s.writeUTF(message);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize commit", e);
        }
    }
}
