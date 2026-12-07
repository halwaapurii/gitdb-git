# mgit: Advanced Options (secondary design)

> **Status: secondary.** The default design is the simpler one in [CPP_GIT_PLAN.md](CPP_GIT_PLAN.md). This document keeps the more advanced alternatives (Huffman, Myers, paint-down LCA, diff3, binary formats, per-file locking) so the team can adopt any of them per area. See CPP_GIT_PLAN.md §4.6 for the mapping.

> Data Structures & Algorithms project for a team of 4. The plan covers a console-only Git-style VCS written in C++17.
> The reference is the version-control layer of **GitDB** (Java). It is used only for comparison; mgit is a new design.
> The plain-language team plan is in [TEAM_PLAN_ADVANCED.md](TEAM_PLAN_ADVANCED.md).
> This document has four parts:
>
> 1. How GitDB's git works, with an audit.
> 2. The design of the new `mgit` and the reasoning behind every data structure and algorithm choice.
> 3. A side-by-side comparison of the two.
> 4. An equal programming work split for 4 members.

---

## 0. Guiding principles

| Priority | What it means in practice |
|---|---|
| **Scalability** | Each operation costs time in proportion to *what changed*, not to the repo size. Nested Merkle trees, a stat-cached index and generation numbers make that possible. |
| **Correctness under edge cases** | Every write is crash-safe (temp file + rename), every read is integrity-checked, and every input is validated at the boundary. Section 2.11 lists the edge cases. |
| **Justified choices** | Every structure and algorithm in section 2 comes with the alternatives that were rejected and why. |
| **Year-2 implementable** | Only textbook structures and algorithms: hash maps, heaps, sorted vectors, binary search, BFS/DFS, DP, Huffman, LRU, and Myers diff. No zlib, no packfiles, no third-party libraries. |
| **Console-first, AI-agent friendly** | No UI, no pager, no prompts, no colours. Output is deterministic, there is a `--porcelain` machine format, errors go to stderr, and exit codes are documented. |
| **Clean code** | One class per `.hpp/.cpp` pair. Layers depend only downwards. RAII, no raw `new`/`delete`, and the build is warning-free with `-Wall -Wextra -Wpedantic` (or `/W4`). |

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

## Part 2: Design of `mgit` (C++17)

### 2.1 Feature scope

| Tier | Commands |
|---|---|
| **Core (must)** | `init`, `add <paths…>`, `rm <paths…>`, `status`, `commit -m`, `log [-n N] [--oneline]`, `branch [name] [-d name]`, `checkout <branch\|hash>`, `diff [--cached] [<a> <b>]`, `merge <branch>`, `merge --abort`, `reset [--soft\|--mixed\|--hard] <commit>` |
| **Plumbing (must, for testing and agents)** | `hash-object <file>`, `cat-file -p\|-t <id>`, `write-tree`, `rev-parse <name>`, `fsck`, `gc [--dry-run]` |
| **Stretch** | `tag`, reflog, rename detection, multi-threaded hashing for `add .`, a cache-tree extension in the index, linear-space (middle-snake) Myers, patience/histogram diff |

Global flags: `-C <dir>` and `--porcelain`.
Environment overrides (used to make tests reproducible): `MGIT_AUTHOR_NAME`, `MGIT_AUTHOR_EMAIL`, `MGIT_DATE`.

### 2.2 On-disk layout

```
<worktree>/
  .mgitignore                 glob patterns (optional)
  .mgit/
    HEAD                      "ref: refs/heads/main\n"   or   "<64-hex>\n"  (detached)
    config                    key = value  (author.name, author.email)
    index                     binary staging area (section 2.6)
    refs/heads/<branch>       "<64-hex>\n"
    refs/tags/<tag>           (stretch)
    objects/ab/<62 hex>       one file per object: [codec:1][rawSize:8][payload]
    MERGE_HEAD                present only during a conflicted merge
    ORIG_HEAD                 previous HEAD before reset/merge (undo point)
    *.lock                    transient lock files (section 2.5)
```

### 2.3 Object model: a Merkle DAG

The object id is `SHA-256( "<type> <size>\0" + payload )`, computed on **uncompressed** canonical bytes. Changing the compression codec therefore never changes an id.

| Type | Payload format | Why this format |
|---|---|---|
| **blob** | raw file bytes | Byte-exact; works for binary files too. |
| **tree** | Repeated `<mode-ascii> <name>\0<32 raw hash bytes>`, sorted by name, with directories compared as `name + "/"` | The NUL terminator makes any filename safe (filenames cannot contain NUL). Raw hash bytes halve the size compared with hex. The `"/"` sort rule makes tree order equal to index order, so trees and the index can be merge-joined in O(n). |
| **commit** | Text lines: `tree <hex>`, `parent <hex>` (0..n lines), `author <name> <<email>> <epoch> <±hhmm>`, `generation <n>`, a blank line, then the message | Human-readable for `cat-file`. Supports **multiple parents** (merges). The `generation` field is explained below. |

Allowed modes are `100644` (file), `100755` (executable, POSIX only) and `040000` (tree). Symlinks are skipped with a warning (a documented decision).

The commit encoder **rejects** `\n`, `\r`, `<` and `>` in the author name or email, and an empty message. A forged header line therefore cannot be smuggled into a commit. `fsck` re-checks that each commit's stored `generation` equals `1 + max(parent generations)`.

**Generation number.** `generation = 1 + max(parent generations)`, and a root commit has generation 1. It costs O(1) to compute at commit time, because the parents already exist, and it is derived deterministically, so storing it is safe.

It enables **O(1) negative ancestry checks**: if `gen(a) > gen(b)`, then `a` cannot be an ancestor of `b`. It also lets the merge-base search stop early (section 2.8). Real Git computes the same number later, in a separate commit-graph file. Storing it in the commit is simpler for this project.

**Why nested trees, not GitDB's flat map.** Changing one file at depth *d* writes 1 blob plus *d+1* small trees. Every unchanged subtree keeps its old hash and is shared. Storage per commit becomes O(changed × depth) instead of O(N).

Equal subtree hashes also mean equal content, so tree diff, checkout and merge can **skip whole identical subtrees**, and status can too once the stretch cache-tree exists. That is what makes the system scale.

### 2.4 Object store

