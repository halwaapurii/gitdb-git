package com.gitdb.vcs;

import com.gitdb.core.Blob;
import com.gitdb.core.Commit;
import com.gitdb.core.GitDBObject;
import com.gitdb.core.ObjectStore;
import com.gitdb.core.Tree;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Top-level VCS orchestrator: working set (key -> blob hash), branches/HEAD, commit/log/diff/checkout/rollback.
 * Branch refs + HEAD persist to disk. Working set snapshots are commit-tree based.
 */
public final class Repository {

    // Lifted from Database.java:36-37 (verbatim)
    private static final String DEFAULT_BRANCH = "main";
    private static final String INVALID_IDENT_CHARS = "/|:,\n";

    // Lifted from Database.java:47-54 (adapted: schemas/currentSchema/structureDirty replaced by workingSet and dirty)
    private final ObjectStore store;
    private final Path repoRoot;
    private final Map<String, String> workingSet = new TreeMap<>();   // key -> blob hash
    private final Map<String, String> branches = new LinkedHashMap<>();   // name -> commit hash (null = no commits yet)
    private String headBranch;   // null if detached
    private String headHash;     // null if attached
    private boolean dirty;

    // Lifted from Database.java:56-62 (adapted: renamed constructor Database -> Repository)
    public Repository(Path repoRoot) {
        this.repoRoot = Objects.requireNonNull(repoRoot, "repoRoot is required");
        this.store = new ObjectStore(repoRoot);
        this.headBranch = DEFAULT_BRANCH;
        this.branches.put(DEFAULT_BRANCH, null);
        load();
    }

    // ---- working set ----

    // Lifted from Table.java:132-137 (adapted: persists raw byte[] Blob directly to ObjectStore and records key -> hash in workingSet)
    public String put(String key, byte[] value) {
        Objects.requireNonNull(key, "key is required");
        if (key.isBlank()) throw new IllegalArgumentException("key cannot be blank");
        Objects.requireNonNull(value, "value is required");
        Blob blob = new Blob(value);
        String hash = store.write(blob);
        workingSet.put(key, hash);
        dirty = true;
        return hash;
    }

    // Lifted from Table.java:85-90 (adapted: drops key from workingSet and sets dirty = true if present)
    public boolean remove(String key) {
        Objects.requireNonNull(key, "key is required");
        if (workingSet.remove(key) == null) return false;
        dirty = true;
        return true;
    }

    public Optional<byte[]> get(String key) {
        Objects.requireNonNull(key, "key is required");
        String hash = workingSet.get(key);
        if (hash == null) return Optional.empty();
        return Optional.of(readBlob(hash).data());
    }

    // Lifted from Table.java:58,61 (adapted: exposes sorted workingSet snapshot and dirty flag)
    public Map<String, String> workingSet() { return Collections.unmodifiableMap(new TreeMap<>(workingSet)); }
    public boolean dirty() { return dirty; }

    // ---- commit / log ----

    // Lifted from Database.java:127-139 (adapted: replaced snapshotEntries() with workingSet)
    /** Snapshots the working set, writes a Tree+Commit, advances the current ref. */
    public Commit commit(String author, String message) {
        Map<String, String> flat = new TreeMap<>(workingSet);
        Tree current = currentTree();
        if (current.entries().equals(flat)) throw new IllegalStateException("Nothing to commit");

        String treeHash = store.write(new Tree(flat));
        Commit c = new Commit(treeHash, currentCommit(), author, Instant.now(), message);
        String hash = store.write(c);

        advanceHead(hash);
        markClean();
        return c;
    }

    // Lifted from Database.java:202-210 (verbatim)
    private void advanceHead(String hash) {
        if (headBranch != null) {
            branches.put(headBranch, hash);
            saveBranch(headBranch);
        } else {
            headHash = hash;
            saveHead();
        }
    }

    // Lifted from Database.java:212-221 (verbatim)
    public List<LogEntry> logHistory() {
        List<LogEntry> out = new ArrayList<>();
        String cursor = currentCommit();
        while (cursor != null) {
            Commit c = readCommit(cursor);
            out.add(new LogEntry(cursor, c));
            cursor = c.parentHash();
        }
        return List.copyOf(out);
    }

    // ---- branches / checkout ----

