# mgit: Technical Guide

> A Git-style version-control system in C++17, console only, no third-party libraries, built by a team of 4.
> **Design rule: simple, standard data structures and algorithms, implemented correctly, scaled by structure, and proven with measurements.** Fancy algorithms are used only where a simple one demonstrably fails.
> The per-person work instructions are in [TEAM_PLAN.md](TEAM_PLAN.md).
>
> 1. How GitDB's git works (the reference), with an audit.
> 2. The design of mgit and why each choice was made.
> 3. A side-by-side comparison.
> 4. Measurement: how we prove performance.

---

## 0. Principles

| Priority | In practice |
|---|---|
| **Simple and correct first** | Use hash maps, sorted vectors, binary search, BFS/DFS, recursion and one DP table. Every algorithm can be explained on a whiteboard in 2 minutes. |
| **Scalable by structure** | Scale comes from *how data is laid out*, not clever algorithms: nested trees reuse unchanged folders, a stat cache skips unchanged files, and fan-out directories keep lookups cheap. |
| **Measurable** | Every command can print counters and timings (`--stats`). A benchmark tool generates repos of 1k, 10k and 50k files, and the scalability claims are written as **counter targets** that hold on any machine. |
| **Never corrupt data** | Write to a temp file and then rename it, verify every object's hash on read, hold one repo lock for every mutating command, and write the ref last. |
| **Terminal and agent friendly** | Deterministic output, no prompts, no colours, errors on stderr, documented exit codes. |
| **Clean code** | One class per `.hpp/.cpp`, RAII, no raw `new`/`delete`, zero warnings, sanitizers clean. |

---

## Part 1: How GitDB's git works (reference audit)

GitDB's version-control layer is a small Java 17 implementation of Git's core ideas.

- **What it versions:** a **working set**, an in-memory sorted map from string **keys** to **blob hashes**.
- Every value you store becomes a blob.
- A commit snapshots the whole working set.

It is driven from a line-based console:

```
put <key> <value>   get <key>   rm <key>   ls   status
commit -m "<msg>"   branch <name>   branches   checkout <name>
log   diff <branchA> <branchB>   rollback <commit-hash>   help   exit
```

It serves only as a reference. Its good ideas are kept, and its weaknesses (section 1.6) drive the design of mgit.

### 1.1 Object model

| Object | Fields | Serialized form (Java `DataOutputStream`) |
|---|---|---|
| Blob | the value's bytes | `writeUTF("blob")`, `writeInt(len)`, raw bytes |
| Tree | map of key → blob hash, **flat** | `writeUTF("tree")`, `writeInt(n)`, then for each entry in sorted key order: `writeUTF(key)`, `writeUTF(hash)` |
| Commit | tree hash, optional single parent, author, timestamp, message | `writeUTF("commit")`, tree, `writeBoolean(hasParent)`, [parent], author, epoch seconds (`long`), nanos (`int`), message |

- **Hash.** The id is the SHA-1 of the whole serialized byte array, type tag included, as 40 lowercase hex characters. The id is never stored inside the object. Same content always gives the same id.
- **Closed hierarchy.** There are exactly three object types.
- **Flat tree.** Every key of the working set sits in one tree. There are no sub-trees.
- **Timestamps.** A commit records the time down to nanoseconds, and that time is part of its hash. A commit whose tree equals HEAD's tree is refused with "Nothing to commit".

### 1.2 Object store

```
.gitdb/objects/ab/cdef0123…   (2-hex fan-out directory + 38-hex file name, uncompressed)
```

- **Write.** Hash the object. If the file already exists, return without checking its content (deduplication). Otherwise create the file and write it directly. There is no temp file, rename or fsync.
- **Read.** Read the whole file, deserialize by type tag, **re-hash and compare** (an integrity check, which is good), and report "not found" if the file is missing.
- There is no cache and no compression.

### 1.3 Refs and HEAD

- Branches are a map from branch name to commit hash. An empty value means the branch has no commits yet. The default branch is `main`.
- Each ref is stored in `.gitdb/refs/heads/<name>`, which holds 40 hex characters, or is empty for an unborn branch.
- `.gitdb/HEAD` holds `ref: <branch>` or `commit: <hash>`. In memory exactly one is set: either the current branch or a detached commit.
- Ref and HEAD files are truncated and rewritten in place. The in-memory map is updated *before* the file is written.

