# mgit: Technical Guide

> A Git-style version-control system in C++17, console only, no third-party libraries, built by a team of 4.
> **Design rule: simple, standard data structures and algorithms, implemented correctly, scaled by structure, and proven with measurements.**
> This guide is the complete handbook. Everything needed to build, test, measure and explain the project is in here. The short checklist is [TEAM_PLAN.md](TEAM_PLAN.md). Optional advanced alternatives are in [ADVANCED_OPTIONS.md](ADVANCED_OPTIONS.md).

| Part | Contents |
|---|---|
| 0 | Principles |
| 1 | How GitDB's git works (the reference), with an audit |
| 2 | Design of mgit: formats, data structures, algorithms, edge cases |
| 3 | GitDB vs mgit comparison |
| 4 | Measurement: `--stats`, counter targets, benchmark, build, layout, advanced options |
| 5 | Getting started: toolchain, build commands, CMake template, skeleton |
| 6 | Command reference: exact output and exit codes |
| 7 | Implementation handbook: step-by-step instructions for every task |
| 8 | Worked example with real hashes (test vectors) |
| 9 | Team process: roles, hand-offs, milestones, rules, conventions |
| 10 | DSA summary for the report and the viva |
| 11 | Troubleshooting |
| 12 | Glossary |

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
| Core | `init`, `add <paths>`, `rm [--cached] <paths>`, `status [--porcelain]`, `commit -m <msg>`, `log [-n N] [--oneline]`, `branch [<name> [<rev>]] [-d <name>]`, `checkout <branch\|hash>`, `diff [--cached] [<a> <b>]`, `merge <branch>`, `merge --abort`, `reset (--soft\|--hard) <commit>` |
| Tools | `hash-object [-w] <file>`, `cat-file <hash>`, `write-tree`, `fsck`, `gc [--prune]` |
| Global flags | `-C <dir>` runs in another directory. `--stats` prints counters and timings to stderr after the command. |

Exit codes: `0` success, `1` user error (bad input, unknown revision, nothing to commit, refused checkout), `2` merge conflict, `128` fatal (not a repo, corrupt or missing object, I/O failure). Exit 1 and 2 print `error: <msg>`; exit 128 prints `fatal: <msg>`. Every message text is fixed in §6.1.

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
| commit | `tree <hex>`, then `parent <hex>` (zero or more lines), `author <name> <<email>>`, `date <unix-seconds> <±hhmm>`, a blank line, and the message followed by exactly one `\n`. A full example with real hashes is in Part 8. |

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
  - If the lock exists: `another mgit command is running (delete .mgit/lock if a previous run crashed)`, exit 1.
  - Read-only commands (`status`, `log`, `diff`, `cat-file`) do not lock.
- **Write order in every command:** objects, then index, then refs/HEAD **last**. A crash at any point leaves the old ref pointing to a complete old commit.
- **Rename caveat:** older MinGW builds fail to rename onto an existing file. `replaceFile()` catches that error, removes the target and renames again. That small non-atomic window is documented.

### 2.5 Index (staging area)