| Concern | Decision |
|---|---|
| Layout | Fan-out `objects/ab/<62 hex>`, as in GitDB. 256 directories keep each directory small (about 4k files per directory at 1M objects). |
| Write | Stream the content into `objects/tmp-XXXX` while hashing it. If the object already exists, delete the temp file. Otherwise call `Platform::atomicReplace` to move the temp file onto its final path. Two writers racing with the same content both succeed, because the bytes are identical. A crash leaves only a stray temp file, never a truncated object. |
| Read | Read and decompress, then **verify the hash**. A mismatch throws `CorruptObject(id)`. Objects are immutable, so a verified read is cached. |
| Compression | Per-object **Huffman coding** (section 2.9) with a codec byte: `0` = raw, `1` = Huffman. The store falls back to raw when Huffman does not shrink the data, for example on already-compressed PNG/ZIP files. |
| Cache | **LRU cache** of decoded objects, bounded by bytes (default 64 MB). Log, merge-base and tree diff re-read the same commits and trees heavily. |
| Short ids | `resolvePrefix("ab12c")` lists only `objects/ab/`, so it costs O(N/256). It needs at least 4 hex characters. An ambiguous prefix is an error that lists the candidates. |
| Large files | `putFile` uses a streaming SHA-256 and a two-pass Huffman (count frequencies with `uint64_t` counters, then encode). `readBlobTo(id, path)` decodes straight to disk. Memory stays constant regardless of file size. If the file changed between pass 1 and pass 2, pass 2's byte count or hash will not match, and the write is aborted. |
| Interface | `IObjectStore` is an abstract class with two implementations: `FileObjectStore` and `MemoryObjectStore`. The in-memory one makes unit tests fast and lets all 4 members work in parallel from day 2. |
| Platform layer | `util/Platform` (about 80 lines, using `#ifdef _WIN32`) provides `createExclusive(path)` (`CreateFileW(CREATE_NEW)` on Windows, `open(O_CREAT\|O_EXCL)` on POSIX) and `atomicReplace(src, dst)` (`MoveFileExW(MOVEFILE_REPLACE_EXISTING)` on Windows, `rename` on POSIX). Paths are converted with `std::filesystem::u8path` / `.u8string()`. **Do not rely on** `fopen("wx")`: MinGW's legacy `msvcrt` ignores `x`, and narrow Windows paths use the ANSI code page. **Do not rely on** `std::filesystem::rename` to replace an existing file: older MinGW libstdc++ fails with `EEXIST`. |

### 2.5 Refs, HEAD and locking

- **Lock-file protocol** (crash-safe and concurrency-safe):
  1. `Platform::createExclusive("X.lock")`. If the lock already exists, fail with `LockHeld`, **printing the lock path** so a stale lock left by a crash can be deleted by hand.
  2. Write and flush it, then **close the handle**. Windows cannot rename an open file.
  3. Call `Platform::atomicReplace("X.lock", "X")`. Rename within a single directory is atomic on NTFS and POSIX filesystems. Then set `committed_ = true`.
  4. The RAII `~LockFile()` deletes `X.lock` **only if `!committed_`**. After a successful rename, `X.lock` may already be a *new* lock owned by another process.
- **Compare-and-swap ref updates.** `updateRef(name, newId, expectedOldId)` re-reads the ref under the lock and refuses if it changed. Concurrent commits can never silently overwrite each other. `commit` also holds `HEAD.lock` while it resolves and advances the current branch, so it cannot race a `checkout`.
- **Order of writes in every command:** objects first, then index, then refs/HEAD **last**. A crash at any point leaves at most unreferenced objects (which `gc` cleans up), never a ref pointing to a missing object.
- **Ref-name validation** (a subset of `git check-ref-format`). A name is rejected if it:
  - is empty, or is exactly `@` or `HEAD`;
  - starts with `-` or `.`;
  - contains `..`, `//`, a control character, a space, or any of `~ ^ : ? * [ \`;
  - ends with `/`, `.` or `.lock`.

  Branch creation also rejects a **case-insensitive collision** with an existing branch, because on Windows `Dev` and `dev` are the same file.
- **Detached HEAD** is a first-class state, reached with `checkout <hash>`. When you leave a detached HEAD that has commits unreachable from any branch, mgit warns and prints their ids.

### 2.6 Index (staging area)

**Structure.** A `std::vector<IndexEntry>` **sorted by path**. Lookup is a binary search.

```
IndexEntry { std::string path; uint32 mode; uint64 size; int64 mtimeNs; ObjectId id; uint16 flags; }  // flags bit0 = conflicted
File: "MGIX" | version u32 | count u32 | entries (big-endian, length-prefixed paths) | SHA-256 trailer of all preceding bytes
```

| Alternative | Verdict |
|---|---|
| `std::map<string,Entry>` | Rejected: a pointer-heavy red-black tree with a node allocation per entry, poor cache locality, and nothing gained over a sorted vector for this access pattern. |
| `std::unordered_map` | Rejected: unordered, so building trees or diffing against a tree would need a sort every time. |
| **Sorted vector** | **Chosen.** It is contiguous (cache-friendly), O(log n) lookup, serializes in order, and **merge-joins in O(n)** against a flattened tree or a sorted directory scan. Bulk `add .` appends then sorts once (O(n log n)) instead of doing n O(n) inserts. |
| B-tree on disk | Overkill: 100k entries take about 10 MB and fit in memory. |

**Stat cache: the main scalability trick for `status`.** A file whose `(size, mtime)` matches its index entry is assumed unchanged and **is not re-hashed**. `status` on 50k unchanged files therefore costs 50k `stat` calls and no file reads.

**The "racy clean" edge case.** A file edited within the timestamp granularity of the moment it was staged keeps the same `(size, mtime)` pair. Two rules handle it:

- **On read:** if `entry.mtime >= index-file mtime`, re-hash the file.
- **On `Index::save()`:** **smudge** every entry whose `mtime >= save time − granularity` by setting `size = UINT64_MAX`. A later save would otherwise hide an earlier racy edit, and smudging forces a content compare next time.

Store `mtime` as the raw `file_time_type::time_since_epoch()` count. Converting between C++17 `file_clock` and `system_clock` is not portable. The index also **rejects file/directory collisions**: `a` and `a/b` cannot both be present.

**write-tree (index → nested trees) in one O(n) pass using a stack.** The entries are sorted, so all files of a directory are contiguous. Non-root stack frames store their directory **with a trailing `/`**. Otherwise `foobar/x` would wrongly match the directory `foo`.

```
stack = [ (dir="", entries=[]) ]
for e in index (sorted):
    while stack.top.dir != "" and not startsWith(e.path, stack.top.dir):   // dir like "src/util/"
        pop frame, write its tree, add (040000, basename(frame.dir), treeId) to new top
    push a frame for each missing intermediate directory of e.path
    stack.top.entries += (mode, basename(e.path), e.id)