### 1.4 Life of a GitDB commit

```
put <key> <value> ─► the value is written as a Blob immediately (even if never committed)
                     working set: key → blob hash;  dirty flag := true
commit -m "msg"  ─►  copy the whole working set into one flat Tree        (O(total keys))
                 ─►  equal to HEAD's tree?  ─► "Nothing to commit"
                 ─►  write the Tree, then Commit(tree, parent = HEAD commit, author, now, msg)
                 ─►  move the branch in memory, then write refs/heads/<branch>
                 ─►  dirty flag := false
```

The working set is never saved on its own. Uncommitted values are lost when the program exits, and their blobs stay behind as orphans.

### 1.5 The other operations

| Op | How GitDB does it | Cost |
|---|---|---|
| `checkout <branch>` | Branch names only, no hash checkout. **Blocked** while the dirty flag is set. Writes HEAD *before* rebuilding the working set from the target tree. | O(total keys) |
| `log` | First-parent walk from HEAD, newest first. For every entry, the console also diffs the commit against its parent. | O(L) reads plus O(L × tree size) for the diffs |
| `diff a b` | Two branch tips only, never the working set. Takes the union of keys, compares blob hashes, and lists added / removed / modified keys. No line-level diff. | O(N) |
| `rollback <hash>` | Accepts any commit hash. Writes a **new** commit with that commit's tree and the current head as parent, so history is preserved. The author is always `gitdb`. **Silently discards uncommitted changes**, and rebuilds the working set *before* the new commit is written. | O(N) |
| Merge / staging / GC / locking | **Absent.** Commits have a single parent and there is no index. Detached HEAD can only be reached by hand-editing the HEAD file. | n/a |

### 1.6 Audit findings: weaknesses the new design must fix

1. **Flat tree.** Every commit rewrites a tree containing *every* key, so storage per commit is O(N), not O(changed). With 10k keys of about 100 B, that is about 1 MB of tree data per commit, or about 1 GB after 1,000 commits.
2. **Non-atomic writes.** A crash during an object write leaves a truncated file. Dedup then *skips* rewriting it forever, and only the read-side hash check catches the damage. A crash during a ref write leaves an empty ref, which loads as "no commits" with no error.
3. **Memory/disk divergence.** The branch map changes before the ref file is written. Checkout writes HEAD before rebuilding the working set. Rollback rebuilds the working set before writing its commit. A failure in between leaves memory and disk disagreeing.
4. **`writeUTF` 64 KB limit.** Keys, author and message over 64 KB throw at commit time.
5. **No concurrency control.** Two processes on one `.gitdb` lose updates. In a same-content object race, the losing writer fails with an `IllegalStateException`, caused by `FileAlreadyExistsException`, even though the content is identical.
6. **Weak ref-name validation.** Only blank names and `/ | : , \n` are rejected, so `..`, `*` and `a\b` are accepted. On Windows `a\b` creates a subdirectory, and the next start-up then fails. `Dev` and `dev` collide on case-insensitive filesystems.
7. **No merge, no multi-parent commits, no LCA.** The history graph is a chain, not a DAG.
8. **No compression, no cache, no GC.** Orphan blobs from uncommitted values accumulate forever.
9. **Hash-format inconsistency.** Hash validation accepts uppercase hex, but the hasher emits lowercase. On Windows an uppercase id finds the file and then fails the integrity check. On case-sensitive filesystems it reports "not found".
10. **Stuck dirty flag.** Every `put` and `rm` sets a sticky dirty flag. If you `put` a key and then `rm` it, the working set equals HEAD again, so `commit` refuses with "Nothing to commit". It refuses *before* clearing the flag, so `checkout` stays blocked until a real change is committed or a rollback is run. mgit avoids this by computing "dirty" from content (stat + hash compare against the index), never from a sticky flag.

> **Good ideas to keep:** content addressing, the 2-char fan-out, deterministic sorted serialization, verify-on-read, the type tag inside the hashed bytes, and the rule that exceptions never cross the command boundary.