- **File format:** one line per staged file, sorted by path:

  ```
  <mode> <size> <mtime-ticks> <64-hex>\t<path>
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

**Cost:** O(n) map lookups + one `stat` per file + reading only the files whose stat changed. With `--porcelain`, each line is `<XY>\t<path>` (exact codes in §6.2).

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
- `--hard` calls `forceToTree` (§7.0): every target path whose file or index entry differs is rewritten, and every index path not in the target is deleted from disk and from the index. Untracked files are left alone. Then the ref moves last.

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
   - unified hunks `@@ -a,b +c,d @@` with 3 lines of context, merging two hunks when 6 or fewer unchanged lines separate them (exact format in §6.3);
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
2. BFS from their commit. A commit found in the set is a **candidate**; do not continue past it (its ancestors are common too, but older).
3. Drop every candidate that is an ancestor of another candidate. If several remain (a rare criss-cross history), pick the one with the latest commit time, ties broken by the smallest id.

The cost is O(commits + parent links), plus a few `isAncestor` checks among the candidates (usually 1).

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
7. **`merge --abort`:** `forceToTree` to the ORIG_HEAD tree, point the branch back at ORIG_HEAD, then `MergeState::clear`.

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
| `log -n 20` on 10k commits | `objects_read <= 25` |
| `diff` of a 20k-line file with 5 edited lines | `diff_cap_hits == 0` (time is recorded but informational: aim for under 50 ms) |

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
  store/         (A, C)            ObjectStore, LruCache, Fsck, Gc (A); TreeDiff, flattenTree (C)
  worktree/      (B)               Repo (init/discovery/config), Index, Scanner, Ignore, WriteTree, Status
  refs/          (C)               RefStore, branch name rules
  history/       (C)               Commit, Log, Checkout (applyTree, forceToTree), Reset
  diff/          (D)               LineDiff, UnifiedFormat, DiffCommand
  merge/         (D)               MergeBase, MergeTrees, MergeState, MergeCommand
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

---

## Part 5: Getting started

### 5.1 Toolchain

| Platform | Install | Notes |
|---|---|---|
| Windows (option 1) | Visual Studio 2022 with "Desktop development with C++" (includes CMake) | AddressSanitizer via `/fsanitize=address`; no UBSan |
| Windows (option 2) | MSYS2 **UCRT64** shell: `pacman -S mingw-w64-ucrt-x86_64-gcc mingw-w64-ucrt-x86_64-cmake mingw-w64-ucrt-x86_64-ninja` | No sanitizers on MinGW; run sanitizer builds in WSL |
| Linux / WSL | `sudo apt install g++ cmake ninja-build` | Full ASan + UBSan |

**Minimum versions:** C++17, CMake 3.20, GCC 9, Clang 10 or MSVC 2019. GCC 8 needs `-lstdc++fs`, so require at least GCC 9.

Bash is needed for the end-to-end tests. On Windows, Git Bash is enough.

### 5.2 Build commands

```sh
cmake -S . -B build -DCMAKE_BUILD_TYPE=Release        # configure once
cmake --build build -j                                 # build
ctest --test-dir build --output-on-failure             # unit + e2e tests
cmake -S . -B build-debug -DCMAKE_BUILD_TYPE=Debug -DMGIT_SANITIZE=ON   # sanitizer build (Linux/WSL)
./build/mgit_bench --files 10000                       # benchmark
```

### 5.3 `CMakeLists.txt` template

```cmake
cmake_minimum_required(VERSION 3.20)
project(mgit CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
option(MGIT_SANITIZE "Build with ASan + UBSan" OFF)

file(GLOB_RECURSE MGIT_LIB_SOURCES CONFIGURE_DEPENDS src/*.cpp)
list(REMOVE_ITEM MGIT_LIB_SOURCES ${CMAKE_SOURCE_DIR}/src/main.cpp)
add_library(mgit_core STATIC ${MGIT_LIB_SOURCES})
target_include_directories(mgit_core PUBLIC src)

if(MSVC)
  target_compile_options(mgit_core PUBLIC /W4 /WX /utf-8 /permissive-)
else()
  target_compile_options(mgit_core PUBLIC -Wall -Wextra -Wpedantic -Werror)
  if(MGIT_SANITIZE)
    target_compile_options(mgit_core PUBLIC -fsanitize=address,undefined -fno-omit-frame-pointer)
    target_link_options(mgit_core PUBLIC -fsanitize=address,undefined)
  endif()
endif()

add_executable(mgit src/main.cpp)
target_link_libraries(mgit PRIVATE mgit_core)

file(GLOB MGIT_TEST_SOURCES CONFIGURE_DEPENDS tests/unit/*.cpp)
add_executable(mgit_tests ${MGIT_TEST_SOURCES})
target_link_libraries(mgit_tests PRIVATE mgit_core)

add_executable(mgit_bench bench/mgit_bench.cpp)
target_link_libraries(mgit_bench PRIVATE mgit_core)

find_program(BASH_EXECUTABLE bash REQUIRED)   # Windows: put Git Bash before WSL in PATH
enable_testing()
add_test(NAME unit COMMAND mgit_tests)
add_test(NAME e2e COMMAND ${CMAKE_COMMAND} -E env MGIT_BIN=$<TARGET_FILE:mgit>
         ${BASH_EXECUTABLE} ${CMAKE_SOURCE_DIR}/tests/e2e/run.sh)
```

### 5.4 Repository skeleton

```
mgit/
  CMakeLists.txt
  .gitignore           build*/
  .gitattributes       * text=auto eol=lf
                       tests/e2e/** -text        (golden files must stay byte-exact)
  src/
    main.cpp
    util/  object/  store/  worktree/  refs/  history/  diff/  merge/  cli/
  tests/
    test.hpp           unit-test framework + TempDir (C0)
    unit/main.cpp      the test runner's main()
    unit/*_test.cpp
    e2e/run.sh  e2e/run.ps1  e2e/<case>/cmds.txt  e2e/<case>/expected.txt
  bench/
    mgit_bench.cpp
    results/*.csv
```

### 5.5 Day 1

1. One member creates the repo with the skeleton above, the CMake template and empty headers. Push it.
2. Everyone clones it, builds it, and checks that `ctest` runs.
3. The team agrees on the shared headers in §7.1 and merges them.
4. Each member creates a branch for their first task and starts.

---

## Part 6: Command reference (exact behaviour and output)

**General rules:**

- Short ids are the first 7 hex characters.
- Results go to stdout. Errors go to stderr as `error: <msg>` (exit 1) or `fatal: <msg>` (exit 128).
- Merge conflicts exit with code 2.
- Paths in output are repo-relative and use `/`.
- Lists are sorted by path or name.

| Command | Success output | Notes / failure cases |
|---|---|---|
| `mgit init` | `Initialized empty mgit repository in <abs>/.mgit` | Already a repo: `Already initialized: <abs>/.mgit`, exit 0 |
| `mgit add <path>...` | *(nothing)* | Outside the repo, `..`, `.mgit`, or a missing untracked path → exit 1 |
| `mgit rm [--cached] <path>...` | *(nothing)* | Path not tracked → exit 1 |
| `mgit status` | See below | `--porcelain`: `XY<TAB>path` per line |
| `mgit commit -m <msg>` | `[main 1a2b3c4] <first line>` | Nothing to commit / empty message / unresolved conflicts → exit 1. Detached: `[detached 1a2b3c4] …` plus a warning |
| `mgit log [-n N] [--oneline]` | See below | No commits: `no commits yet`, exit 0 |
| `mgit branch` | `* main` / `  dev` (one per line) | |
| `mgit branch <name> [<rev>]` | `Created branch <name>` | Invalid name, collision, or no commits → exit 1 |
| `mgit branch -d <name>` | `Deleted branch <name>` | Current or unknown branch → exit 1 |
| `mgit checkout <branch>` | `Switched to branch '<name>'` | Dirty tree / untracked file in the way → exit 1, lists the files |
| `mgit checkout <hash>` | `HEAD is now at 1a2b3c4 (detached)` | Unknown or ambiguous revision → exit 1 |
| `mgit diff [--cached] [<a> <b>]` | Unified diff (§2.10) | No differences: no output. Always exit 0 |
| `mgit merge <branch>` | `Already up to date.` / `Fast-forward 1a2b3c4..5d6e7f8` / `Merge made: [main 9a8b7c6] Merge branch '<name>'` | Conflicts: one `CONFLICT (<kind>): <path>` line per path, then `Automatic merge failed; fix conflicts, add the files, then commit.`, exit 2. Kinds: `content`, `add/add`, `modify/delete`, `delete/modify`, `binary` |
| `mgit merge --abort` | `Merge aborted.` | No merge in progress → exit 1 |
| `mgit reset --soft\|--hard <rev>` | `HEAD is now at 1a2b3c4` | |
| `mgit hash-object [-w] <file>` | `<64-hex>` | |
| `mgit cat-file <rev>` | Line 1: the type. Then the payload, exactly as stored | |
| `mgit write-tree` | `<64-hex>` | |
| `mgit fsck` | `ok` | Otherwise one line per problem (`corrupt <id>`, `missing <id> (referenced by <id>)`), exit 1 |
| `mgit gc [--prune]` | `unreachable: N objects (B bytes)` / `removed N objects (B bytes)` | Missing object found during mark → exit 1, nothing deleted |
| any `--stats` | One extra stderr line: `time_ms=… objects_read=… …` (§4.1) | Printed even when the command fails |

**`status` (human format):**

```
On branch main                        (or: HEAD detached at 1a2b3c4)
Changes to be committed:
  new file:   a.txt
  modified:   b.txt
  deleted:    c.txt
Changes not staged for commit:
  modified:   d.txt
  deleted:    e.txt
Untracked files:
  f.txt
Unmerged paths:
  g.txt
```

- Empty sections are omitted.
- If every section is empty, the output is `On branch main` followed by `nothing to commit, working tree clean`.

**`log` (default format):** one block per commit, separated by a blank line.

```
commit <64-hex>
Merge: 1a2b3c4 5d6e7f8                (only for merge commits)
Author: Ada Lovelace <ada@example.com>
Date:   2023-11-14 22:13:20 +0000      (in the commit's own offset)

    first commit
```

`--oneline` prints `1a2b3c4 first commit`.

### 6.1 Exact error and warning messages

Part 6 is the authority for anything printed; §7.0 and §7.1 are the authority for interfaces. E2E tests compare these strings exactly, so copy them as written. `<p>` is a repo-relative path, `<rev>` is what the user typed, `<id>` is a full id, and `<short>` is 7 hex characters. The `error: ` / `fatal: ` prefix is added by `main()` (B0); the thrown message is the text after it. E2E tests never pass `--stats`, because its line is timing-dependent.

| Situation | Exact stderr line | Exit |
|---|---|---|
| No `.mgit` found from cwd upward | `fatal: not an mgit repository (or any parent up to /)` | 128 |
| Lock already held | `error: another mgit command is running (delete .mgit/lock if a previous run crashed)` | 1 |
| Unknown command | `error: unknown command '<cmd>' (run 'mgit' for usage)` | 1 |
| Unknown option / missing argument | `error: unknown option '<opt>'` / `error: missing argument for '<cmd>'` | 1 |
| Revision not found | `error: unknown revision '<rev>'` | 1 |
| Short hash matches several objects | `error: ambiguous revision '<rev>': <short1> <short2> ...` (sorted, at most 10) | 1 |
| Path outside repo, contains `..`, or inside `.mgit` | `error: invalid path '<p>'` | 1 |
| File/directory collision in the index | `error: '<p>' conflicts with tracked path '<other>'` | 1 |
| `add` of a path that is neither on disk nor tracked | `error: pathspec '<p>' did not match any files` | 1 |
| `rm` of an untracked path | `error: '<p>' is not tracked` | 1 |
| `rm` of a file with local changes | `error: '<p>' has local changes (use --cached to keep the file)` | 1 |
| File changed size while being hashed | `error: '<p>' changed while being read, try again` | 1 |
| No author configured | `error: set author.name and author.email in .mgit/config` | 1 |
| Empty commit message | `error: empty commit message` | 1 |
| Commit while conflicts remain | `error: unresolved conflicts in: <p1> <p2> ...` | 1 |
| Nothing staged | `error: nothing to commit` | 1 |
| Bad branch name | `error: invalid branch name '<name>'` | 1 |
| Branch exists | `error: branch '<name>' already exists` | 1 |
| Branch before first commit | `error: no commits yet` | 1 |
| Delete current / unknown branch | `error: cannot delete the current branch '<name>'` / `error: branch '<name>' not found` | 1 |
| Checkout with tracked changes | `error: local changes would be overwritten:` then one line per path `  <p>` | 1 |
| Checkout over an untracked file | `error: untracked file would be overwritten:` then one line per path `  <p>` | 1 |
| Merge with tracked changes | `error: commit or reset your changes before merging` | 1 |
| Merge while a merge is in progress | `error: a merge is in progress (commit it or run 'mgit merge --abort')` | 1 |
| Merge on detached HEAD | `error: cannot merge on a detached HEAD` | 1 |
| No merge base | `error: refusing to merge unrelated histories` | 1 |
| `merge --abort` with nothing to abort | `error: no merge in progress` | 1 |
| Object file missing | `fatal: missing object <id>` | 128 |
| Hash or header mismatch, bad format | `fatal: corrupt object <id>` | 128 |
| Index unparseable | `fatal: index file corrupt (delete .mgit/index and run 'mgit reset --hard HEAD')` | 128 |
| Symlink found during scan (skipped) | `warning: skipping symlink '<p>'` (exit code unaffected) | – |
| Unreadable directory during scan (skipped) | `warning: cannot read directory '<p>'` (exit code unaffected) | – |

### 6.2 `status --porcelain` codes

One line per path, sorted by path: `<X><Y>\t<p>`.

| X (index vs HEAD) | Y (working tree vs index) | Meaning |
|---|---|---|
| `A` | space or `M`/`D` | new file staged |
| `M` | space or `M`/`D` | modification staged |
| `D` | space | deletion staged |
| space | `M` | modified, not staged |
| space | `D` | deleted, not staged |
| `?` | `?` | untracked (never combined with other codes) |
| `U` | `U` | listed in `MERGE_CONFLICTS` (overrides every other code) |

A clean repo prints nothing. Ignored files never appear.

### 6.3 Unified diff format

For each changed file, sorted by path:

```
diff --mgit a/<p> b/<p>
--- a/<p>                (or: --- /dev/null    when the file is added)
+++ b/<p>                (or: +++ /dev/null    when the file is deleted)
@@ -<l1>,<n1> +<l2>,<n2> @@
 context line
-removed line
+added line
\ No newline at end of file
```

- Hunks have 3 lines of context on each side. Two hunks merge into one when 6 or fewer unchanged lines separate them.
- `l` is the 1-based first line of the hunk. `n` is its line count; `,<n>` is printed even when it is 1. A side with no lines prints `<l>,0`, with `l` being the line *before* the hunk (0 for an empty file).
- `\ No newline at end of file` follows the last line of the side that lacks it (directly after a `-` line for the old side, after a `+` or context line for the new side).
- Binary files (a NUL byte in the first 8,192 bytes of either side) print only `Binary files a/<p> and b/<p> differ` after the `diff --mgit` line.
- A mode-only change prints `diff --mgit a/<p> b/<p>` then `old mode 100644` / `new mode 100755`, with no hunks.
- When the line-diff cap is hit (§2.10), print the whole old file as `-` lines and the whole new file as `+` lines in one hunk.

---

## Part 7: Implementation handbook (per task)

Step-by-step build instructions for every task in [TEAM_PLAN.md](TEAM_PLAN.md). Each task lists files, steps, edge cases, tests and a "done when" check. Design reasons are in Part 2; exact output is in Part 6; test vectors are in Part 8.

### 7.0 Integration contract

Every function one role calls in another role's code is declared below or in §7.1. If two parts of this guide disagree: **Part 6 wins for anything printed, §7.0/§7.1 win for signatures**, and Part 2 explains the why. Anything not listed here is private to its owner and may change freely.

**Layering (who may include whom):** `util` ← `object` ← `store` ← `refs` / `worktree` ← `history` / `diff` ← `merge` ← `cli`. A lower layer never includes a higher one. `store/tree_diff` (C) lives in `store/` so that `worktree` (status) and `diff` can use it.

```cpp
// worktree/scanner.hpp, worktree/ignore.hpp (B)
struct ScannedFile { std::string path; uint64_t size; int64_t mtimeNs; bool executable; };
class Ignore { public:
  static Ignore load(const std::filesystem::path& ignoreFile);         // missing file = no rules
  bool ignored(std::string_view relPath, bool isDir) const; };
std::vector<ScannedFile> scan(const Repo&, const Ignore&, std::string_view subdir = "");  // sorted by path

// worktree/index.hpp (B), additions to §7.1
//   int64_t Index::fileMtime() const;                 // mtime ticks of .mgit/index when loaded (racy rule)
//   void    Index::mergeBatch(std::vector<IndexEntry>); // sort + one-pass merge, later entries win
bool isUnchanged(const Repo&, const IndexEntry&, int64_t indexMtime);   // stat, re-hash only when needed

// worktree/write_tree.hpp (B)
ObjectId writeTree(ObjectStore&, const Index&);       // nested trees, bottom-up

// worktree/status.hpp (B)
struct StatusEntry { std::string path; char staged; char unstaged; };  // codes of §6.2; ' ' = none
struct Status {
  std::vector<StatusEntry> tracked;                   // sorted; at least one code is not ' '
  std::vector<std::string> untracked, conflicted;     // sorted
  bool trackedChanges() const { return !tracked.empty(); } };
Status computeStatus(Repo&, const Index&, const ObjectId& headTree);   // "" = no commits

// cli/command.hpp (B)
struct ParsedArgs { std::vector<std::string> positional; std::set<std::string> flags;
                    std::map<std::string, std::string> options; bool stats = false; };
using CommandFn = int (*)(const ParsedArgs&);         // returns the exit code; throws Error on failure
void registerCommand(const std::string& name, CommandFn fn, const std::string& usage);

// util/stats.hpp (A), addition
void printStats(std::ostream&, double ms);            // the one --stats line of §4.1

// refs/ref_store.hpp (C), additions: ORIG_HEAD and MERGE_HEAD
//   std::optional<ObjectId> RefStore::special(std::string_view name) const;   // reads .mgit/<name>
//   void RefStore::setSpecial(std::string_view name, const ObjectId&);
//   void RefStore::clearSpecial(std::string_view name);

// history/checkout.hpp (C), addition
void forceToTree(Repo&, Index&, const ObjectId& toTree);
//   1. target = flattenTree(toTree)
//   2. for each index path not in target: delete the file (if present) and the entry
//   3. for each target path whose index id differs, or whose file is missing or !isUnchanged:
//        write the blob (temp file + rename, exec bit), upsert the entry with a fresh stat
//   4. Index::save. Untracked files are never touched. Caller holds RepoLock.

// store/fsck.hpp, store/gc.hpp (A): roots are collected by the cli layer, not by store/
struct GcResult { uint64_t unreachable = 0, bytes = 0; bool removed = false; };
int      runFsck(ObjectStore&, const std::vector<ObjectId>& roots, std::ostream& out);  // returns exit code
GcResult runGc(ObjectStore&, const std::vector<ObjectId>& roots, bool prune);
//   roots = every branch, HEAD, ORIG_HEAD, MERGE_HEAD (when present), every index entry id

// merge/merge_state.hpp (D): the only code that writes MERGE_HEAD / MERGE_CONFLICTS
namespace MergeState {
  bool inProgress(const Repo&);                                       // MERGE_HEAD exists
  void begin(Repo&, const ObjectId& theirs, const std::vector<std::string>& conflictPaths);
  std::vector<std::string> conflicts(const Repo&);                    // sorted
  void resolve(Repo&, std::string_view path);                         // drop one path (called by add)
  void clear(Repo&); }                                                // delete both files

// tests/test.hpp (C)
class TempDir { public: TempDir(); ~TempDir(); const std::filesystem::path& path() const; };
```

`hasUncommittedChanges(repo, index, headTree)` in §7.1 is simply `computeStatus(repo, index, headTree).trackedChanges()`.

**`RepoLock` applies to** every command that writes anything: `add`, `rm`, `commit`, `branch` (create or delete), `checkout`, `reset`, `merge`, `hash-object -w`, `write-tree`, and `gc --prune`. Read-only commands (`status`, `log`, `diff`, `cat-file`, `fsck`, `gc` without `--prune`) take no lock.

### 7.1 Shared headers (write together in week 1)

Write these headers together **before any `.cpp`**. After week 1, changing one needs agreement from everyone who uses it.

```cpp
// util/error.hpp (A): every error carries its exit code; main() catches Error once
struct Error : std::runtime_error { int exitCode; Error(std::string msg, int code); };
struct UserError     : Error { explicit UserError(std::string m)     : Error(std::move(m), 1)   {} };
struct MergeConflict : Error { explicit MergeConflict(std::string m) : Error(std::move(m), 2)   {} };
struct NotARepo      : Error { explicit NotARepo(std::string m)      : Error(std::move(m), 128) {} };
struct CorruptObject : Error { explicit CorruptObject(std::string m) : Error(std::move(m), 128) {} };
struct IoError       : Error { explicit IoError(std::string m)       : Error(std::move(m), 128) {} };

// util/stats.hpp (A)
struct Stats { uint64_t objectsRead=0, objectsWritten=0, bytesHashed=0, cacheHits=0, cacheMisses=0,
                        filesStat=0, filesRehashed=0, diffCapHits=0; };
Stats& stats();                       // one global instance
class Timer { public: Timer(); double ms() const; };

// util/fs.hpp (A)
std::string readFile(const std::filesystem::path&);
void writeFileAtomic(const std::filesystem::path& dst, std::string_view data,
                     const std::filesystem::path& tmpDir = {});            // tmpDir/tmp-* + replaceFile
void replaceFile(const std::filesystem::path& tmp, const std::filesystem::path& dst);
class RepoLock { public: explicit RepoLock(const std::filesystem::path& mgitDir); ~RepoLock(); };

// object/objects.hpp (A)
using ObjectId = std::string;         // 64 lowercase hex chars
struct TreeEntry { std::string mode; std::string type; ObjectId id; std::string name; };  // mode "100644"/"100755"/"040000"
struct Tree      { std::vector<TreeEntry> entries; };                                    // sorted by name
struct Commit    { ObjectId tree; std::vector<ObjectId> parents; std::string author;     // "Name <email>"
                   int64_t time; std::string tz; std::string message; };

// store/object_store.hpp (A)
class ObjectStore {
public:
  explicit ObjectStore(std::filesystem::path objectsDir);
  ObjectId putBlob(std::string_view data);
  ObjectId putFile(const std::filesystem::path& file);    // streaming
  ObjectId putTree(const Tree&);
  ObjectId putCommit(const Commit&);
  std::string getBlob(const ObjectId&);
  Tree        getTree(const ObjectId&);
  Commit      getCommit(const ObjectId&);
  std::string typeOf(const ObjectId&);
  bool        exists(const ObjectId&) const;
  std::optional<ObjectId> resolvePrefix(std::string_view hexPrefix) const;   // nullopt = none; throws UserError if ambiguous
  void        forEach(const std::function<void(const ObjectId&)>&) const;
};

// worktree/repo.hpp (B)
struct Repo { std::filesystem::path root, mgitDir; ObjectStore store;
              static Repo discover(std::filesystem::path start); static Repo init(std::filesystem::path dir);
              std::string author() const; std::pair<int64_t,std::string> now() const; };

// worktree/index.hpp (B)
struct IndexEntry { std::string mode; uint64_t size; int64_t mtimeNs; ObjectId id; std::string path; };
class Index { public:
  static Index load(const Repo&);  void save(const Repo&) const;
  const IndexEntry* find(std::string_view path) const;      // binary search
  void upsert(IndexEntry);  bool remove(std::string_view path);
  const std::vector<IndexEntry>& entries() const; };       // sorted by path
ObjectId writeTree(ObjectStore&, const Index&);           // declared in worktree/write_tree.hpp

// refs/ref_store.hpp (C)
struct Head { bool detached; std::string branch; ObjectId id; };   // id empty = no commits yet
class RefStore { public:
  explicit RefStore(const Repo&);
  Head head() const;  ObjectId headCommit() const;               // "" if none
  std::optional<ObjectId> resolve(std::string_view rev) const;   // branch | full hash | short hash | "HEAD"
  void setBranch(const std::string& name, const ObjectId&);  void deleteBranch(const std::string& name);
  void setHead(const Head&);  std::vector<std::string> branches() const;
  static void validateBranchName(const std::string& name, const std::vector<std::string>& existing); };

// store/tree_diff.hpp (C): lives in store/ so worktree/ and diff/ may use it
struct Change { std::string path; char kind; ObjectId oldId, newId; std::string oldMode, newMode; };  // kind 'A','M','D'
std::vector<Change> diffTrees(ObjectStore&, const ObjectId& a, const ObjectId& b);   // "" = empty tree
std::unordered_map<std::string, ObjectId> flattenTree(ObjectStore&, const ObjectId& tree);

// history/checkout.hpp (C)
void applyTree(Repo&, Index&, const ObjectId& fromTree, const ObjectId& toTree);   // checkout and fast-forward merge (after the clean check)
bool hasUncommittedChanges(Repo&, const Index&, const ObjectId& headTree);         // = computeStatus(...).trackedChanges()

// diff/line_diff.hpp (D)
enum class Op { Keep, Del, Ins };
struct DiffLine { Op op; std::string_view text; };
struct LineDiff { std::vector<DiffLine> lines; bool aMissingFinalNewline = false, bMissingFinalNewline = false; };
LineDiff diffLines(std::string_view a, std::string_view b);
std::string formatUnified(const LineDiff&, const std::string& pathA, const std::string& pathB);   // "" path = /dev/null

// merge/merge_base.hpp (D)
std::optional<ObjectId> mergeBase(ObjectStore&, const ObjectId& a, const ObjectId& b);
```

**End of week 1 check:** the project builds, `mgit` with no arguments prints usage, `ctest` runs, and the A0 utility tests pass. The additional interfaces in §7.0 are part of the same agreement.


### 7.2 Role A: Hashing and storage

#### A0: Project skeleton and utilities (2 pts, week 1)
1. Create `CMakeLists.txt`:
   - C++17, executables `mgit`, `mgit_tests` and `mgit_bench`;
   - warnings `-Wall -Wextra -Wpedantic -Werror` (MSVC: `/W4 /WX`);
   - an `MGIT_SANITIZE` option that adds `-fsanitize=address,undefined` on GCC/Clang (use it with Debug builds; template in §5.3).
2. Implement `util/error.hpp`, `util/stats.{hpp,cpp}` and `util/fs.{hpp,cpp}`:
   - `writeFileAtomic(dst, data, tmpDir)`: write to `tmpDir/tmp-<random>` (default: the directory of `dst`; the object store passes `objects/`), flush, close, then `replaceFile`.
   - `replaceFile`: call `std::filesystem::rename(tmp, dst)`. If it throws and `dst` exists (older MinGW), `remove(dst)`, then rename again.
   - `RepoLock`: `std::filesystem::create_directory(mgitDir/"lock")`. If it returns `false`, throw `UserError("another mgit command is running (delete .mgit/lock if a previous run crashed)")`. The destructor calls `remove(mgitDir/"lock")`.
   - `Timer`: `std::chrono::steady_clock`.

**Done when:** the project builds with zero warnings on Windows and Linux, and `writeFileAtomic` leaves no temp file behind after it succeeds.

#### A1: SHA-256 (5 pts, weeks 1–2)
Files: `object/sha256.{hpp,cpp}`. Interface: `class Sha256 { void update(const void*, size_t); std::string hexDigest(); }`, plus `std::string sha256Hex(std::string_view)`.
1. Implement FIPS 180-4:
   - eight 32-bit state words, the 64 round constants;
   - a 64-byte block buffer, the message schedule `W[64]`, the compression loop;
   - padding: `0x80`, then zeros, then the 64-bit big-endian bit length.
2. `update` may be called any number of times with any chunk size. Buffer partial blocks.
3. Add `bytesHashed` to `stats()`.

**Tests:**

- `""` → `e3b0c442…b855`
- `"abc"` → `ba7816bf…15ad`
- 1,000,000 × `'a'` → `cdc76e5c…c7112cd0`
- Input fed in one call must give the same hash as input fed in random chunk sizes.
- Lengths 55, 56, 63, 64 and 65 (padding edge cases).

**Done when:** all vectors pass, and hashing 100 MB takes under about 1 s in Release (record the number in the bench).

#### A2: Object formats (4 pts, week 2)
Files: `object/objects.{hpp,cpp}`. Formats are in §2.3.
1. `serializeTree(const Tree&)`:
   - one line per entry, `mode SP type SP id TAB name LF`;
   - **sort entries by name** before writing, so equal content always gives an equal hash.
2. `parseTree(std::string_view)`: split by line and validate:
   - mode is one of the 3 allowed values;
   - type is `blob` or `tree` and matches the mode;
   - the id is 64 lowercase hex characters;
   - the name is not empty, `.`, `..` or `.mgit`, and contains no `/`, `\`, tab, LF or NUL;
   - names are strictly increasing.

   Any violation throws `CorruptObject`.
3. `serializeCommit` / `parseCommit`:
   - headers in a fixed order: `tree`, `parent`×N, `author`, `date <time> <tz>`;
   - a blank line, then the message (which may span several lines), followed by exactly one `\n` (see Part 8);
   - reject `<`, `>` or LF inside the author name or email. (An empty message is refused by C2 `commit`, not by the codec.)
4. `wrapObject(type, payload)` returns `type + " " + to_string(size) + '\0' + payload`. `unwrapObject(bytes)` checks that the header size equals the payload size.

**Tests:**

- Round-trip trees and commits (0, 1 and 2 parents; multi-line message).
- Every invalid case above throws.
- Random garbage input never crashes (run 10k random buffers under ASan).

#### A3: Object store (6 pts, weeks 2–3)
Files: `store/object_store.{hpp,cpp}`. Deliver `putBlob`/`getBlob` first (week 2): everyone's unit tests use a real `ObjectStore` inside a `TempDir` (C0). There is no separate in-memory store.
1. Path of id `abcd…`: `objects/ab/cd…`.
2. `putBlob`, `putTree`, `putCommit`:
   1. `bytes = wrapObject(...)`, `id = sha256Hex(bytes)`.
   2. If `exists(id)`, return `id` (dedup).
   3. Otherwise `create_directories(objects/ab)`, then `writeFileAtomic(path, bytes, objectsDir)`, so the temp file is `objects/tmp-*`.
   4. `++objectsWritten`.
3. `putFile(file)`, streaming with constant memory:
   1. `create_directories(objects/)` if missing. `size = file_size(file)`. Write the header `"blob <size>\0"` into the hasher **and** into the temp file `objects/tmp-<random>`.
   2. Loop: read 64 KB, `hasher.update(chunk)`, write the chunk to the temp file.
   3. If the number of bytes read differs from `size` (the file changed while being read), delete the temp file and throw `UserError`.
   4. If the object already exists, delete the temp file; otherwise `create_directories(objects/ab)`, `replaceFile(temp, final)` and `++objectsWritten`.
4. `get*`:
   1. Read the file. Missing → `CorruptObject("missing object <id>")` (exit 128). User input is always resolved with `resolve()` first, so a missing object here means a damaged repo.
   2. **`sha256Hex(bytes) != id` → `CorruptObject`.**
   3. `unwrapObject`; check the type; parse.
   4. `++objectsRead`.
5. `resolvePrefix(p)`:
   - require 4–63 lowercase hex characters (64 characters is a full id: just check `exists`);
   - list `objects/<p[0..2]>/` and collect names starting with `p[2..]`;
   - 0 matches → `std::nullopt` (the caller prints `unknown revision`); 2 or more → `UserError` with the ambiguous-revision text from §6.1.
6. `forEach`: iterate the fan-out directories, skipping `tmp-*`.

**Tests:**

- put/get round-trip.
- Putting the same content twice writes only once (`objectsWritten == 1`).
- Flipping one byte in an object file makes `get` throw `CorruptObject`.
- A truncated file → `CorruptObject`.
- A 200 MB `putFile` keeps peak memory low (check in Task Manager or `/usr/bin/time`).
- Ambiguous and unknown prefixes.
- A leftover `tmp-*` file is ignored by `forEach`.

#### A4: LRU cache and `--stats` output (3 pts, weeks 4–5)
Files: `store/lru_cache.hpp` (a template), wired into `ObjectStore`.
1. `LruCache<K,V>`:
   - `std::list<std::pair<K,V>>` (front = most recent) + `std::unordered_map<K, list::iterator>`;
   - `get` moves the hit to the front; `put` inserts at the front and evicts from the back when over capacity;
   - both are O(1).
2. `ObjectStore` keeps `LruCache<ObjectId, Tree>` and `LruCache<ObjectId, Commit>` (capacity 4,096 each). `getTree`/`getCommit` check the cache first, counting `cacheHits` and `cacheMisses`. Blobs are never cached.
3. Print stats: a function `printStats(std::ostream&)` outputs one line of `key=value` for every counter, plus `time_ms` (B0 calls it when `--stats` is passed).

**Tests:**

- Eviction order (capacity 2: put a, b, get a, put c → b is evicted).
- The hit/miss counters are correct.
- `log -n 20` twice: the second run has cache hits.

#### A5: fsck and gc (3 pts, weeks 6–7)
Files: `store/fsck.{hpp,cpp}`, `store/gc.{hpp,cpp}`. Commands `fsck` and `gc [--prune]`.
1. `fsck`:
   - `forEach` id: `get` it (this verifies the hash and parses it);
   - for trees, check every entry id exists; for commits, check the tree and parents exist;
   - check every ref and HEAD points to an existing commit;
   - print each problem; exit 1 if there were any, otherwise print `ok`.
2. `gc` mark phase:
   - start an explicit `std::vector<ObjectId>` stack with: every branch, HEAD, ORIG_HEAD, MERGE_HEAD (when present), **and every index entry id**;
   - pop an id; if it is not yet in `std::unordered_set marked`, mark it and push its children (a commit's tree and parents; a tree's entries);
   - a missing object → abort without deleting anything.
3. Sweep:
   - list every object not in `marked`;
   - with `--prune`, delete those whose file is more than 10 minutes old (an object written very recently may belong to an `add` that is still running);
   - also delete `tmp-*` files older than 10 minutes;
   - print the count and bytes freed.

**Tests:**

- Staged-but-uncommitted blobs survive gc.
- Orphans after `reset --hard` are listed, and deleted with `--prune`.
- A corrupted object makes fsck exit 1.
- A missing object aborts gc.

#### A6: `hash-object` and `cat-file` (2 pts, week 3)
1. `mgit hash-object <file>`: prints the id. `-w` stores the object; without it, only the hash is computed.
2. `mgit cat-file <rev>`: resolves the rev (short hashes allowed) and prints the type on the first line, then the payload. A blob is printed raw; a tree or commit is printed as its text form.

These are everyone's debugging tools, so deliver them early.

**Role A demo commands:** `mgit hash-object -w f.txt`, `mgit cat-file <id>`, `mgit fsck`, `mgit gc`, `mgit gc --prune`, and any command with `--stats`.


### 7.3 Role B: CLI, working tree and index

#### B0: CLI entry point (3 pts, week 1)
Files: `main.cpp`, `cli/arg_parser.{hpp,cpp}`, `cli/commands.{hpp,cpp}`.
1. `main`:
   1. Parse the global flags `-C <dir>` and `--stats`.
   2. Look the command up in a `std::unordered_map<std::string, CommandFn>` registry.
   3. Run it inside **one** `try`.
   4. `catch (const Error& e)` prints `fatal: <msg>` if `e.exitCode == 128`, otherwise `error: <msg>`, to stderr, and returns `e.exitCode`.
   5. `catch (const std::exception& e)` prints `fatal: <msg>` and returns 128.
   6. With `--stats`, call `printStats(std::cerr)`, even after an error. In week 1, A0 provides a stub that prints the counters; A4 completes it in weeks 4–5.
2. `ArgParser`:
   - positional arguments plus `--flag` / `-f value`;
   - an unknown flag → `UserError`;
   - `mgit help <cmd>` prints that command's usage line.
3. Stub every command (prints "not implemented", exits 1) so the e2e runner works from day 1.

**Done when:** `mgit`, `mgit help`, `mgit nosuch` (exit 1) and `mgit -C /nonexistent status` (exit 128) behave as described.

#### B1: init, repo discovery, config (2 pts, weeks 1–2)
1. `Repo::init(dir)`:
   - create `.mgit/`, `objects/`, `refs/heads/`;
   - write `HEAD` = `ref: refs/heads/main` and an empty `config`;
   - if `.mgit` already exists, print `Already initialized: <abs>/.mgit` and exit 0.
2. `Repo::discover(start)`: walk up from `start` through `parent_path()` until `start/.mgit` is a directory. If the filesystem root is reached, throw `NotARepo`.
3. `author()`:
   - read `author.name` / `author.email` from `config` (`key=value` lines);
   - environment variables `MGIT_AUTHOR_NAME` / `MGIT_AUTHOR_EMAIL` override them;
   - if either is missing, throw `UserError("set author.name and author.email in .mgit/config")`.
4. `now()`: returns `MGIT_DATE` if it is set (`"<unix> <±hhmm>"`); otherwise the current time and the local UTC offset (computed from `localtime` and `gmtime`).

**Tests:** run from a sub-folder, from outside any repo, init twice, and with the environment overrides.

#### B2: Index (5 pts, weeks 2–3)
Files: `worktree/index.{hpp,cpp}`. Format: §2.5.
1. `load`:
   - if the file is missing, the index is empty;
   - otherwise parse lines `mode size mtimeNs id\tpath` into `std::vector<IndexEntry>`;
   - verify the result is sorted with no duplicate paths; otherwise throw `CorruptObject` with the index-corrupt text from §6.1.
2. `find(path)`: `std::lower_bound` by path, then compare for equality. O(log n).
3. `upsert(e)`: `lower_bound`; replace on an exact match, otherwise `vector::insert` at that position. For bulk adds, B4 builds a batch and calls `mergeBatch` (sort + merge), not repeated inserts.
4. `remove(path)`: `lower_bound` + `erase`.
5. `save`:
   - serialize in order;
   - `writeFileAtomic(.mgit/index)`;
   - the caller holds `RepoLock`.
6. Helper `isUnchanged(repo, entry, indexMtime)` (declared in §7.0; `indexMtime` comes from `Index::fileMtime()`):
   - `stat` the file (`++filesStat`);
   - if `size` and `mtimeNs` match **and** `entry.mtimeNs < indexMtime`, return true (no read);
   - otherwise re-hash the file (`++filesRehashed`) and compare ids.

   The `< indexMtime` check is the racy-timestamp rule (§2.5).
7. Store `mtimeNs` as `last_write_time(p).time_since_epoch().count()`, the raw tick count. Compare it only with values produced the same way.

**Tests:**

- save/load round-trip with 10k entries.
- Unsorted file → corrupt.
- `find` on present and missing paths.
- **Racy test:** `add` a file, edit it immediately without changing its size, run `status` → shows modified.

#### B3: Scanner and `.mgitignore` (4 pts, weeks 4–5)
Files: `worktree/scanner.{hpp,cpp}`, `worktree/ignore.{hpp,cpp}`.
1. `scan(repo, ignore, subdir) → std::vector<ScannedFile>` (declared in §7.0), sorted by path. Write your own recursive function over `directory_iterator`, so you control the order and can prune:
   - skip `.mgit`;
   - check `symlink_status`: skip symlinks with a warning to stderr;
   - if a directory matches an ignore pattern, **do not recurse into it**;
   - use the `std::error_code` overloads, so an unreadable directory gives a warning, not a crash;
   - convert paths to relative UTF-8 with `/` separators (`p.lexically_relative(root).generic_u8string()`).
2. `Ignore::load(root/.mgitignore)`:
   - skip blank lines and `#` comments;
   - a trailing `/` means the pattern applies to directories only;
   - a pattern containing `/` is matched against the full relative path, otherwise against the file name.
3. `wildcardMatch(pattern, text)`: the two-pointer algorithm.
   - Advance both pointers on an equal character or `?`.
   - On `*`, record `star = pi`, `match = ti`, and advance `pi`.
   - On a mismatch, if a `star` exists, set `pi = star+1`, `ti = ++match`; otherwise fail.
   - At the end, skip any trailing `*`.
   - `*` must not match `/`: a mismatch on `/` fails when the backtrack would extend a `*` over it.

**Tests:**

- 30+ pattern/text pairs: `*.o`, `build/`, `a?c`, `src/*.tmp`, names with dots, an empty pattern.
- An ignored directory is never entered (put an unreadable directory inside it; there must be no warning).
- Output is sorted.
- Symlinks are skipped.

#### B4: add and rm (3 pts; files in week 3, directories in weeks 4–5)
1. Normalize each argument to a repo-relative `/` path. Reject:
   - paths outside the repo;
   - paths containing a `..` component;
   - paths containing a `.mgit` component;
   - names with tab or LF.
2. Take `RepoLock` and load the index.
3. **File:** `putFile` gives the id. Build `IndexEntry{mode, size, mtimeNs, id, path}`; mode is `100755` if the file is executable on POSIX, otherwise `100644`.
4. **Directory or `.` (weeks 4–5, needs B3):**
   - scan it and add every non-ignored file;
   - **also remove index entries under that directory whose files no longer exist** (that is how deletions get staged).
5. Collect the new entries in a batch, sort it, merge it into the index in one pass, then save.
6. If a path is listed in `MERGE_CONFLICTS`, call `MergeState::resolve(repo, path)` (D). Reject a path that collides as file vs directory with an existing index path (`a` vs `a/b.txt`). If a named tracked path no longer exists on disk, stage its deletion. Error texts: §6.1.
7. `rm <path>`: remove from the index and delete the file; refuse if the file has local changes (`isUnchanged` is false). `rm --cached <path>`: remove from the index only. An untracked path → `UserError`. Texts: §6.1.

**Tests:** add a file; add a directory; `add .` after deleting a file stages the deletion; rejected paths; `rm --cached` keeps the file on disk.

#### B5: status (4 pts, weeks 4–5; uses C5 `flattenTree`)
1. Load:
   - `head = flattenTree(HEAD tree)` (an empty map if there are no commits);
   - the index;
   - `work = scan(...)`, used only to find **untracked** files. Ignore rules apply to untracked files only; a tracked file is never hidden by `.mgitignore`.
2. **Staged:** for each index entry: not in `head` → `new file`; different id → `modified`. For each `head` path not in the index → `deleted`.
3. **Unstaged:** for every index entry, `stat` its path directly:
   - in the index but missing on disk → `deleted`;
   - `!isUnchanged(...)` → `modified`.
4. **Untracked:** in `work` but not in the index.
5. **Conflicted:** every line of `MERGE_CONFLICTS`.
6. Output:
   - the human format: the branch line (or "HEAD detached at <short>"), then the sections, each sorted;
   - `--porcelain`: exact codes in §6.2.
7. Expose the result as `computeStatus` (§7.0). C6 and D5 use it for their "uncommitted changes" checks.

**Tests:** one e2e case per category, plus a combined one.

**Counter checks:** on 10k files with no changes, `files_rehashed == 0`; after editing 1 file, `files_rehashed == 1`.

#### B6: write-tree (4 pts, weeks 2–3)
1. `writeTree(store, index)` calls `build(entries, 0, n, "")`.
2. `build(range [lo,hi), prefix)`:
   - while `lo < hi`, take `rest = path.substr(prefix.size())`;
   - if `rest` has no `/`, emit a file entry `{mode, "blob", id, rest}`;
   - otherwise `dir = rest` up to `/`, and find the end `j` of all entries starting with `prefix + dir + "/"` (they are contiguous because the index is sorted);
   - recurse: `id = build(lo, j, prefix + dir + "/")`, then emit `{"040000", "tree", id, dir}`; set `lo = j`;
   - finally, sort the entries by name and `putTree`.
3. Also expose it as the `mgit write-tree` command (prints the root id).

**Tests:**

- Flatten the written tree (C5) and check it equals the index.
- Writing the same index twice → the same root id, and `objectsWritten == 0` the second time.
- Change `a/b/c/f.txt` → exactly 4 new trees (root, `a`, `a/b`, `a/b/c`).
- `a.txt` together with `a/b.txt`; empty index → the empty tree.

**Role B demo commands:** `init`, `add`, `add .`, `rm`, `status`, `status --porcelain`, `write-tree`.


### 7.4 Role C: Tests, refs and history

#### C0: Test framework and e2e runner (2 pts, week 1)
1. `tests/test.hpp`:
   - a `TEST_CASE(name)` macro that registers a function in a global vector;
   - `CHECK(expr)` and `CHECK_THROWS(expr, Type)` record failures with file and line;
   - `tests/unit/main.cpp` (not the header) holds `main`, which runs every test (or the ones matching a filter) and prints pass/fail counts;
   - `TempDir`: an RAII temp directory, deleted in its destructor, used by every test that needs a repo or object store.

   About 60 lines, no dependencies.
2. `tests/e2e/run.sh` and `run.ps1`:
   - for each `case_name/` folder, make a fresh temp directory;
   - run `cmds.txt` line by line, with `MGIT_DATE`, `MGIT_AUTHOR_NAME` and `MGIT_AUTHOR_EMAIL` fixed;
   - capture stdout, stderr and the exit code, and diff them against `expected.txt`;
   - print one line per case.
3. Register both with `ctest`.

**Done when:** a passing and a failing sample case are both reported correctly.

#### C1: RefStore (4 pts, weeks 1–3)
1. `head()`:
   - read `HEAD`;
   - `ref: refs/heads/<b>` → `{false, b, contents of refs/heads/<b> or ""}`;
   - a 64-hex value → `{true, "", hash}`;
   - anything else → `CorruptObject`.
2. `resolve(rev)`, in order:
   - `HEAD`, `ORIG_HEAD`, `MERGE_HEAD` (read from `.mgit/<NAME>` via `special()`);
   - an existing branch name;
   - a full 64-hex hash that exists;
   - `store.resolvePrefix(rev)` for 4–63 hex characters;
   - otherwise `std::nullopt`.
3. `setBranch` / `setHead`: `writeFileAtomic`. `deleteBranch`: refuse when it is the current branch.
4. `branches()`: sorted list of the files in `refs/heads`.
5. `validateBranchName`:
   - allowed characters `[A-Za-z0-9._-]`, length 1–100;
   - it must not start with `-` or `.`, contain `..`, end with `.lock`, or equal `HEAD`;
   - it must not equal an existing name case-insensitively (compare lowercased).

**Tests:**

- 25+ names, valid and invalid.
- A case collision (`Main` vs `main`).
- Resolving each kind of rev; an ambiguous prefix.
- A corrupt HEAD.

#### C2: commit (3 pts, weeks 2–3)
1. Take `RepoLock`.
2. Refuse, checking in this order:
   - the message is empty;
   - `MergeState::conflicts(repo)` is not empty (`unresolved conflicts in: ...`).
3. `tree = writeTree(store, index)`. Let `parentTree` be HEAD's commit tree (or the empty tree). **If `tree == parentTree` and there is no MERGE_HEAD**, throw `UserError("nothing to commit")`. This is a single string compare.
4. Build `Commit{tree, parents, author(), now()}`:
   - parents = HEAD commit (if any), plus the MERGE_HEAD contents (if present).
5. `putCommit`.
6. Then update: the current branch (`setBranch`), or `setHead` with the new id if detached.
7. `MergeState::clear(repo)` (this deletes `MERGE_HEAD` and `MERGE_CONFLICTS`).
8. Print `[<branch|detached> <short-id>] <first line of message>`. When detached, also print to stderr: `warning: commit is not on any branch; create one with 'mgit branch <name>'`.

**Tests:** first commit (no parent); second commit (1 parent); nothing to commit; empty message; detached commit (prints the warning); a merge commit has 2 parents.

**Counter check:** after `add` of an edited `a/b/c/f.txt` (which writes 1 blob), `commit` writes exactly 5 objects: 4 trees (root, `a`, `a/b`, `a/b/c`) + 1 commit.

#### C3: log (3 pts, week 3)
1. `std::priority_queue<std::pair<int64_t, ObjectId>>`, ordered by commit time (newest first; equal times broken by id, ascending), and `std::unordered_set<ObjectId> seen`. E2E tests give each commit a distinct `MGIT_DATE`.
2. Push HEAD's commit. Loop:
   1. pop;
   2. print `commit <id>`, `Merge:` (merge commits only), `Author:`, `Date:` and the message indented by 4 spaces. `Date` is `YYYY-MM-DD HH:MM:SS ±hhmm` in the commit's own offset: apply the offset to the Unix time, then format with `gmtime`. (Part 6.)
   3. push each parent not in `seen` (insert it into `seen` when pushing).
3. `-n N`: stop after N commits. `--oneline`: `<short-id> <first line>`.
4. If there are no commits, print "no commits yet" and exit 0.

**Tests:**

- A linear history of 5 commits.
- A diamond (merge): every commit exactly once, newest first.
- `-n 2`.

**Counter check:** `log -n 20` on 10k commits → `objects_read <= 25`.

#### C4: branch (2 pts, week 4)
- `mgit branch`: list branches with `*` marking the current one.
- `mgit branch <name> [<rev>]`:
  - validate the name;
  - resolve the rev (default HEAD); if there is no commit yet, refuse (`no commits yet`);
  - `setBranch`.
- `mgit branch -d <name>`: refuse when it is the current branch or does not exist.

#### C5: Tree diff and flatten (4 pts, weeks 3–4; B5 and D use them)
1. `diffTrees(a, b)` → `walk(a, b, "")`:
   - load both entry lists (an empty id means an empty list);
   - two-pointer over the names (both lists are sorted).
2. For each name:
   - **only on the left** → `D` for that file, or for every file under it if it is a tree (flatten that subtree);
   - **only on the right** → `A`, likewise;
   - **both, same id** → **skip** (no recursion; this is where the scalability comes from);
   - **both trees** → recurse;
   - **both files** → `M`;
   - **a file and a tree** → `D` for the file plus `A` for every file under the tree, or the reverse.
3. Return the changes sorted by path.
4. `flattenTree(id)`: an explicit-stack DFS producing `path → blob id` (directories are not emitted).

**Tests:**

- Compare against brute force (flatten both trees, compare the maps) on 100 random tree pairs.
- Equal trees → empty result **and** only 2 objects read.
- A file↔directory swap.

#### C6: checkout (5 pts, weeks 4–5)
1. Take `RepoLock`. Resolve the target: branch name first, otherwise `resolve(rev)`. Unknown → `UserError`.
2. `hasUncommittedChanges(...)`: true if status (B5 logic, staged or unstaged, ignoring untracked files) would print anything. Implement as `computeStatus(...).trackedChanges()`. If true, refuse with the checkout-dirty text from §6.1, listing each changed path.
3. `changes = diffTrees(HEAD tree, target tree)`. For every change of kind `A`: if an untracked file already exists at that path, refuse and list the paths. **Nothing has been written yet.**
4. `applyTree(...)`:
   1. First, for every `D`: delete the file and remove any parent directories that become empty.
   2. Then, for every `A`/`M`: `create_directories(parent)`; write `getBlob(newId)` via a temp file + rename; set the executable bit if the mode is `100755` (POSIX).
   3. Update the index entry for each changed path (re-stat the written file to get its size and mtime), then `index.save`.
5. Write HEAD **last**:
   - a branch target → `setHead({false, name})`;
   - a commit target → `setHead({true, "", id})`, and print `HEAD is now at <short> (detached)`.
   - A branch target prints `Switched to branch '<name>'`.

**Tests:**

- Switch between two branches; the files match each commit exactly.
- Dirty tracked file → refused, and nothing changed (compare a checksum of the worktree before and after).
- Untracked file in the way → refused.
- A file↔directory swap.
- Detached checkout, then back to a branch.

**Counter check:** branches differing in 10 of 10k files → exactly 10 files written.

#### C7: reset (2 pts, weeks 6–7)
1. Take `RepoLock`. Resolve the target; write the current HEAD commit to `ORIG_HEAD`.
2. `--soft`: move the current branch (or the detached HEAD) to the target only.
3. `--hard`:
   - `forceToTree(repo, index, targetTree)` (§7.0), which handles staged-but-uncommitted files, local edits, and paths missing from the target;
   - then move the ref (written last).
4. Neither mode deletes untracked files.

**Tests:** soft keeps the index and the files; hard restores everything; `ORIG_HEAD` is written; `reset --hard ORIG_HEAD` undoes a reset.

**Role C demo commands:** `commit -m`, `log`, `log -n 3 --oneline`, `branch`, `branch x`, `branch -d x`, `checkout x`, `checkout <hash>`, `reset --soft <c>`, `reset --hard <c>`.


### 7.5 Role D: Benchmark, diff and merge

#### D0: Benchmark tool (3 pts; skeleton in week 1, scenarios added at every milestone)
Files: `bench/mgit_bench.cpp`.
1. Generator: `generate(dir, files, depth, fileSize, seed)` creates a deterministic tree of directories and files, using a seeded `std::mt19937` for reproducibility.
2. Runner:
   - runs `mgit` commands as child processes with `--stats`;
   - parses the `key=value` stats line from stderr;
   - repeats each run 3 times and keeps the median `time_ms`.
3. Scenarios (enable each one as its commands land):
   - `add .` + first commit;
   - `status` with nothing changed / with 1% changed;
   - commit after 1 change;
   - `log -n 20` over 1k commits;
   - `checkout` between branches differing in 1%;
   - diff of a 20k-line file with 5 / 500 edits;
   - merge-base across 1k commits;
   - merge with 1% changed on each side.
4. Run at N = 1,000, 10,000 and 50,000 files. Print an aligned table and write `bench/results/<date>.csv`.
5. Check the counter targets in §4.2 automatically, and print PASS/FAIL per target.

**Done when:** a single command produces the full table at each milestone, and its CSV is committed.

#### D1: Line diff (6 pts, weeks 1–3)
Files: `diff/line_diff.{hpp,cpp}`. Algorithm: §2.10.
1. Split each input into `std::vector<std::string_view>` lines (without the `\n`), and set `LineDiff::aMissingFinalNewline` / `bMissingFinalNewline`. Compute `std::vector<size_t> h` with `std::hash<std::string_view>`.
2. `equal(i, j)` = `ha[i] == hb[j] && a[i] == b[j]`.
3. Trim: advance `p` while the lines at the front are equal, and `s` while the lines at the back are equal, with `s < min(|a|,|b|) − p` so the prefix and suffix never overlap. These become `Keep` lines.
4. On the middle section (`n = |a| − p − s`, `m = |b| − p − s`):
   1. If `n == 0` or `m == 0`, the result is all inserts or all deletes.
   2. If `n * m > 4,000,000`, output all deletes and then all inserts, and `++diffCapHits`.
   3. Otherwise fill `std::vector<uint32_t> dp((n+1)*(m+1))` from the bottom-right: `dp[i][j] = equal ? dp[i+1][j+1]+1 : max(dp[i+1][j], dp[i][j+1])`.
   4. Backtrack from `(0,0)`: if equal, `Keep` and advance both; else if `dp[i+1][j] >= dp[i][j+1]`, `Del` and advance i; else `Ins` and advance j.
5. Return prefix keeps + middle + suffix keeps.

**Tests:**

- **Reference test:** for 5,000 random pairs of short line lists (alphabet `{a,b,c}`, length ≤ 12):
  - the number of `Keep` lines equals the LCS length from a brute-force recursive LCS;
  - applying the script to `a` gives `b`.
- Identical files; empty vs non-empty; a missing trailing newline; CRLF lines (treated as different text).
- The cap path.

**Bench target:** a 20k-line file with 5 edits runs in under 50 ms with `diffCapHits == 0`.

#### D2: Unified output and the `diff` command (4 pts, weeks 3–5)
1. `formatUnified`:
   - group the changes into hunks with 3 lines of context, merging two hunks when 6 or fewer unchanged lines separate them;
   - headers, and added/deleted files (`/dev/null`): exactly as in §6.3;
   - line prefixes ` `, `-`, `+`;
   - if a file lacks a final newline, print `\ No newline at end of file`.
2. Binary check: if either side has a NUL byte in its first 8 KB (8,192 bytes), print `Binary files a/<p> and b/<p> differ`.
3. `mgit diff` (worktree vs index):
   - for each index entry whose file is changed (`isUnchanged` is false), diff the indexed blob against the file;
   - a deleted file is shown as all `-` lines.
4. `mgit diff --cached` (index vs HEAD): build an in-memory map from the index and compare it with `flattenTree(HEAD)`.
5. `mgit diff <a> <b>`: resolve both revs, run `diffTrees` on their trees, then a line diff for every `M`, and all `+` / all `-` for `A` / `D`.
6. Output is sorted by path. Exit code 0 either way.

**Tests:** golden e2e files for each mode; binary files; the no-newline marker; hunk merging.

#### D3: Merge base (3 pts, weeks 4–5)
Files: `merge/merge_base.{hpp,cpp}`.
1. BFS from `a` with `std::queue` and an `std::unordered_set<ObjectId> ancestorsOfA` (`a` included).
2. BFS from `b` with its own visited set. A popped commit that is in `ancestorsOfA` goes into `candidates`, and its parents are **not** enqueued. Other commits enqueue their unvisited parents.
3. Drop every candidate that is an ancestor of another candidate (`isAncestor`; there are usually 1–2). If several remain, return the one with the latest commit time, ties broken by the smallest id. No candidates → `nullopt` (the merge command prints the unrelated-histories error).
4. Helper `isAncestor(x, y)`: BFS from `y` looking for `x`.

**Tests:**

- Linear history: base(c5, c3) = c3.
- A fork; a diamond.
- Unrelated roots → nullopt.
- **Reference test:** on 200 random DAGs (up to 50 commits, 1–2 parents each), the result must be a common ancestor, and no other common ancestor may be a descendant of it.

#### D4: Three-way tree merge (6 pts, weeks 5–7)
Files: `merge/merge_trees.{hpp,cpp}`. Interface:

```cpp
struct Conflict { std::string path; std::string kind; };   // "content", "add/add", "modify/delete", "delete/modify", "binary"
struct MergeResult { std::map<std::string, std::string> files; std::vector<Conflict> conflicts; };
MergeResult mergeTrees(ObjectStore&, base, ours, theirs);
```

`files` maps `path → blob id`; conflicted contents are stored as new blobs.

1. `B`, `O`, `T` = `flattenTree` of each (a missing base is an empty map). Iterate over the sorted union of their paths.
2. Apply the rules table in §2.11 exactly. Write one function `decide(b, o, t)` that returns `Take(id)`, `Delete` or `Conflict`, and cover all 13 rows with tests.
3. On a conflict:
   - **both are text:** build the content `"<<<<<<< ours\n" + ours + "=======\n" + theirs + ">>>>>>> theirs\n"` (make sure each side ends with a newline), `putBlob` it, and record the conflict;
   - **one side deleted:** keep the existing version and record the conflict;
   - **binary:** keep ours and record the conflict.
4. Return the result, sorted.

**Tests:** one test per table row; a binary conflict; add/add; modify/delete; a merge of 3 directories where only one file conflicts.

#### D5: `merge` command (3 pts, weeks 6–7)
1. Take `RepoLock`. Refuse if `hasUncommittedChanges`, or if `MERGE_HEAD` already exists.
2. Refuse if HEAD is detached. Resolve `theirs`; let `ours` = the HEAD commit; `base = mergeBase(ours, theirs)`. No base → the unrelated-histories error.
   - **`base == theirs`:** print "Already up to date", exit 0.
   - **`base == ours`:** fast-forward: `applyTree(ours tree → theirs tree)` and move the current branch to `theirs`. Print "Fast-forward".
3. Otherwise, `r = mergeTrees(...)`. Write `ORIG_HEAD` = `ours`.
   1. Build the target tree from `r.files`: put the entries into a temporary `Index` and call `writeTree`.
   2. `applyTree(ours tree → merged tree)` to update the files and the index.
   3. **No conflicts:** write a commit with parents `[ours, theirs]` and the message `Merge branch '<name>'`; move the branch; exit 0.
   4. **Conflicts:** `MergeState::begin(repo, theirs, paths)` writes `MERGE_HEAD` and `MERGE_CONFLICTS`. Print `CONFLICT (<kind>): <path>` for each, then the failure line from Part 6, and exit 2.

      Then C2 `commit` creates the 2-parent commit once B4 `add` has cleared every conflict.
4. `merge --abort`:
   - requires `MERGE_HEAD`;
   - `forceToTree` to the ORIG_HEAD tree and point the branch back at ORIG_HEAD (same as `reset --hard ORIG_HEAD`);
   - `MergeState::clear(repo)`; print `Merge aborted.`

**Tests:** up to date; fast-forward; a clean 3-way merge (2 parents, correct files); a conflict, then fix + add + commit; abort restores the pre-merge state exactly; merging while dirty is refused.

**Role D demo commands:** `diff`, `diff --cached`, `diff <a> <b>`, `merge <branch>` (each outcome), `merge --abort`, and `mgit_bench`.

---

## Part 8: Worked example and test vectors

These are real SHA-256 values. Use them as test vectors for A1, A2, A3, B6 and C2. Every object is `"<type> <size>\0" + payload`, where size is the payload length in bytes and the NUL byte is part of the hashed data.

**Repository:**

```
hello.txt      → "hello\n"
src/main.cpp   → "int main() { return 0; }\n"
```

**Objects:**

| Object | Exact bytes hashed | SHA-256 |
|---|---|---|
| blob `hello.txt` | `blob 6\0hello\n` | `2cf8d83d9ee29543b34a87727421fdecb7e3f3a183d337639025de576db9ebb4` |
| blob `src/main.cpp` | `blob 25\0int main() { return 0; }\n` | `6ab21510793a4c4b3dcb39401e79f7bb0dca3c74d1f42fc647ca296ded7b38df` |
| tree `src` | `tree 86\0` + payload A | `d6d4ecede7dbb6c4365d6b62948581aa0a31ba662e48e93e9f9eccdf19fb1be8` |
| tree root | `tree 168\0` + payload B | `0bccc203ef521c46888bb2d3ef1234da3acccbc4d7dc65eaaff4f7acd3912656` |
| commit | `commit 144\0` + payload C | `d6bbfd26174020b5a2d4d97694535fc706e4bd9e9219c977bae0ea8490700588` |
| empty tree | `tree 0\0` | `6ef19b41225c5369f1c104d45d8d85efa9b057b53b14b4b9b939dd74decc5321` |

**Payload A** (tree `src`, 86 bytes; `⇥` = TAB, every line ends with `\n`):

```
100644 blob 6ab21510793a4c4b3dcb39401e79f7bb0dca3c74d1f42fc647ca296ded7b38df⇥main.cpp
```

**Payload B** (root tree, 168 bytes):

```
100644 blob 2cf8d83d9ee29543b34a87727421fdecb7e3f3a183d337639025de576db9ebb4⇥hello.txt
040000 tree d6d4ecede7dbb6c4365d6b62948581aa0a31ba662e48e93e9f9eccdf19fb1be8⇥src
```

**Payload C** (commit, 144 bytes; `MGIT_AUTHOR_NAME="Ada Lovelace"`, `MGIT_AUTHOR_EMAIL=ada@example.com`, `MGIT_DATE="1700000000 +0000"`, message `first commit`):

```
tree 0bccc203ef521c46888bb2d3ef1234da3acccbc4d7dc65eaaff4f7acd3912656
author Ada Lovelace <ada@example.com>
date 1700000000 +0000

first commit
```

The message is followed by exactly one `\n`. If the user's message already ends with `\n`, no second one is added.

**On disk after `init`, `add .` and `commit`:**

```
.mgit/HEAD                     ref: refs/heads/main
.mgit/refs/heads/main          d6bbfd26174020b5a2d4d97694535fc706e4bd9e9219c977bae0ea8490700588
.mgit/objects/2c/f8d83d…       blob hello.txt
.mgit/objects/6a/b21510…       blob main.cpp
.mgit/objects/d6/d4eced…       tree src
.mgit/objects/0b/ccc203…       tree root
.mgit/objects/d6/bbfd26…       commit
.mgit/index                    two lines: hello.txt and src/main.cpp (§2.5 format)
```

If your implementation produces different hashes for this input, check these in order:

1. the size in the header (bytes, not characters);
2. the NUL byte;
3. TAB vs space in tree lines;
4. tree entry order;
5. the trailing `\n` rules.

---

## Part 9: Team process and schedule

### 9.1 Roles and points

| Role | Area | Tasks | Points |
|---|---|---|---|
| A | Hashing and storage | A0–A6 | 25 |
| B | CLI, working tree, staging | B0–B6 | 25 |
| C | Tests, branches, history | C0–C7 | 25 |
| D | Benchmarks, diff, merge | D0–D5 | 25 |

Points measure difficulty, not lines of code. The checklist version is [TEAM_PLAN.md](TEAM_PLAN.md).

### 9.2 Hand-offs

| Needed by | What | From | Due |
|---|---|---|---|
| Everyone | `util/*`, `printStats` stub, `TempDir` | A0, C0 | End of week 1 |
| Everyone | `putBlob` / `getBlob` on disk | A3 | End of week 2 |
| Everyone | `ObjectStore` on disk, `cat-file` | A3, A6 | End of week 3 |
| C2 commit | `Index`, `writeTree` | B2, B6 | End of week 3 |
| B5 status | `RefStore::head` | C1 | End of week 3 |
| B5 status, D2, D4 | `flattenTree`, `diffTrees` | C5 | End of week 4 |
| D5 merge | `applyTree`, `hasUncommittedChanges` | C6 | End of week 5 |
| D5 `--abort` | `reset --hard` | C7 | Week 7 |
| A5 gc | Index entries, branch list | B2, C1 | Week 6 |

**Critical path:** A3 → C5 → C6 → D5. Until A3 lands, write code against the agreed headers; unit tests run on a real `ObjectStore` in a `TempDir` from week 2.

### 9.3 Milestones

| End of week | Must pass (e2e + bench) |
|---|---|
| 1 | Headers (§7.0, §7.1) agreed; build + `ctest` + e2e runner work |
| 3 | `init`, `add <file>`, `commit -m`, `log`, `cat-file`; the Part 8 vectors pass; LCS reference test passes |
| 5 | `add .` with ignore rules, `status`, `branch`, `checkout`, `diff` (3 modes), `--stats`; bench table v1 |
| 7 | `merge` (all outcomes), `merge --abort`, `reset`, `fsck`, `gc`; bench table v2 |
| 8 | Every §2.13 edge case has a passing test; ASan/UBSan clean; all §4.2 targets PASS; final bench CSV committed |

### 9.4 Working rules

- One branch per task (`B2-index`). Every PR into `main` gets one reviewer, rotating A→B→C→D→A, and must have green tests.
- **One owner per on-disk file, and only the owner's functions write it:** objects → A (`ObjectStore`); index → B (`Index::save`); HEAD, refs, `ORIG_HEAD` → C (`RefStore`); `MERGE_HEAD`, `MERGE_CONFLICTS` → D (`MergeState`). Other tasks *call* those functions (checkout calls `Index::save`, merge calls `RefStore::setBranch`, add calls `MergeState::resolve`) but never write the files directly.
- Every mutating command takes `RepoLock` first and writes refs/HEAD last.
- Changing a shared header requires agreement from everyone who uses it.
- A task is done when it is merged with its tests, has zero warnings, runs clean under the sanitizers, and passes its counter check.
- To adopt an advanced option (§4.6), bring bench numbers showing why, keep the header interface, and swap it in.

### 9.5 Coding conventions

- **Files:** `snake_case.hpp/.cpp`. Types are `PascalCase`, functions and variables `camelCase`. Everything lives in `namespace mgit`.
- **I/O:** always open files with `std::ios::binary`, so there is no CRLF translation.
- **Ownership:** RAII everywhere. No raw `new`/`delete` and no global mutable state, except `stats()`.
- **Errors:** throw the §7.1 error types. Never call `exit()` outside `main`. Never catch and ignore.
- **Interfaces:** `const&` for inputs, return values for outputs, `std::optional` for "may be absent".
- **Size:** functions under about 50 lines; one responsibility per file.
- **Formatting:** `clang-format` with the default LLVM style, checked before each PR.

---

## Part 10: DSA summary (for the report and the viva)

| Structure / algorithm | Used in | Complexity | Why this one |
|---|---|---|---|
| SHA-256 | Object ids | O(bytes) | Content addressing with collision resistance |
| Hash-named files + 2-char fan-out | Object store | O(1) lookup | Small directories; dedup for free |
| Merkle tree (nested trees) | Snapshots | Writes O(changed × depth) | Unchanged folders are reused; equal hash = equal subtree |
| Sorted vector + binary search | Index | O(log n) find, O(n) save | Cache-friendly, ordered output, contiguous directories |
| Hash map (`unordered_map`) | Status, merge, flatten | O(1) average | Lookup by path |
| Two-pointer merge of sorted lists | Tree diff, status | O(n + m) | Linear; no extra memory |
| Recursion / explicit-stack DFS | write-tree, flatten, gc | O(nodes) | Natural for trees; explicit stack avoids deep recursion |
| Priority queue (binary heap) | `log` | O(L log L) | Newest-first over a DAG; stops early with `-n` |
| Hash set (`unordered_set`) | log, merge base, gc | O(1) average | Visit each commit or object once |
| BFS (queue) | Merge base | O(V + E) | Simple, correct for common histories |
| LRU cache (list + hash map) | Object cache | O(1) get/put | Bounded memory; keeps hot trees and commits |
| Dynamic programming (LCS) | Line diff | O(n·m) after trimming, capped | Textbook, provably minimal; trimming + cap make it scale |
| Two-pointer wildcard match | `.mgitignore` | ~O(n) typical | Simple; no regex engine |
| Temp file + atomic rename, lock directory | All writes | O(1) | Crash safety and mutual exclusion |

---

## Part 11: Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| Hashes differ from Part 8 | Header size, NUL byte, TAB, sort order or trailing `\n` | See the checklist at the end of Part 8 |
| Linker errors for `std::filesystem` | GCC 8 | Use GCC 9 or newer |
| Files get `\r\n` added or removed | A file stream opened in text mode | Use `std::ios::binary` everywhere |
| E2E golden files fail only on Windows | Git converts line endings on checkout | Use the `.gitattributes` from §5.4 |
| `rename` throws on Windows | Target file exists (old MinGW) | Use `replaceFile` (§7.1, A0) |
| Non-ASCII file names are garbled | Narrow-path conversion on Windows | `std::filesystem::u8path(...)` in, `.generic_u8string()` out |
| "another mgit command is running" | A previous run crashed or was killed | Delete `.mgit/lock` |
| `status` misses an edit | The edit landed in the same timestamp tick as `add` | The racy rule (§2.5) must re-hash when `mtime >= index mtime` |
| Tests pass alone, fail together | Shared temp directories or timestamps | Unique temp directory per test; set `MGIT_DATE` |
| No ASan on Windows MinGW | Not supported | Run sanitizer builds in WSL/Linux, or use MSVC `/fsanitize=address` |
| Executable bit lost | Windows has no exec bit | Always store `100644` on Windows |
| Bench numbers jump around | Disk cache, background load | Take the median of 3 runs; compare **counters**, not just times |

---

## Part 12: Glossary

| Term | Meaning |
|---|---|
| Object / id | An immutable stored item; its id is the SHA-256 of its bytes |
| Blob / tree / commit | File contents / directory listing / snapshot with parents and a message |
| Ref / branch | A file holding a commit id |
| HEAD | The current branch (symbolic) or commit (detached) |
| Index / staging area | The list of files and ids that the next commit will contain |
| Working tree | The files on disk |
| Merge base | The most recent common ancestor of two commits |
| Fast-forward | A merge where our branch just moves ahead to theirs |
| Racy entry | An index entry whose file may have changed within the same timestamp tick |
| Fan-out | Splitting objects into 256 subdirectories by their first 2 hex characters |
