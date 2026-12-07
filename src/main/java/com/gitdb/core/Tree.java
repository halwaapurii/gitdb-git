package com.gitdb.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Snapshot mapping logical key -> blob hash. Serialized in sorted key order. */
public record Tree(Map<String, String> entries) implements GitDBObject {

    public Tree {
        Objects.requireNonNull(entries, "entries are required");
        entries = Map.copyOf(entries);
    }

    @Override
    public byte[] serialize() {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             DataOutputStream s = new DataOutputStream(out)) {
            s.writeUTF("tree");
            Map<String, String> sorted = new TreeMap<>(entries);
            s.writeInt(sorted.size());
            for (var e : sorted.entrySet()) {
                s.writeUTF(e.getKey());
                s.writeUTF(e.getValue());
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize tree", e);
        }
    }
}