---

---

## Part 2: Design of mgit

### 2.1 Commands

| Group | Commands |
|---|---|
| Core | `init`, `add <paths>`, `rm [--cached] <paths>`, `status`, `commit -m <msg>`, `log [-n N]`, `branch [<name>] [-d <name>]`, `checkout <branch\|hash>`, `diff [--cached] [<a> <b>]`, `merge <branch>`, `merge --abort`, `reset (--soft\|--hard) <commit>` |
| Tools | `hash-object [-w] <file>`, `cat-file <hash>`, `write-tree`, `fsck`, `gc [--prune]` |
| Global flags | `-C <dir>` runs in another directory. `--stats` prints counters and timings to stderr after the command. |

Exit codes: `0` success, `1` user error (bad input, nothing to commit, refused checkout), `2` merge conflict, `128` fatal (not a repo, corrupt object, I/O failure).

### 2.2 On-disk layout

```
.mgit/
  HEAD                  "ref: refs/heads/main"  or  "<64-hex>"   (detached)
  config                author.name=... / author.email=...
  index                 text, one line per staged file (2.5)
  lock/                 exists only while a mutating command runs (2.4)
  refs/heads/<branch>   "<64-hex>"
  objects/ab/<62-hex>   one file per object (2.3)
  ORIG_HEAD             previous HEAD, saved by reset/merge
  MERGE_HEAD            the other branch's commit during a conflicted merge
  MERGE_CONFLICTS       conflicted paths, one per line
```

All formats are plain text except blob contents. You can debug everything with `cat`.

### 2.3 Objects and the object store

**Object id:** the SHA-256 of the full object file, written as 64 lowercase hex characters.

**Object file:** `"<type> <size>\0"` followed by the payload, **uncompressed**. The bytes on disk are exactly the bytes that are hashed, so verifying an object means re-hashing the file.

| Type | Payload |
|---|---|
| blob | Raw file bytes. |
| tree | One line per entry: `<mode> <type> <64-hex>\t<name>\n`, sorted by name (byte order). `mode` is `100644`, `100755` or `040000`. |
| commit | `tree <hex>`, then `parent <hex>` (zero or more lines), `author <name> <<email>>`, `date <unix-seconds> <±hhmm>`, a blank line, and the message. |

**Nested trees are the core scalability decision.** A directory is a tree, and a sub-directory is an entry pointing to another tree. Changing one file at depth *d* creates 1 new blob plus *d+1* new trees. Every other directory keeps its old hash and is **reused, not rewritten**. Two equal hashes mean the two subtrees are identical, so comparisons can skip them entirely.

**Store operations:**

| Operation | Behaviour |
|---|---|
| `put` | Compute the id. If `objects/ab/<rest>` already exists, stop (dedup). Otherwise write `objects/tmp-<random>` and rename it into place (all temp files live directly in `objects/`, so `gc` can find and clean them). A crash leaves at most a stray temp file. |
| `putFile` | Same, but streams the file in 64 KB chunks through SHA-256 into the temp file. Memory stays constant even for multi-GB files. The size is known up front from `file_size`. |
| `get` | Read the file, **re-hash and compare with the name**, parse the header. A mismatch throws `CorruptObject`. |
| `resolvePrefix` | A short hash (at least 4 characters) lists only `objects/ab/`. Two or more matches is an error. |
| Cache | An LRU cache of parsed **trees and commits** (4,096 entries per cache, one for trees and one for commits). Blobs are not cached, because they can be large and are read once. |

**Validation on parse:**