pop and write everything down to the root  →  root tree id
```

Because writes are deduplicated, unchanged subtrees produce existing ids and cost no disk writes.

### 2.7 Working tree, ignore rules and status

- **Scanner.** A manual DFS with `std::filesystem::directory_iterator`. `recursive_directory_iterator` is not used, because it is unordered and follows symlinks.
  - Each directory's children are **sorted bytewise in the index order**.
  - The type is checked with `symlink_status()` first, so symlinks are never followed.
  - The `std::error_code` overloads are used, so an unreadable directory produces a warning instead of a crash.
  - The scanner skips `.mgit/` and **prunes ignored directories** without descending into them (`build/`, `node_modules/`).
  - As in Git, `!` cannot re-include a file inside an ignored directory. This keeps pruning valid.
- **Ignore matcher** for `.mgitignore`:
  - Supported syntax: `#` comments, `!` negation, a leading `/` to anchor, a trailing `/` for directory-only, and `*`, `?`, `**`.
  - **Algorithm:** glob matching by DP over (pattern index, text index) with memoization, O(P·T). `*` stops at `/` and `**` crosses it.
  - Rejected alternative: converting patterns to `std::regex`. It is slow, its behaviour varies between implementations, and it can backtrack exponentially.
- **Status** is a **3-way merge-join** of three sorted sequences:
  - **HEAD tree**, flattened by DFS in O(n) in the core version (the stretch cache-tree would let it skip identical subtrees);
  - **index**;
  - **working tree** scan.

  One linear pass classifies each path as staged-new / staged-modified / staged-deleted / modified / deleted / untracked / conflicted. The cost is O(n + u) stat calls, where u is the number of untracked files, plus the bytes of stat-changed files.
- **Paths.** Internally paths are UTF-8 `std::string` with `/` separators. Windows `\` is normalized on input so that hashes are identical on every OS.
  - A path containing `..`, an empty component, or a `.mgit` component is rejected.
  - Tree entry names `.`, `..`, or names containing `/`, `\` or NUL are rejected on parse. A malicious tree must never be able to write outside the worktree or into `.mgit/`, a real Git CVE class.
  - On Windows, checkout also refuses names containing `:`, Windows reserved device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`–`COM9`, `LPT1`–`LPT9`, with or without an extension), and names ending in `.` or a space.

### 2.8 History: log, checkout, reset, merge-base

**log.** Uses a **max-heap (`std::priority_queue`) keyed by (commit time, generation)**, plus an `unordered_set<ObjectId>` of visited commits.

- Merges are handled correctly: both parents are explored, and a diamond-shaped history prints each commit once.
- The cost is O(V log V) for V printed commits. `-n N` stops after N.
- GitDB's first-parent chain walk is rejected because it cannot represent a DAG.

**checkout `<branch|hash>`.** Applies only what changed between the two trees.

1. Resolve the target: branch, then full hash, then unique short hash.
2. Compute `diffTrees(HEAD tree, target tree)` recursively, skipping subtrees with equal hashes. The cost is O(changed × depth).
3. **Safety check before touching anything:**
   - Every path to be changed must be clean, meaning worktree = index = HEAD.
   - No untracked file may be overwritten.

   On failure, list the offending files and exit 1. Nothing is written.
4. Apply deletions first (pruning empty directories), then writes. This order handles a file turning into a directory or the reverse.
5. Update the index for the changed paths, then save it under `index.lock`.
6. Write HEAD **last**.

| Alternative | Verdict |
|---|---|
| Rewrite the whole worktree | Rejected: O(N) disk writes per checkout. |
| GitDB's "block if anything is dirty" | Rejected as too coarse: Git allows checkout when the dirty files are unaffected, and so does mgit. |

**reset.**

| Mode | Effect |
|---|---|
| `--soft` | Moves the branch ref only. |
| `--mixed` (default) | Also resets the index to the target tree. |
| `--hard` | Also updates the worktree, using the checkout machinery with force. |

Every reset saves `ORIG_HEAD` first, so it can be undone. GitDB's `ROLLBACK` ("new commit with an old tree") corresponds to `reset --hard <c>` and then `reset --soft ORIG_HEAD` and `commit`. It is documented as a recipe, not a separate command.

**merge-base (lowest common ancestor in a DAG).** Uses the paint-down algorithm with a generation max-heap, the same algorithm as Git's:

```
flags  : unordered_map<ObjectId, uint8_t>     // bits P1, P2, STALE (kept per commit, NOT inside heap tuples)
active : count of queued commits that are not STALE   (O(1) loop test; no heap scan)
flags[A] |= P1; flags[B] |= P2; push A, B
while active > 0:
    c = pop max (generation, id)  ;  skip if already processed
    f = flags[c]
    if (f & (P1|P2)) == (P1|P2) and !(f & STALE):  result += c;  f |= STALE   // STALE then flows to parents below
    for p in parents(c):
        if (flags[p] | f) != flags[p]:  flags[p] |= f;  push p                   // one hop at a time, not an eager ancestor walk
result = candidates that are not ancestors of another candidate   // usually a no-op under strict generation order; kept for safety
```

- The cost is O((V+E) log V) over **only** the commits newer than the merge base. Generation order guarantees a descendant is popped before its ancestors.
- Rejected alternative: a naive "collect all ancestors of A into a set, then BFS from B". It is O(entire history) and can return a non-lowest ancestor in criss-cross histories.
- **Criss-cross histories** (more than one best base): mgit picks one base deterministically, the smallest id, and documents this. Git's "recursive/ort virtual base" is out of scope.
- **is-ancestor(a, b)**: an O(1) rejection when `gen(a) > gen(b)`, otherwise a BFS from `b` that prunes commits with `gen < gen(a)`.

### 2.9 Diff and merge algorithms

