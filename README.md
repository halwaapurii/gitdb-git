# GitDB-Git

Standalone Java 17 version-control layer extracted from `OOP_Project` (GitDB). Preserves the content-addressed `Blob`/`Tree`/`Commit` object store, `.gitdb/` on-disk layout, branch refs/HEAD management, and commit/checkout/diff/log/rollback semantics over a generic key -> blob-hash working set instead of database schemas and tables.

## Build & Run

Requires Java 17+ (`javac` and `java`, no third-party dependencies).

**PowerShell (Windows):**
```powershell
./scripts/run.ps1
# or against a specific repository path:
./scripts/run.ps1 C:\path\to\repo
```

**Bash (Linux/macOS/Git Bash):**
```bash
./scripts/run.sh
# or against a specific repository path:
./scripts/run.sh /path/to/repo
```

**Manual:**
```bash
javac -encoding UTF-8 -d out src/main/java/com/gitdb/core/*.java src/main/java/com/gitdb/vcs/*.java
java -cp out com.gitdb.vcs.Main /path/to/repo
```

On-disk state is stored under `<repoRoot>/.gitdb/` (`objects/xx/...`, `HEAD`, `refs/heads/<name>`), with default branch `main`.

## Command Reference

Reads commands line by line from `stdin` (prints an interactive prompt only when `System.console() != null`). Errors are caught at the REPL boundary and printed as `error: <message>`. Author defaults to `USERNAME` / `USER` env var, else `gitdb`.

| Command | Description |
| --- | --- |
| `put <key> <value...>` | Write UTF-8 value as a `Blob` to `.gitdb/objects/`, update working set, mark dirty |
| `get <key>` | Read and print UTF-8 blob value for `<key>` |
| `rm <key>` | Remove `<key>` from working set and mark dirty |
| `ls` | List sorted keys and blob hashes in working set |
| `commit -m "<message>"` | Snapshot working set into a `Tree` + `Commit` and advance current HEAD/branch |
| `branch <name>` | Create branch `<name>` pointing at current commit |
| `branches` | List branches (current branch marked with `* `) |
| `checkout <name>` | Switch to branch `<name>` (blocked if working set is dirty) |
| `log` | Walk parent chain from HEAD and print commits with per-commit key diffs |
| `diff <branchA> <branchB>` | Diff keys between `<branchA>` and `<branchB>` |
| `rollback <40-hex-hash>` | Restore working set to target commit's tree and create a new rollback commit |
| `status` | Show `HEAD`, current commit hash, dirty flag, and working set key count |
| `help` | Print command list |
| `exit` | Exit the REPL |

## PROVENANCE