- Tree names must not be empty, `.`, `..` or `.mgit`, and must not contain `/`, `\`, tab, newline or NUL.
- Entries must be strictly sorted, with no duplicates.
- The author line must not contain `<`, `>` or a newline.
- A malformed object throws `CorruptObject` and never crashes.

### 2.4 Refs, HEAD and locking

- **Branch file:** `refs/heads/<name>` contains one hash.
- **HEAD:** `ref: refs/heads/<name>` or a bare hash (detached).
- **Writes:** temp file, then rename.
- **Branch names use a whitelist,** which is simpler and safer than a blacklist:
  - allowed characters are `[A-Za-z0-9._-]`, at most 100;
  - a name must not start with `-` or `.`, contain `..` or end in `.lock`;
  - a name is rejected if it matches an existing branch case-insensitively (Windows file names are case-insensitive).
- **One repo lock.** Every command that changes anything creates the directory `.mgit/lock`. `std::filesystem::create_directory` is atomic and returns `false` if the directory already exists, which gives a portable exclusive lock. An RAII guard removes it.
  - If the lock exists: "another mgit command is running (delete .mgit/lock if it crashed)", exit 1.
  - Read-only commands (`status`, `log`, `diff`, `cat-file`) do not lock.
- **Write order in every command:** objects, then index, then refs/HEAD **last**. A crash at any point leaves the old ref pointing to a complete old commit.
- **Rename caveat:** older MinGW builds fail to rename onto an existing file. `replaceFile()` catches that error, removes the target and renames again. That small non-atomic window is documented.

### 2.5 Index (staging area)

- **File format:** one line per staged file, sorted by path:

  ```
  <mode> <size> <mtime-ns> <64-hex>\t<path>
  ```

- **In memory:** a `std::vector<IndexEntry>` kept sorted by path. Lookup uses `std::lower_bound` (binary search, O(log n)). A batch `add` appends, sorts once and removes duplicates.
- **Why a sorted vector:**
  - it is cache-friendly;
  - the file is written in order with no extra sort;
  - directories are contiguous ranges, which write-tree needs (2.6).

  `std::map` would allocate one node per file. `unordered_map` has no order, so every tree build would need a sort.
- **Stat cache (the key to a fast `status`):**
  - If a file's `size` and `mtime` equal the index entry, it is treated as unchanged **without reading it**.
  - **Racy case:** a file edited in the same timestamp tick in which the index was written can look unchanged. Rule: if `entry.mtime >= mtime of the index file`, re-hash that file anyway.
- **Paths:** stored relative, UTF-8, separated by `/`. A path is rejected if it contains tab, newline, `..`, or a `.mgit` component, or if it points outside the repo.
- **Writes:** temp file, then rename, under the repo lock.

### 2.6 Working tree, ignore rules, write-tree

**Scanner:**

- Walks the directory recursively with `std::filesystem::directory_iterator`, using its own recursion so it controls the order and the pruning.
- Sorts each directory's children.
- Skips `.mgit/` and symlinks (with a warning).
- **Does not descend into ignored directories.** Skipping `build/` saves the whole subtree.

**`.mgitignore`:**

- One pattern per line. `#` starts a comment.
- A pattern containing `/` matches the full path; otherwise it matches the file name.
- A trailing `/` matches directories only.
- Wildcards `*` (any run of characters except `/`) and `?` (one character).
- **Matcher:** the classic two-pointer wildcard algorithm with backtracking to the last `*`. It is about 20 lines, and in practice linear.

**write-tree (index → nested trees):** a recursive function over a contiguous range of the sorted index.

```
buildTree(entries[lo..hi), prefix):
    for each group of entries sharing the next path component c:
        if the group is a single file  → add (mode, blob, id, c)
        else                           → id = buildTree(group, prefix + c + "/"); add (040000, tree, id, c)
    serialize the entries (already sorted), store.put(tree) → return id
```

Each entry is visited once per directory level, so the cost is O(n · depth). Because of dedup, unchanged directories produce existing ids and cost **no disk write**.

### 2.7 status

Three sources are compared:

- the HEAD tree, flattened into an `unordered_map<path, hash>` by DFS;
- the index;
- the scanned working tree.

| Comparison | Classification |
|---|---|
| HEAD vs index | Staged: new / modified / deleted |
| index vs working tree | Unstaged: modified / deleted. The stat cache is checked first; the file is re-hashed only if size or mtime differ. |
| working tree paths not in the index | Untracked |
| paths listed in `MERGE_CONFLICTS` | Conflicted |

**Cost:** O(n) map lookups + one `stat` per file + reading only the files whose stat changed. With `--porcelain`, each line is `<XY>\t<path>`: X is the staged code, Y the unstaged code (`A`, `M`, `D`, `?`, `U`, or a space).