**Line diff: Myers O((N+M)·D)**, Git's default.

1. **Trim** the common prefix and suffix, O(min(N, M)) after O(bytes) line splitting. Most real edits are local, so this usually removes most of the input.
2. **Intern lines.** An `unordered_map<string_view,int>` maps each distinct line to an int, so every comparison is O(1).
3. **Greedy Myers.** For d = 0, 1, …, extend the furthest-reaching D-path on each diagonal k (array `V[k]`, offset by `max`).
   - At each step, save **only the active diagonals `[-d, d]`**, which is 2d+1 ints, not a full-width copy of `V`. The trace memory is therefore Σ(2d+1) = **O(D²)**.
   - Then **backtrack** to produce the edit script `Keep/Insert/Delete`.
4. **Cap.** If D exceeds `D_cap` (default 2,000, about 4M ints or 16 MB of trace), emit a whole-block replacement **of the trimmed region only**. This is still a correct diff, just not minimal, and it bounds time and memory on pathological input.
   - Stretch goal: the linear-space "middle snake" divide-and-conquer variant of Myers needs only O(N+M) memory and removes the cap.
5. **Output.** Unified format with `@@ -a,b +c,d @@` hunks and 3 lines of context. **Binary detection:** a NUL byte in the first 8 KB prints `Binary files differ`.

| Alternative | Verdict |
|---|---|
| LCS dynamic programming O(N·M) | Rejected: two 20k-line files need 400M cells, more than 1.6 GB. **Kept as a test oracle** for small random inputs. |
| Patience / histogram diff | Rejected: they produce nicer hunks but add complexity. Possible stretch goal. |
| Hunt–Szymanski | Rejected: it is fast when there are few matches and degrades badly otherwise. |

**Three-way tree merge.** A recursive merge-join of the sorted entries of `base`, `ours` and `theirs`. Equal subtree hashes are skipped.

| base | ours | theirs | result |
|---|---|---|---|
| X | X | X | X |
| X | X | Y | Y (only theirs changed) |
| X | Y | X | Y (only ours changed) |
| X | Y | Y | Y (same change on both sides) |
| X | Y | Z | **file-level merge** (diff3), which may conflict |
| – | Y | – | Y (added in ours) |
| – | – | Y | Y (added in theirs) |
| – | Y | Y | Y (same file added on both sides) |
| – | Y | Z | add/add, treated as diff3 with an empty base |
| X | – | X | – (deleted in ours) |
| X | X | – | – (deleted in theirs) |
| X | – | – | – (deleted on both sides) |
| X | – | Y | **modify/delete conflict** (keep Y in the worktree) |
| X | Y | – | **modify/delete conflict** (keep Y in the worktree) |
| dir | file | dir (unchanged subtree) | file (clean) |
| dir | file | dir (modified subtree) | **file/directory conflict** |
| – | dir | file | **file/directory add conflict** |

- **Binary files** (a NUL byte in the first 8 KB): never insert text markers. Keep *ours* in the worktree, flag the entry and report `CONFLICT (binary)`.
- **File mode** (`100644` vs `100755`): if only one side changed the mode, take that side's mode. If the two sides changed it differently, it is a conflict: keep ours and report it.

**diff3 (file-level).** Run Myers twice (base→ours and base→theirs). Partition the base into alternating **stable sync regions**, where both sides match the base, and **unstable intervals** `[bᵢ, bᵢ₊₁)`. The intervals include empty ones (`bᵢ == bᵢ₊₁`) for pure insertions.

- Between stable regions, if only one side changed, take that side.
- If both sides made the same change, take it once.
- Otherwise write `<<<<<<< ours` / `=======` / `>>>>>>> theirs` markers.

**Merge flow:**

- **Refuse** if the index or worktree is dirty. This is simpler and safer than Git's finer rule.
- If the merge base equals the other commit: "Already up to date".
- If the merge base equals HEAD: **fast-forward** (a checkout plus a ref update, with no new commit).
- Otherwise run the 3-way merge:
  - **Clean result:** write a 2-parent commit.
  - **Conflicts:** write the markers to the worktree, flag the entries in the index, write `MERGE_HEAD`, and exit 2. The user edits the files, runs `add` (which clears the flag), then `commit`, which reads `MERGE_HEAD` and writes 2 parents.
- `merge --abort` runs `reset --hard ORIG_HEAD` and deletes `MERGE_HEAD`.
- `commit` refuses while any entry is flagged conflicted.

**Huffman object compression.** Count byte frequencies (`uint64_t`), build the tree with a **min-heap**, and convert it to **canonical codes**: sort by (length, symbol), so only 256 code lengths are stored in the header.

Decoding uses canonical `firstCode[len]` / `count[len]` tables (33 entries each) plus the sorted symbol list, reading bit by bit. An 8–12-bit prefix table can be added as an optimization. Never use a flat 2³² table.

| Edge case | Handling |
|---|---|
| Empty input | Stored raw. |
| Only one distinct symbol | Assigned code length 1. |
| Code length over 32 bits (pathological Fibonacci frequencies) | Falls back to raw. This is simpler than a length-limiting algorithm. |
| Output not smaller than input | Stored raw. |

| Alternative | Verdict |
|---|---|
| DEFLATE / zlib | Rejected: implementing LZ77 plus Huffman is too much, and linking zlib hides the DSA work. LZ77 can be stacked in front of Huffman later. |
| Packfiles + delta compression | Rejected: the best storage density, but far beyond year 2. Listed as future work. |

**GC and fsck (graph traversal).**

- **Mark phase:** a DFS from every root: `refs/**`, `HEAD`, `ORIG_HEAD`, `MERGE_HEAD`, **and every index entry** (staged blobs are not referenced by any commit yet).
- **Sweep phase:** delete unmarked loose objects, and stray `objects/tmp-*` files, older than a grace period (default 2 weeks, `--prune=now` to override). The grace period means a concurrent `add` that has just written a blob is never raced.
- **The sweep is aborted** if the mark phase found any reachable object missing or corrupt. Never delete data while the repository is already damaged.
- If the stretch reflog is implemented, its entries are roots too.
- **fsck** uses the same traversal. It verifies every hash, reports missing links, dangling objects and malformed objects, and exits non-zero on any corruption.

### 2.10 Data structure decision table