    // Lifted from Database.java:225-230 (verbatim)
    public void createBranch(String name) {
        validIdent(name, "branch");
        if (branches.containsKey(name)) throw new IllegalArgumentException("Branch already exists: " + name);
        branches.put(name, currentCommit());
        saveBranch(name);
    }

    // Lifted from Database.java:232-239 (adapted: loadTablesFromCommit -> restoreFromCommit)
    public void checkoutBranch(String name) {
        if (!branches.containsKey(name)) throw new IllegalArgumentException("Branch not found: " + name);
        if (anyDirty()) throw new IllegalStateException("Working tree has uncommitted changes; COMMIT before CHECKOUT");
        headBranch = name;
        headHash = null;
        saveHead();
        restoreFromCommit(branches.get(name));
    }

    // Lifted from Database.java:241-249 (verbatim)
    public List<String> listBranches() { return List.copyOf(branches.keySet()); }
    public String head() { return headBranch != null ? "ref: " + headBranch : "commit: " + headHash; }

    /** Branch name when attached, short commit hash when detached, "(none)" otherwise. For prompt display. */
    public String headLabel() {
        if (headBranch != null) return headBranch;
        if (headHash != null) return headHash.length() > 7 ? headHash.substring(0, 7) : headHash;
        return "(none)";
    }

    // ---- diff / rollback ----

    // Lifted from Database.java:253-261 (verbatim)
    public DiffResult diff(String baseBranch, String targetBranch) {
        requireBranch(baseBranch);
        requireBranch(targetBranch);
        return diffCommits(branches.get(baseBranch), branches.get(targetBranch));
    }

    public DiffResult diffCommits(String baseCommitHash, String targetCommitHash) {
        return diffSnapshots(snapshotOfCommit(baseCommitHash), snapshotOfCommit(targetCommitHash));
    }

    // Lifted from Database.java:264-275 (adapted: loadTablesFromCommit -> restoreFromCommit)
    /** Creates a new commit on top of HEAD with the target commit's tree. */
    public Commit rollback(String commitHash) {
        Commit target = readCommit(commitHash);  // validates
        String parent = currentCommit();
        if (commitHash.equals(parent)) throw new IllegalStateException("Already at " + commitHash);
        restoreFromCommit(commitHash);
        Commit c = new Commit(target.treeHash(), parent, "gitdb", Instant.now(),
                "Rollback to " + commitHash.substring(0, Math.min(7, commitHash.length())));
        String hash = store.write(c);
        advanceHead(hash);
        markClean();
        return c;
    }

    // Lifted from Database.java:277-336 (adapted: generic key/blob-hash comparison on flat maps, dropping table partitioning and TableChange)
    private static DiffResult diffSnapshots(Map<String, String> b, Map<String, String> t) {
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> modified = new ArrayList<>();
        Set<String> keys = new TreeSet<>();
        keys.addAll(b.keySet());
        keys.addAll(t.keySet());
        for (String key : keys) {
            String bv = b.get(key), tv = t.get(key);
            if (bv == null) added.add(key);
            else if (tv == null) removed.add(key);
            else if (!bv.equals(tv)) modified.add(key);
        }
        return new DiffResult(added, removed, modified);
    }

    // ---- helpers ----

    // Lifted from Database.java:349-352 (verbatim)
    private String requireBranch(String name) {
        if (!branches.containsKey(name)) throw new IllegalArgumentException("Branch not found: " + name);
        return name;
    }

    // Lifted from Database.java:354-363 (adapted: checks/clears generic dirty flag instead of schemas/tables)
    private boolean anyDirty() {
        return dirty;
    }

    private void markClean() {
        dirty = false;
    }

    // Lifted from Database.java:365-370 (adapted: widened currentCommit() visibility for status display)
    public String currentCommit() { return headBranch != null ? branches.get(headBranch) : headHash; }

    private Tree currentTree() {
        String cur = currentCommit();
        return cur == null ? new Tree(Map.of()) : readTree(readCommit(cur).treeHash());
    }

    // Lifted from Database.java:372-389 (adapted: replaces table/schema loading with flat workingSet restore)
    private void restoreFromCommit(String commitHash) {
        if (commitHash == null) {
            workingSet.clear();
            markClean();
            return;
        }

        Map<String, String> snapshot = snapshotOfCommit(commitHash);
        workingSet.clear();
        workingSet.putAll(snapshot);
        markClean();
    }