### 2.8 commit, log, branch

**commit:**

- **Refusals:**
  - empty message;
  - unresolved conflicts;
  - nothing to commit: the new root tree hash equals HEAD's root tree hash and there is no `MERGE_HEAD` (a merge commit may have an unchanged tree). **This is an O(1) comparison thanks to the Merkle tree.**
- **Parents:** HEAD, plus MERGE_HEAD if it exists (then delete it).
- **Updates:** moves the current branch, or HEAD itself if detached.

**log:**

- A `std::priority_queue` of commits ordered by date (newest first), plus an `unordered_set` of visited hashes.
- Start from HEAD. Pop a commit, print it, push its unvisited parents.
- Merge histories print every commit exactly once, newest first.
- `-n N` stops after N commits, so it reads only about N commits, **not the whole history**.

**branch:**

- create at HEAD;
- list, sorted, with `*` marking the current branch;
- `-d` deletes, but refuses to delete the current branch.

### 2.9 Tree diff, checkout, reset

**Tree diff:** a recursive comparison of two trees. Both entry lists are sorted, so it is a two-pointer merge.

- Same name and same hash: **skip the whole subtree**.
- Name on one side only: added or deleted.
- Same name, different hash: if both are trees, recurse; if both are files, the file is modified; if one is a file and the other a tree, it is a delete of one side plus adds for every file of the other.
- **Result:** a list of `(path, A|M|D, oldId, newId)`.
- **Cost:** proportional to the changed paths times the depth, not to the repo size.

**checkout `<branch|hash>`:**

1. Resolve the target: branch name, then full hash, then unique short hash.
2. **Refuse if any tracked file has uncommitted changes** (status shows staged or unstaged changes). Also refuse if an untracked file sits where the target has a file. Nothing is written before these checks pass.
3. Compute `treeDiff(HEAD tree, target tree)`.
4. Apply deletions first (and remove directories that become empty), then write added and modified files. This order handles a file becoming a directory and the reverse.
5. Update the index entries for the changed paths, then save the index.
6. Write HEAD **last**. A branch target gives `ref:`; a hash target gives a detached HEAD with a warning.

**Cost:** proportional to the files that differ between the two commits.

**reset:**

- Save `ORIG_HEAD` first.
- `--soft` moves the current branch only.
- `--hard` forces the index and working tree to match the target (reusing checkout steps 3 to 5, without the refusal check), then moves the ref last.

### 2.10 Line diff and the diff command

**Algorithm:** the longest common subsequence (LCS) via a DP table, made scalable by trimming and a cap.

1. **Split** both files into lines, and compute `std::hash` of each line once. Comparisons are then integer compares, and the strings are checked only when the hashes are equal.
2. **Trim** the common prefix and suffix. Typical edits are local, so 10,000-line files with 5 edited lines leave a tiny middle section.
3. **LCS table** on the remaining `n × m` lines:
   - `dp[i][j] = a[i]==b[j] ? dp[i+1][j+1]+1 : max(dp[i+1][j], dp[i][j+1])`;
   - stored in one `std::vector<uint32_t>` of size `(n+1)(m+1)`;
   - backtrack to produce `keep`/`delete`/`insert` lines.
4. **Cap:** if `n × m > 4,000,000` cells (16 MB), output the middle as "all deleted, then all inserted". The diff is still correct, just not minimal. `--stats` reports when the cap triggered.
5. **Output:**
   - unified hunks `@@ -a,b +c,d @@` with 3 lines of context, merging hunks closer than 6 lines;
   - a NUL byte in the first 8 KB (8,192 bytes) prints `Binary files a/<path> and b/<path> differ`.

**Diff modes:**

| Command | Compares |
|---|---|
| `diff` | Working tree vs index |
| `diff --cached` | Index vs HEAD |
| `diff <a> <b>` | Two commits (tree diff, then a line diff per modified file) |

**Why not Myers:** it is faster on large, very different files, but much harder to get right. With trimming and the cap, the DP is fast for real edits, and the benchmark (Part 4) measures it. Myers is an optional extension *only if* the numbers show the DP is too slow.