| Need | Chosen | Rejected | Reason |
|---|---|---|---|
| Object id | `std::array<uint8_t,32>` value type | `std::string` holding 64 hex chars | Half the memory, no heap allocation, fast `memcmp` compare. Its `std::hash` simply returns the first 8 bytes, because SHA output is already uniformly random. |
| Object lookup on disk | 2-hex fan-out directories | One flat directory; a third-party storage library | Keeps directories small. A library would be a dependency and would hide the algorithm. |
| Visited set (log, gc, LCA) | `std::unordered_set<ObjectId>` | `std::set` | O(1) average instead of O(log n). Order is not needed. |
| Commit ordering | `std::priority_queue` (binary heap) | Sorting all commits | Lazy: `log -n 10` touches about 10 commits, not the whole history. |
| Object cache | LRU = `std::list` + `unordered_map<id, list::iterator>` | Unbounded map; FIFO | O(1) get/put, bounded memory, and it keeps the hot commits and trees. |
| Index / tree entries | Sorted `std::vector` | `std::map`, `unordered_map` | Cache locality, binary search, O(n) merge-joins (section 2.6). |
| Line comparison | Interned `int` ids via `unordered_map<string_view,int>` | Comparing strings directly | Myers does O((N+M)·D) comparisons, which become O(1) each. |
| Myers frontier | `std::vector<int>` indexed by k+max, with the per-d trace slices `[-d, d]` | `std::map<int,int>`; full-width V copies | Dense, contiguous diagonals. The trace memory is O(D²) instead of O((N+M)·D). |
| Huffman | `priority_queue` of nodes, then canonical code table | Storing the tree in the header | Canonical codes need only 256 length bytes, and decoding is table-driven. |
| Ignore matching | Memoized DP | `std::regex` | Linear-ish and predictable; no catastrophic backtracking. |
| Paths | UTF-8 `std::string` with `/` | `std::filesystem::path` everywhere | Same bytes, and therefore the same hashes, on Windows and Linux. Converted to `path` only at the filesystem boundary. |

### 2.11 Edge-case matrix (each must have a test)

| Area | Case | Required behaviour |
|---|---|---|
| Repo | Command run outside a repo; nested repo | Walk up parent directories to find `.mgit`; otherwise "not a mgit repository", exit 128. |
| Repo | `init` in an existing repo | Do nothing, print a message, exit 0 (idempotent). |
| Commit | Nothing staged / empty message / first commit / commit on detached HEAD | "nothing to commit" (exit 1) / refuse / root commit with gen 1 / allowed, with a warning on leaving. |
| Files | Empty file, 0-byte blob | Valid. Its id is fixed and tested. |
| Files | Binary file, NUL bytes, CRLF | Stored byte-exact, with **no line-ending conversion** (a documented decision). Diff says "Binary files differ". |
| Files | Large file (more than 1 GB) | Hashing, compression and checkout (`putFile` / `readBlobTo`) stream it in 64 KB chunks with constant memory. |
| Files | File modified while `add` is reading it | `putFile` pass 2 does not match pass 1 (size or hash), so the operation aborts with "file changed while reading". |
| Files | Windows reserved name (`CON`, `aux.txt`) or `:` in a tree entry | Checkout on Windows refuses with a clear error. Other platforms check it out normally. |
| Files | Empty directory | Not tracked, as in Git (a documented decision). |
| Files | File becomes a directory or the reverse | Checkout deletes first and writes second. Merge reports a conflict. |
| Files | Case-only rename on Windows/macOS | Detected through the case-insensitive path check, with a warning. |
| Files | Symlink, special file | Skipped with a warning. |
| Files | Unicode or space in the name; very long path | UTF-8 round-trip tests; Windows long-path note. |
| Paths | `../x`, absolute path outside the repo, `.mgit/HEAD` | Rejected. |
| Index | Two processes running `add` at once | The second fails cleanly on `index.lock`. |
| Index | Stale `index.lock` left by a crash | `LockHeld` error naming the lock path. Delete it by hand. |
| Index | Modified within the same second as `add` | Racy-clean re-hash. |
| Index | Corrupt index (bad trailer) | "index corrupt", with a hint to run `reset --mixed`. |
| Objects | Truncated or tampered object | Hash mismatch → `CorruptObject(id)`; `fsck` reports it. |
| Objects | Ambiguous short hash | Error listing the candidates. |
| Refs | Invalid or colliding branch name; deleting the current branch; checking out a non-existent ref | Refuse with a specific message, exit 1. |
| Refs | Crash between writing objects and updating a ref | The ref still points to the old valid commit; orphans are removed by `gc`. |
| Checkout | Dirty file affected; untracked file would be overwritten | Abort before writing anything, list the files. |
| Merge | Up to date / fast-forward / clean / conflict / modify-delete / add-add / criss-cross | See section 2.9. Exit codes 0/0/0/2/2/2/0. |
| GC | Staged-but-uncommitted blob; object younger than the grace period | Kept. |

### 2.12 Complexity summary

Notation: n = tracked files, u = untracked (not ignored) files, c = changed files, d = directory depth, W = directory width, L = commits walked.

| Operation | mgit |
|---|---|
| `add` k files | O(bytes(k) + k log k + n) (sort the batch, merge it into the index, save the index) |
| `status` | O(n + u) stat calls + O(n) HEAD flatten + O(bytes of stat-changed files) |
| `commit` | O(n) to build trees from the index (O(c·d) with the stretch cache-tree). **Writes O(c·d) new tree objects**, each O(W) in size. |
| `checkout` / `reset --hard` | Tree diff visits O(c·d) trees, i.e. O(c·d·W) entries (O(n) worst case), plus O(bytes(c)) file writes and O(n) index save |
| `log -n L` | O(L log L) |
| `merge-base` | O((V+E) log V) over commits newer than the base |
| `diff` of a file | O(bytes + (N'+M')·D), with N' and M' the line counts after trimming |
| Storage per commit | O(c·d) new objects |

### 2.13 Error handling and the CLI contract

- Internal layers throw typed exceptions derived from `mgit::Error`: `UserError`, `NotARepo`, `NotFound`, `CorruptObject`, `LockHeld` and `MergeConflict`.
- **One catch boundary in `main()`** maps them to stderr messages and exit codes, the same "exceptions never escape the command boundary" rule that GitDB's console loop follows.
- **Exit codes:**
  - `0`: success.
  - `1`: user or validation error, including `NotFound` and `LockHeld`.
  - `2`: merge conflict.
  - `128`: fatal (`NotARepo`, `CorruptObject`, I/O failure).