| New File / Member | Original Source (`OOP_Project`) | Status |
| --- | --- | --- |
| `com.gitdb.core.Blob` | `core/Blob.java:1-29` | Verbatim (byte-for-byte) |
| `com.gitdb.core.Tree` | `core/Tree.java:1-34` | Verbatim (byte-for-byte) |
| `com.gitdb.core.Commit` | `core/Commit.java:1-37` | Verbatim (byte-for-byte) |
| `com.gitdb.core.GitDBObject` | `core/GitDBObject.java:1-11` | Verbatim (byte-for-byte) |
| `com.gitdb.core.Hashing` | `core/Hashing.java:1-23` | Verbatim (byte-for-byte) |
| `com.gitdb.core.ObjectStore` | `core/ObjectStore.java:1-118` | Verbatim (byte-for-byte) |
| `Repository` constants (`DEFAULT_BRANCH`, `INVALID_IDENT_CHARS`) | `db/Database.java:36-37` | Verbatim |
| `Repository` fields (`store`, `repoRoot`, `branches`, `headBranch`, `headHash`, `workingSet`, `dirty`) | `db/Database.java:47-54` | Adapted (replaced `schemas`/`currentSchema`/`structureDirty` with `workingSet`/`dirty`) |
| `Repository(Path repoRoot)` | `db/Database.java:56-62` | Adapted (renamed constructor `Database` -> `Repository`) |
| `Repository.put(String, byte[])` | `db/Table.java:132-137` (`persist`) | Adapted (writes raw `byte[]` `Blob` immediately and updates `workingSet` + `dirty`) |
| `Repository.remove(String)` | `db/Table.java:85-90` (`delete`) | Adapted (removes key from `workingSet` and marks `dirty`) |
| `Repository.get(String)` | `db/Table.java:60,201-205` (`findById`, `readBlob`) | Adapted (reads `Blob` bytes from `ObjectStore`) |
| `Repository.workingSet()`, `Repository.dirty()` | `db/Table.java:58,61` (`dirty()`, `snapshot()`) | Adapted (exposes sorted working set map and dirty flag) |
| `Repository.commit(String, String)` | `db/Database.java:127-139` | Adapted (replaced `snapshotEntries()` with `new TreeMap<>(workingSet)`) |
| `Repository.advanceHead(String)` | `db/Database.java:202-210` | Verbatim |
| `Repository.logHistory()` | `db/Database.java:212-221` | Verbatim |
| `Repository.createBranch(String)` | `db/Database.java:225-230` | Verbatim |
| `Repository.checkoutBranch(String)` | `db/Database.java:232-239` | Adapted (`loadTablesFromCommit` -> `restoreFromCommit`) |
| `Repository.listBranches()`, `head()`, `headLabel()` | `db/Database.java:241-249` | Verbatim |
| `Repository.diff(String, String)`, `diffCommits(String, String)` | `db/Database.java:253-261` | Verbatim |
| `Repository.rollback(String)` | `db/Database.java:264-275` | Adapted (`loadTablesFromCommit` -> `restoreFromCommit`) |
| `Repository.diffSnapshots(...)` | `db/Database.java:277-336` | Adapted (kept flat key/blob-hash comparison from ~282-284 & ~310-321; dropped table partitioning and `TableChange`) |
| `Repository.requireBranch(String)` | `db/Database.java:349-352` | Verbatim |
| `Repository.anyDirty()`, `markClean()` | `db/Database.java:354-363` | Adapted (generic `dirty` flag instead of schema/table checks) |
| `Repository.currentCommit()`, `currentTree()` | `db/Database.java:365-370` | Adapted (widened `currentCommit()` visibility to `public`) |
| `Repository.restoreFromCommit(String)` | `db/Database.java:372-389` (`loadTablesFromCommit`) | Adapted (replaced schema/table loading with `workingSet` restore) |
| `Repository.snapshotOfCommit(String)` | `db/Database.java:494-529` | Adapted (returns flat `tree.entries()` without schema/table key splitting) |
| `Repository.readCommit`, `readTree`, `readBlob` | `db/Database.java:531-547` | Verbatim |
| `Repository.validIdent(String, String)` | `db/Database.java:563-570` | Verbatim |
| `Repository.load()` | `db/Database.java:574-607` | Adapted (dropped `.gitdb/catalog` loading; `loadTablesFromCommit` -> `restoreFromCommit`) |
| `Repository.saveBranch`, `saveHead`, `writeFile` | `db/Database.java:633-649` | Verbatim |
| `Repository.LogEntry` | `db/Database.java:653` | Verbatim |
| `Repository.DiffResult` | `db/Database.java:669-679` | Adapted (generic `added`/`removed`/`modified` key lists) |
| `com.gitdb.vcs.Main` | `query/QueryExecutor.java:48-55,112-120,174-212`, `query/QueryParser.java:149-156`, `cli/CLI.java:56-98` | Adapted (minimal stdin/stdout console REPL with catch-all `error:` boundary; no SQL parser or GUI) |

## Removed (database-only)