### 2.11 Merge

**Merge base:** two BFS passes.

1. BFS from our commit, collecting every ancestor into an `unordered_set`.
2. BFS from their commit. The **first** commit found that is in the set is the merge base.

The cost is O(commits + parent links). Limitation: in rare criss-cross histories this may not pick the "best" base. That is documented, not solved.

**Merge flow:**

1. **Refuse** if there are uncommitted changes.
2. Compute the base.
   - base == theirs: "Already up to date".
   - base == ours: **fast-forward**, meaning a checkout of theirs plus moving our branch. No new commit.
3. Otherwise, flatten the base, ours and theirs trees into `unordered_map<path, id>` and decide each path in their union:

| base | ours | theirs | Result |
|---|---|---|---|
| X | X | Y | take Y |
| X | Y | X | keep Y |
| X | Y | Y | keep Y |
| X | Y | Z | **conflict** |
| – | Y | – | keep Y |
| – | – | Y | take Y |
| – | Y | Y | keep Y |
| – | Y | Z | **conflict** (add/add) |
| X | – | X | deleted |
| X | X | – | deleted |
| X | – | – | deleted |
| X | – | Y | **conflict** (delete/modify) |
| X | Y | – | **conflict** (modify/delete) |

4. **Conflicted text file:** write the whole file as:

   ```
   <<<<<<< ours
   (our version)
   =======
   (their version)
   >>>>>>> theirs
   ```

   - **Binary file:** keep ours and report it.
   - **Deleted side:** keep the remaining version and report it.
5. **No conflicts:** write the merged tree and a commit with **two parents**.
6. **Conflicts:** write `MERGE_HEAD`, `ORIG_HEAD` and `MERGE_CONFLICTS`, then exit 2. The user edits the files and runs `add` on each one (which removes it from `MERGE_CONFLICTS`), then `commit`.
7. **`merge --abort`:** `reset --hard ORIG_HEAD`, then delete the `MERGE_*` files.

**Why whole-file conflicts:** they are simple, always correct, and easy to test. Line-level merging (diff3) is an optional extension once everything else is done.

### 2.12 fsck and gc

**fsck:**

- Re-hashes every object and parses it.
- Checks that every tree entry, parent and ref points to an object that exists.
- Exits 1 if anything is wrong.

**gc:**

- **Mark:** iterative DFS (with an explicit stack) from every root: all refs, HEAD, ORIG_HEAD, MERGE_HEAD **and every index entry**. Staged files are not in any commit yet, but must not be deleted.
- **Report:** lists unreachable objects.
- **`--prune`:** deletes them, plus leftover `tmp-*` files. Objects modified in the last 10 minutes are skipped, so an `add` running at the same time is never broken.
- **Abort** if the mark phase finds a missing object.

### 2.13 Edge cases that must have tests

| Area | Case | Expected |
|---|---|---|
| Repo | Command run outside a repo / from a sub-folder | Exit 128 / finds `.mgit` by walking up |
| Repo | `init` twice | No-op message, exit 0 |
| Repo | Two mutating commands at once | The second fails on `.mgit/lock` |
| Files | Empty file, binary file, CRLF file | Stored byte-exact (no line-ending conversion) |
| Files | File larger than RAM | `add` streams with constant memory |
| Files | File ↔ directory swap between commits | Checkout deletes first, then writes |
| Files | Empty directory; symlink | Not tracked; skipped with a warning |
| Files | Unicode or space in a name | Round-trips correctly |
| Paths | `../x`, `.mgit/HEAD`, a tab or newline in a name | Rejected |
| Index | File edited within the same timestamp tick as `add` | Racy rule re-hashes it |
| Objects | Truncated or tampered object | `CorruptObject` on read; `fsck` reports it |
| Objects | Ambiguous short hash | Error listing the matches |
| Commit | No changes; empty message; first commit; detached HEAD | Refused; refused; no parent; allowed with a warning |
| Refs | Invalid name; case collision; delete the current branch; unknown branch | Refused, exit 1 |
| Checkout | Dirty tracked file; untracked file in the way | Refused, nothing written |
| Merge | Up to date; fast-forward; clean; each conflict row in 2.11; binary conflict; abort | As specified |
| Crash | Killed between writing objects and writing the ref | Old ref still valid; `gc` reports the orphans |