- **Output rules:**
  - Results go to stdout and diagnostics to stderr.
  - Output is deterministic: sorted, with no timestamps unless asked for.
  - `--porcelain` gives a stable, tab-separated format for `status`, `log`, `branch` and `diff --stat`.
- There is no pager, no colour and no interactive prompt, so AI agents and scripts can drive mgit directly.

```text
$ mgit init && mgit add . && mgit commit -m "first"
[main (root) 3f9a1c2] first
$ mgit status --porcelain
M	src/app.cpp
?	notes.txt
$ mgit merge feature ; echo $?
CONFLICT (content): src/app.cpp
2
```

### 2.14 Source layout

```
mgit/
  CMakeLists.txt          C++17, -Wall -Wextra -Wpedantic -Werror (MSVC /W4 /WX), ASan+UBSan in Debug
  src/
    main.cpp              entry point and the single error boundary
    cli/                  Command registry, ArgParser, per-command handlers   (B)
    util/                 Error types, Platform (exclusive create, atomic replace, u8path), LockFile, Endian, Clock/Env   (A)
    model/                Sha256, ObjectId, ObjectType, Blob/Tree/Commit codecs   (A)
    store/                IObjectStore, FileObjectStore, MemoryObjectStore, Huffman, LruCache, Gc, Fsck   (A)
    worktree/             Repo (discovery/init/config), Index, Scanner, IgnoreMatcher, WriteTree, Status   (B)
    refs/                 RefStore, RefName (validation), Head   (C)
    history/              CommitBuilder, Log, TreeDiff, Checkout, Reset   (C)
    diff/                 LineInterner, Myers, UnifiedFormatter, DiffCommand   (D)
    merge/                MergeBase, Merge3 (diff3), TreeMerge, MergeCommand   (D)
  tests/
    test_framework.hpp    about 60-line zero-dependency TEST_CASE/CHECK runner
    unit/<module>_test.cpp
    property/             randomized: Myers vs LCS oracle, Huffman round-trip, LCA vs brute force, write-tree round-trip
    e2e/*.sh, *.ps1       golden-output CLI scenarios (MGIT_DATE fixes the hashes)
  bench/mgit_bench.cpp    synthetic repo generator plus timings
```

**Dependency rule.** `util ← model ← store ← {worktree, refs, diff} ← {history, merge} ← cli ← main`. A lower layer never includes a higher one. GitDB follows the same rule: its object layer depends on nothing above it.

---

## Part 3: GitDB's git vs mgit

| Aspect | GitDB (Java) | mgit (C++) | Why it matters |
|---|---|---|---|
| What is versioned | An in-memory key → value working set, lost on exit unless committed | Files in a working directory | Works on real projects. |
| Hash | SHA-1, 40 hex | SHA-256, 64 hex, stored as 32 raw bytes | SHA-1 has had practical collisions since 2017. Implementing SHA-256 is about the same effort. |
| Serialization | Java `writeUTF` (64 KB string limit) | Length header plus NUL-safe binary trees and text commits | No size limits, language-neutral. |
| Tree | **Flat**, one tree holding all entries | **Nested Merkle trees** | Storage per commit O(N) → O(c·d). Identical subtrees are skipped everywhere. |
| Compression | None | Huffman per object with a raw fallback | Smaller repo. A classic DSA component. |
| Object write | `exists` check, then `CREATE_NEW`, no temp file | Temp file + atomic rename | Crash-safe. Concurrent same-content writes are harmless. |
| Integrity | Verified on read | Verified on read, plus `fsck` over the whole repo | Corruption is detected and can be audited. |
| Cache | None | Byte-bounded LRU | Log, merge and diff become several times faster on hot objects. |
| Staging | None (commit snapshots everything) | Index: sorted vector, stat cache, racy-clean check | Partial commits; `status` without re-hashing. |
| Refs | Truncate-and-write; memory mutated first | Lock file + rename + compare-and-swap; written **last** | No empty refs after a crash, no lost updates. |
| Branch-name rules | Rejects only blank names and `/ \| : , \n` | Git-style rules plus a case-collision check | No Windows path breakage. |
| Detached HEAD | Effectively unreachable | Supported, with a warning about orphan commits | Lets you inspect history safely. |
| Commit parents | 1 | 0..n, plus a generation number | Merges, and O(1) ancestry rejection. |
| Log | First-parent chain walk; formatter re-diffs every commit | Heap by time/generation plus a visited set | Correct on a DAG; lazy with `-n`. |
| Diff | Key-set and hash compare between two branch tips | Myers line diff, unified hunks; worktree / index / commit modes | Real content diffs. |
| Checkout | Branch only; blocked if anything is dirty; full reload; HEAD written first | Branch/hash/short hash; per-file safety check; applies only the changes; HEAD written last | O(c·d) instead of O(N); safe ordering. |
| Undo | `ROLLBACK` = new commit with an old tree (discards uncommitted work silently) | `reset --soft/--mixed/--hard` plus `ORIG_HEAD` | Explicit and undoable. |
| Merge | Not supported | LCA paint-down plus 3-way tree merge plus diff3 conflict markers | Branching becomes useful. |
| GC | None (orphan blobs grow forever) | Mark-and-sweep with a grace period | Bounded storage. |
| Concurrency | None | `index.lock` and ref locks | Safe with multiple processes or agents. |
| Interface | Line-based console REPL (`put`, `commit`, …), errors printed as text | Git-style CLI with `--porcelain` and exit codes | Made for terminals, scripts and AI agents. |

---

## Part 4: Work split (4 members, programming only)

Each member owns **one vertical layer** end-to-end: its code, its unit and property tests, its benchmark scenario and its edge-case rows. Effort is balanced at **25 points each**. Points estimate difficulty, not lines of code.

### Sprint 0 (week 1, everyone): agree on the contracts first

Write all the **public headers** listed in section 2.14 together, with signatures, doc comments and the exceptions each function throws, before writing any `.cpp`. Each member also delivers one piece of the skeleton:

| Member | Skeleton deliverable (1 pt each, included in the 25) |
|---|---|
| A | `CMakeLists.txt`, the `util/Error.hpp` hierarchy, and `MemoryObjectStore` (so everyone can test from day 2) |
| B | `main.cpp` boundary, `ArgParser`, and command registry with stub commands |
| C | `tests/test_framework.hpp` and the e2e script runner (golden-file compare) |
| D | `bench/mgit_bench.cpp` harness (repo generator plus timer table) |

**Contract sketch** (to be finalized in Sprint 0):

```cpp
// model/object_id.hpp (A)
struct ObjectId { std::array<std::uint8_t,32> bytes{}; static ObjectId fromHex(std::string_view); std::string hex() const; };
// store/object_store.hpp (A)
class IObjectStore { public: virtual ~IObjectStore() = default;
  virtual ObjectId put(ObjectType, std::string_view payload) = 0;          // dedupes; atomic
  virtual ObjectId putFile(const std::filesystem::path&) = 0;              // streaming blob
  virtual RawObject get(const ObjectId&) const = 0;                        // throws CorruptObject/NotFound
  virtual void readBlobTo(const ObjectId&, const std::filesystem::path&) const = 0;  // streaming checkout
  virtual bool contains(const ObjectId&) const = 0;
  virtual ObjectId resolvePrefix(std::string_view hex) const = 0; };
// worktree/index.hpp (B)
class Index { public: static Index load(const Repo&); void save(const Repo&) const;
  const IndexEntry* find(std::string_view path) const; void upsert(IndexEntry); bool remove(std::string_view);
  const std::vector<IndexEntry>& entries() const; };
ObjectId writeTree(const Index&, IObjectStore&);
// refs/ref_store.hpp (C)
class RefStore { public: Head head() const; std::optional<ObjectId> resolve(std::string_view rev) const;
  void updateRef(std::string_view ref, ObjectId next, std::optional<ObjectId> expectedOld);   // CAS under lock
  void setHead(Head); std::vector<std::pair<std::string,ObjectId>> branches() const; };
// history/tree_diff.hpp (C)
std::vector<TreeChange> diffTrees(const IObjectStore&, std::optional<ObjectId> a, std::optional<ObjectId> b);
// diff/myers.hpp, merge/merge_base.hpp (D)
std::vector<Edit> myersDiff(const std::vector<int>& a, const std::vector<int>& b, int dCap = 2000);
std::optional<ObjectId> mergeBase(const IObjectStore&, ObjectId a, ObjectId b);
```

### Member A: Storage and hashing (object store)