- `com.gitdb.db.Record`, `com.gitdb.db.Table` (columns, types, nullability, record serialization/deserialization)
- `com.gitdb.db.Database` schema/table APIs (`schemas`, `currentSchema`, `createSchema`, `use`, `dropSchema`, `listSchemas`, `schemasWithTables`, `createTable`, `table`, `listTables`, `dropTable`, `insert`, `update`, `delete`, `findById`)
- Database tree metadata constants and helpers (`SEP`, `META_SCHEMA_TABLE`, `META_SCHEMA_RECORD`, `META_TABLE_RECORD`, `TABLEDEF_MARKER`, `SCHEMA_MARKER`, `serializeSchemaMarker`, `serializeTableDefinition`, `deserializeTableDefinition`, `tableKey`, `splitTableKey`, `sorted`)
- Legacy `.gitdb/catalog` and legacy record schema inference (`loadCatalog`, `loadFromVersionedSnapshot`, `loadLegacyRecords`, `inferLegacyColumns`, `skipTypedValue`, `Snapshot`, `TableDef`, `TableChange`)
- `com.gitdb.query.*` (`QueryParser`, `QueryExecutor`, `QueryResult`), `com.gitdb.cli.CLI`, and `com.gitdb.gui.GUIServer` + `index.html`

## Known behaviours carried over unchanged

- **Non-atomic ref/object writes**: `ObjectStore.write` writes with `CREATE_NEW` directly to `.gitdb/objects/xx/...`, and `saveBranch`/`saveHead` overwrite `.gitdb/refs/heads/<name>` and `.gitdb/HEAD` directly via `Files.writeString` (no temp-file + atomic rename).
- **Checkout only by branch name**: `checkoutBranch(name)` requires a branch in `branches`; checking out a commit hash directly is not supported.
- **Checkout blocked when dirty, but rollback silently discards uncommitted changes**: `checkoutBranch` checks `anyDirty()` and throws `IllegalStateException`, whereas `rollback` skips `anyDirty()` and overwrites the working set with the target commit's tree.
- **HEAD written before state reload**: `checkoutBranch` calls `saveHead()` before `restoreFromCommit(...)`; if restoring fails, `.gitdb/HEAD` on disk is already updated.
- **Detached-HEAD path effectively unreachable**: `headHash` and `commit: <hash>` loading/saving exist, but no command/API detaches `HEAD` during normal operation.
- **Permissive branch name validation**: `validIdent` only checks non-null, non-blank, and rejects `/`, `|`, `:`, `,`, and `\n` (so spaces, `..`, leading `-`, etc. are accepted).
- **Single-parent commits (no merge)**: `Commit` stores a single `String parentHash`; there is no merge or multi-parent history.
- **No staging area**: `commit` snapshots the entire `workingSet` directly (`put` writes blobs to `ObjectStore` immediately and sets `dirty = true`).
- **Flat tree**: `Tree` stores a flat `Map<String, String>` (sorted by key at serialization), with no nested tree objects.
- **No compression**: Blobs, trees, and commits are written as raw `DataOutputStream` binary payloads without zlib compression.
- **No garbage collection**: Removed or overwritten blobs and orphaned commits remain in `.gitdb/objects/` forever.
- **`log` and `diff` re-read full trees**: `logHistory()` walks the commit chain and `Main` calls `diffCommits(parentHash, hash)` per entry, re-reading commit and tree objects from disk on each call.
- **Rollback commit author hardcoded to `"gitdb"`**: `Repository.rollback` creates the rollback `Commit` with author `"gitdb"` regardless of the session author.
- **Reverting a dirty edit back to HEAD state stays dirty**: `remove` or `put` sets `dirty = true` even if the resulting `workingSet` equals HEAD's tree (while `commit` still rejects it with `"Nothing to commit"`).

## Next: C++ rewrite plan

| Document | Purpose |
|---|---|
| [TEAM_PLAN.md](TEAM_PLAN.md) | **Default:** per-person build instructions (simple design) |
| [CPP_GIT_PLAN.md](CPP_GIT_PLAN.md) | **Default:** technical guide, comparison, measurement plan |
| [ADVANCED_OPTIONS.md](ADVANCED_OPTIONS.md) | Secondary: advanced alternatives (Huffman, Myers, paint-down LCA, diff3, ...) |
| [TEAM_PLAN_ADVANCED.md](TEAM_PLAN_ADVANCED.md) | Secondary: work split for the advanced design |

PDF versions of each are alongside.
