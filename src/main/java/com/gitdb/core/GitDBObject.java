package com.gitdb.core;

/** Sealed object stored in the object store. Hashes are content-derived. */
public sealed interface GitDBObject permits Blob, Tree, Commit {

    byte[] serialize();

    default String hash() {
        return Hashing.sha1(this);
    }
}