| # | Task | Algorithms / data structures | Pts |
|---|---|---|---|
| A0 | Skeleton (see above) | n/a | 1 |
| A1 | `Sha256`: streaming `update()`/`finish()`, NIST test vectors (`""`, `"abc"`, 1M×`a`) | Bit operations, message padding | 4 |
| A2 | `ObjectId`, hex codec, and Blob/Tree/Commit **serialize + parse with validation** (tree-name rules, mode whitelist, sort order, author-field rules) | Byte parsing, sorting with the `/` rule | 4 |
| A3 | `util/Platform` (exclusive create, atomic replace, u8path) + `util/LockFile` (RAII, `committed_` flag) + `FileObjectStore`: fan-out, temp file + rename, dedup, verify-on-read, `putFile`/`readBlobTo` streaming, `resolvePrefix` | Hashing, filesystem atomicity | 5 |
| A4 | `Huffman`: frequency count, min-heap tree, canonical codes, bit writer/reader, canonical decode tables, raw fallback and its edge cases | **Min-heap, binary tree, greedy** | 5 |
| A5 | `LruCache<ObjectId, Object>`, byte-bounded, wired into the store | **Hash map + doubly linked list** | 2 |
| A6 | `hash-object` and `cat-file -t/-p` (week 3, useful for everyone's debugging); then `fsck` (verify every object, check generations, report dangling objects) and `gc` (mark-and-sweep, grace period, `--dry-run`, abort when damage is found) | **DFS reachability (graph traversal)** | 4 |
| | **Tests:** SHA vectors; Huffman property round-trip on 10k random buffers (empty, 1 byte, 1 symbol, random, skewed); codec fuzz (truncated or bad input must throw, never crash); store crash simulation (stray temp file); LRU eviction order; gc keeps staged blobs and young objects. **Bench:** objects/sec for put/get, compression ratio on a source tree. | | **25** |

### Member B: Working tree and staging

| # | Task | Algorithms / data structures | Pts |
|---|---|---|---|
| B0 | Skeleton (see above) | n/a | 1 |
| B1 | `Repo`: `init`, upward discovery of `.mgit`, `-C`, `config` key=value, author resolution (config → env → error) | Path walk | 3 |
| B2 | `Index`: sorted vector, binary file format with a SHA trailer, `index.lock`, stat cache, racy-clean rule, conflict flag | **Sorted array + binary search** | 5 |
| B3 | `Scanner` + `IgnoreMatcher` (`*`, `?`, `**`, `!`, anchors, directory-only, directory pruning) | **Memoized DP glob matching**, DFS | 5 |
| B4 | `add` and `rm [--cached]`; path normalization and rejection rules. **B4a** (weeks 2–3): explicit file paths. **B4b** (after B3): directories, `.`, and deletions of tracked files | Batch sort, then merge into the index | 3 |
| B5 | `status` (plus `--porcelain`): 3-way merge-join of HEAD / index / worktree | **Merge-join of sorted sequences** | 4 |
| B6 | `writeTree`: index → nested trees in one pass; `write-tree` command | **Stack-based grouping** | 4 |
| | **Tests:** index save/load round-trip, corrupt trailer; glob matcher table (40+ patterns); write-tree vs a recursive reference implementation on random path sets; status matrix (every state). **Bench:** `status` on 10k/50k files with 0 and 1% changes. | | **25** |

### Member C: Refs and history

| # | Task | Algorithms / data structures | Pts |
|---|---|---|---|
| C0 | Skeleton (see above) | n/a | 1 |
| C1 | `RefStore` (on top of A's `LockFile`): HEAD (symbolic or detached), CAS `updateRef`, `RefName` validation, case-collision check, `rev-parse` | Compare-and-swap under a lock | 4 |
| C2 | `commit`: tree from B6, parents (HEAD + `MERGE_HEAD`), generation number, author/timezone, `MGIT_DATE`, "nothing to commit", refusal while conflicted, `HEAD.lock` | DAG node creation | 4 |
| C3 | `log [-n] [--oneline] [--porcelain]` | **Priority queue + hash set** | 3 |
| C4 | `branch` create/list/delete (refuses to delete the current branch) | n/a | 2 |
| C5 | `diffTrees`: recursive merge-join that skips equal subtree hashes. Delivered **by week 4**; also used by D2 | **Recursive merge-join on a Merkle tree** | 3 |
| C6 | `checkout`: resolve target, safety check, ordered apply (deletes then writes), streaming `readBlobTo`, index update, HEAD last, Windows name checks, detached-HEAD orphan warning | Uses C5 | 6 |
| C7 | `reset --soft/--mixed/--hard` + `ORIG_HEAD` (reuses the checkout machinery) | n/a | 2 |
| | **Tests:** ref-name table (30+ names); CAS conflict; lock held and stale lock; log over a hand-built diamond DAG (each commit printed once, in order); diffTrees vs a brute-force flatten-and-compare on random trees; checkout safety matrix and file↔directory swaps; reset modes. **Bench:** `log` over 10k commits; `checkout` between branches differing in 1% of 10k files. | | **25** |

### Member D: Diff and merge

| # | Task | Algorithms / data structures | Pts |
|---|---|---|---|
| D0 | Skeleton (see above) | n/a | 1 |
| D1 | `LineInterner` + `Myers`: prefix/suffix trimming, greedy forward pass with `[-d, d]` trace slices, backtracking, `D_cap` | **Myers O(ND) shortest edit path**, hashing | 7 |
| D2 | `UnifiedFormatter` (hunks, context 3, binary detection) and the `diff` command: worktree↔index, `--cached` index↔HEAD, commit↔commit (uses C5), `--stat` | n/a | 4 |
| D3 | `mergeBase` (paint-down with a per-commit flag map, active counter and generation heap) + `isAncestor` | **LCA in a DAG, priority queue** | 5 |
| D4 | `Merge3` (diff3 sync regions and conflict markers; plain text, so it can start in week 4) + `TreeMerge` (the full rules table in section 2.9: file/directory, binary and mode conflicts) | **diff3**, 3-way merge-join | 6 |
| D5 | `merge` command: up to date, fast-forward (via C6), clean 2-parent commit, conflict state (`MERGE_HEAD`, index flags, exit 2), `--abort` | n/a | 2 |
| | **Tests:** Myers vs the LCS-DP oracle on 5k random small pairs (the edit-script length must equal N+M−2·LCS, and applying the script must reproduce b); diff3 golden cases; mergeBase vs a brute-force ancestor-set intersection on random DAGs (including criss-cross); the full tree-merge rules table. **Bench:** diff of 20k-line files with 0.1/1/10% edits; merge-base across 10k commits. | | **25** |

> **Balance note.** D owns the three algorithmically hardest pieces (Myers, LCA and diff3), so D has **fewer tasks, each with more points**. Tree diff, gc and fsck went to C and A, which are their natural owners. The points reflect difficulty, not line count.

### Timeline and integration milestones

| Week | A | B | C | D | Milestone (verified by an e2e script) |
|---|---|---|---|---|---|
| 1 | A0, A1 (start) | B0, B1 (start) | C0, C1 (start) | D0, D1 (start) | Headers agreed; skeleton builds; `MemoryObjectStore` usable by the end of the week |
| 2–3 | A1, A2, A3, A6 part 1 (`hash-object`, `cat-file`) | B1, B2, B6, B4a | C1, C2, C3, C5 (start) | D1, D2 formatter | **M1:** `init → add <file> → commit → log` works on disk |
| 4–5 | A4, A5 | B3, B4b, B5 | C5 (done by week 4), C4, C6 | D2 `diff` command, D3, D4 diff3 part | **M2:** branch / checkout / status / diff / `add .` with ignore rules |
| 6–7 | A6 part 2 (`fsck`, `gc`) | B hardening (racy-clean smudging, porcelain, path edge cases) | C7, checkout hardening | D4 TreeMerge, D5 | **M3:** merge with conflicts, reset, gc, fsck |
| 8 | All | All | All | All | Buffer, then edge-case matrix (section 2.11) green, sanitizers clean, bench table recorded |

**Critical path:** A2/A3 (real store), then C5 (tree diff), then C6 (checkout), then D5 (merge, which uses checkout for fast-forward).

- Until A3 lands, everyone develops against `MemoryObjectStore`.
- Tree diff and checkout are both owned by C, so the critical path has no hand-off between members.
- Merge's riskiest part, diff3, is pure text, so D can build and test it in weeks 4–5 without waiting for checkout.
- Week 1 is deliberately light (headers plus skeleton). A1 and B1 spill into week 2.

**Working rules (programming):**

- One feature branch per task ID (for example `A4-huffman`).
- Every merge to `main` needs one review from the next member in rotation (A→B→C→D→A) and green unit and e2e tests.
- A module's public header changes only with the agreement of every member who depends on it.
- No module reads `.mgit/` files outside its own layer. For example, only `RefStore` touches `refs/`.
- Definition of done for each task:
  - Code and tests are merged.
  - Its edge-case rows from section 2.11 have tests.
  - It builds with no warnings.
  - ASan/UBSan runs are clean.

---

## Appendix: Why this is the "best scalable" design that is still year-2 friendly

- **The asymptotic wins come from structure, not cleverness.** Merkle subtree sharing, a stat cache, generation numbers, lazy heaps and an LRU cache are each simple on their own, but together they make every everyday command scale with *what changed* rather than with *repo size*.
- **Every hard problem has a textbook answer:**
  - Myers diff for diffing.
  - Paint-down LCA for the merge base.
  - diff3 for merging.
  - Huffman for compression.
  - DFS mark-and-sweep for garbage collection.
  - Memoized DP for glob matching.
- **What is left out of the core scope** (and why):
  - Packfiles/delta compression and zlib are too complex for the scope.
  - Recursive merge for criss-cross histories is rare and complex.
  - Rename detection is O(n²) similarity.
  - Multi-threading comes after correctness.

  Some of these are optional stretch items in section 2.1. Each one fits behind an existing interface later, for example a new `IObjectStore` or a new codec byte, without redesigning anything.