---

## Part 3: GitDB's git vs mgit

| Aspect | GitDB | mgit | Why it matters |
|---|---|---|---|
| What is versioned | In-memory key → value set, lost on exit unless committed | Real files in a folder | Usable on real projects |
| Hash | SHA-1 (40 hex) | SHA-256 (64 hex) | SHA-1 has practical collisions |
| Object format | Java `writeUTF` binary (64 KB string limit) | Plain text header + payload | No size limits, debuggable with `cat` |
| Tree | One flat tree with all keys | Nested trees | Storage per commit: O(all keys) → O(changed × depth) |
| Writes | Direct overwrite, no temp file | Temp file + rename, ref written last | Crash-safe |
| Concurrency | None | One repo lock | Two commands cannot corrupt state |
| Cache | None | LRU for trees and commits | Fewer disk reads in log, diff and merge |
| Staging | None | Sorted index with stat cache | Partial commits; `status` without re-reading files |
| "Dirty" check | Sticky flag, can get stuck | Computed from content | Always accurate |
| Branch names | Rejects only a few characters | Whitelist + case-collision check | No broken ref files on Windows |
| Detached HEAD | Only by editing files | `checkout <hash>` | Inspect old versions safely |
| Commit parents | 1 | 1 or 2 | Merges |
| Log | First-parent chain only | Priority queue + visited set | Correct with merges; `-n` stops early |
| Diff | Which keys changed | Line diff (LCS + trimming), unified hunks | Real content diffs |
| Checkout | Branch only; reloads everything | Branch or hash; writes only changed files | Cost follows the change, not repo size |
| Undo | Rollback commit; discards uncommitted work silently | `reset --soft/--hard` + `ORIG_HEAD`; checkout refuses when dirty | Explicit, recoverable |
| Merge | None | BFS merge base + 3-way per-file rules | Branches become useful |
| GC / integrity | None / verify on read | `gc` + `fsck` | Bounded storage, auditable repo |
| Measurement | None | `--stats` counters + benchmark tool | Performance is proven, not claimed |

---

## Part 4: Measurement

### 4.1 `--stats`

A single `Stats` struct of counters, plus a scoped `Timer`. With `--stats`, it prints to stderr after the command:

```
time_ms=42  objects_read=12  objects_written=4  bytes_hashed=8192
cache_hits=30  cache_misses=12  files_stat=10000  files_rehashed=1  diff_cap_hits=0
```

### 4.2 Counter targets

Counter targets are the scalability claims. They do not depend on machine speed.

| Scenario (10k files, depth 4) | Target |
|---|---|
| `status`, nothing changed | `files_rehashed == 0`, `objects_written == 0` |
| `status`, 1 file edited | `files_rehashed == 1` |
| `commit` after `add` of an edited `a/b/c/f.txt` | `objects_written == 5` (4 trees: root, `a`, `a/b`, `a/b/c` + 1 commit). The blob was written by `add`. |
| `commit` with nothing changed | Refused, `objects_written == 0` |
| `checkout` to a branch differing in 10 files | 10 files written; trees read only along changed paths |
| `log -n 20` on 10k commits | `objects_read <= ~25` |
| `diff` of a 20k-line file with 5 edited lines | `diff_cap_hits == 0`, under 50 ms |

### 4.3 Benchmark tool (`bench/mgit_bench`)

- Generates repos with N = 1k, 10k and 50k files (configurable depth and file size) and K commits.
- Runs every core command, collects wall time and counters, and prints a table plus CSV.
- Run it at each milestone. Commit the CSV, so performance regressions are visible.

### 4.4 Build and test

**Build:** CMake, C++17, `-Wall -Wextra -Wpedantic -Werror` (MSVC: `/W4 /WX`), plus a Debug build with AddressSanitizer and UndefinedBehaviorSanitizer.

**Unit tests:**