    // Lifted from Database.java:494-529 (adapted: returns flat tree map directly with no schema/table key splitting)
    private Map<String, String> snapshotOfCommit(String commitHash) {
        if (commitHash == null) return Map.of();
        Tree tree = readTree(readCommit(commitHash).treeHash());
        return tree.entries();
    }

    // Lifted from Database.java:531-547 (verbatim)
    private Commit readCommit(String hash) {
        GitDBObject o = store.read(hash).orElseThrow(() -> new IllegalStateException("Commit not found: " + hash));
        if (!(o instanceof Commit c)) throw new IllegalStateException("Object is not a commit: " + hash);
        return c;
    }

    private Tree readTree(String hash) {
        GitDBObject o = store.read(hash).orElseThrow(() -> new IllegalStateException("Tree not found: " + hash));
        if (!(o instanceof Tree t)) throw new IllegalStateException("Object is not a tree: " + hash);
        return t;
    }

    private Blob readBlob(String hash) {
        GitDBObject o = store.read(hash).orElseThrow(() -> new IllegalStateException("Blob not found: " + hash));
        if (!(o instanceof Blob b)) throw new IllegalStateException("Object is not a blob: " + hash);
        return b;
    }

    // Lifted from Database.java:563-570 (verbatim)
    private static void validIdent(String name, String kind) {
        Objects.requireNonNull(name, kind + " name is required");
        if (name.isBlank()) throw new IllegalArgumentException(kind + " name cannot be blank");
        for (int i = 0; i < INVALID_IDENT_CHARS.length(); i++) {
            if (name.indexOf(INVALID_IDENT_CHARS.charAt(i)) >= 0)
                throw new IllegalArgumentException(kind + " name has invalid characters: " + name);
        }
    }

    // ---- persistence ----

    // Lifted from Database.java:574-607 (adapted: dropped legacy catalog loader, replaced loadTablesFromCommit with restoreFromCommit)
    private void load() {
        try {
            Path refsDir = repoRoot.resolve(".gitdb/refs/heads");
            if (Files.isDirectory(refsDir)) {
                try (Stream<Path> stream = Files.list(refsDir)) {
                    for (Path p : (Iterable<Path>) stream::iterator) {
                        String hash = Files.readString(p, StandardCharsets.UTF_8).trim();
                        branches.put(p.getFileName().toString(), hash.isEmpty() ? null : hash);
                    }
                }
            }

            Path headFile = repoRoot.resolve(".gitdb/HEAD");
            if (Files.exists(headFile)) {
                String h = Files.readString(headFile, StandardCharsets.UTF_8).trim();
                if (h.startsWith("ref: ")) {
                    headBranch = h.substring(5);
                    headHash = null;
                } else if (h.startsWith("commit: ")) {
                    headHash = h.substring(8);
                    headBranch = null;
                }
            }
            if (headBranch != null) branches.putIfAbsent(headBranch, null);

            restoreFromCommit(currentCommit());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load database state", e);
        }
    }

    // Lifted from Database.java:633-649 (verbatim)
    private void saveBranch(String name) {
        String hash = branches.get(name);
        writeFile(repoRoot.resolve(".gitdb/refs/heads/" + name), hash == null ? "" : hash);
    }

    private void saveHead() {
        writeFile(repoRoot.resolve(".gitdb/HEAD"), head());
    }

    private static void writeFile(Path p, String content) {
        try {
            Files.createDirectories(p.getParent());
            Files.writeString(p, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write " + p, e);
        }
    }

    // ---- result records ----

    // Lifted from Database.java:653 (verbatim)
    public record LogEntry(String hash, Commit commit) {}

    // Lifted from Database.java:669-679 (adapted: generic added/removed/modified key lists replacing table-shaped DiffResult)
    public record DiffResult(List<String> added, List<String> removed, List<String> modified) {
        public DiffResult {
            added = List.copyOf(Objects.requireNonNull(added, "added is required"));
            removed = List.copyOf(Objects.requireNonNull(removed, "removed is required"));
            modified = List.copyOf(Objects.requireNonNull(modified, "modified is required"));
        }

        public boolean isEmpty() {
            return added.isEmpty() && removed.isEmpty() && modified.isEmpty();
        }
    }
}
