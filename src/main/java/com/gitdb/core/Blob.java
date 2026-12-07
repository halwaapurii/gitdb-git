package com.gitdb.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;

/** Record payload stored as raw bytes. */
public record Blob(byte[] data) implements GitDBObject {

    public Blob {
        Objects.requireNonNull(data, "data is required");
        data = Arrays.copyOf(data, data.length);
    }

    @Override
    public byte[] serialize() {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             DataOutputStream s = new DataOutputStream(out)) {
            s.writeUTF("blob");
            s.writeInt(data.length);
            s.write(data);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize blob", e);
        }
    }
}