- A roughly 60-line `TEST_CASE`/`CHECK` framework, so there are no dependencies.
- **Reference checks for the algorithms:**
  - LCS diff vs brute force on small random inputs;
  - merge base on random histories: the result must be a common ancestor, and no other common ancestor may be a descendant of it;
  - write-tree followed by flatten must return the original index.

**End-to-end tests:** shell scripts run `mgit` commands and compare the output with expected files. Setting `MGIT_DATE` and `MGIT_AUTHOR_*` makes the hashes reproducible.

### 4.5 Source layout and dependency rule

```
src/
  main.cpp       cli/        (B)   argument parsing, command dispatch, exit codes
  util/          (A)               errors, Stats/Timer, fs helpers (replaceFile, RepoLock)
  object/        (A)               Sha256, ObjectId, Blob/Tree/Commit codecs
  store/         (A)               ObjectStore, LruCache, Fsck, Gc
  worktree/      (B)               Repo (init/discovery/config), Index, Scanner, Ignore, WriteTree, Status
  refs/          (C)               RefStore, branch name rules
  history/       (C)               Commit, Log, TreeDiff, Checkout, Reset
  diff/          (D)               LineDiff, UnifiedFormat, DiffCommand
  merge/         (D)               MergeBase, MergeTrees, MergeCommand
tests/  bench/
```

Dependency rule: `util ← object ← store ← {worktree, refs, diff} ← {history, merge} ← cli`. A lower layer never includes a higher one.

### 4.6 Advanced options (kept for the team to decide)

The earlier, more advanced design is kept in full in [ADVANCED_OPTIONS.md](ADVANCED_OPTIONS.md), with its own work split in [TEAM_PLAN_ADVANCED.md](TEAM_PLAN_ADVANCED.md).

Each simple choice below can be swapped for its advanced version independently, behind the same interface. Use the benchmark numbers to decide whether an upgrade is worth it.

| Area | Simple (default, this guide) | Advanced option | Where (ADVANCED_OPTIONS.md) | Consider it when… |
|---|---|---|---|---|
| Object storage | Uncompressed `header + payload` | Huffman compression per object, codec byte, raw fallback | §2.4, §2.9 | Repo size matters, or you want another DSA component |
| Object format | Text trees and commits | Binary trees (raw 32-byte hashes, NUL-terminated names) + generation numbers in commits | §2.3 | You want smaller trees and O(1) ancestry rejection |
| Locking | One repo-wide lock directory | Per-file lock files + compare-and-swap ref updates + platform layer (`CreateFileW` / `O_EXCL`, `MoveFileExW`) | §2.5 | You need finer-grained concurrency |
| Index | Text file, stat cache, simple racy rule | Binary format with checksum, racy-entry smudging, conflict flags | §2.6 | The index load time shows up in the bench at 50k+ files |
| Ignore rules | `*`, `?`, trailing `/`, two-pointer matcher | `**`, `!` negation, anchors; memoized DP matcher | §2.7 | You need full gitignore syntax |
| Status | HEAD flattened into a hash map | 3-way merge-join of sorted sequences | §2.7 | You want lower memory / a single linear pass |
| Log | Priority queue by date | Priority queue by (date, generation) | §2.8 | You add generation numbers |
| Merge base | Two BFS passes + hash set | Paint-down LCA with flags and a generation heap; handles criss-cross | §2.8 | Histories get deep or criss-cross |
| Line diff | LCS DP + trim + cap (4M cells) | Myers O(ND) with O(D²) trace, optional linear-space variant | §2.9 | `diff` is too slow in the bench, or the cap triggers often |
| Merge | Whole-file conflict markers | diff3 line-level merge, binary and file-mode rules | §2.9 | Whole-file conflicts are too coarse in practice |
| Checkout safety | Refuse if any tracked change | Refuse only if an *affected* path is dirty | §2.8 | Users find the strict rule annoying |
| Reset | `--soft`, `--hard` | Adds `--mixed` | §2.8 | Needed |
| GC | Simple mark-and-sweep, 10-minute grace | Same, plus a configurable grace period, reflog roots and generation checks in fsck | §2.9 | Needed |

Not planned in either design: packfiles / delta storage, rename detection, multi-threading.
