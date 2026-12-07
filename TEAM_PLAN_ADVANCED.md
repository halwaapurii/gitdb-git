# mgit: Team Plan for the Advanced Design (secondary)

> Work split for the advanced design in ADVANCED_OPTIONS.md. The default team plan is [TEAM_PLAN.md](TEAM_PLAN.md).

A Git-style VCS in C++17, console only, no third-party dependencies. Each role is 25 points; points measure difficulty, not line count. Rationale and edge cases are in [ADVANCED_OPTIONS.md](ADVANCED_OPTIONS.md) (§ refs).

| Role | Owns | Name |
|---|---|---|
| A | Object store, SHA-256, Huffman, LRU, gc/fsck | |
| B | Repo setup, index, worktree scan, ignore rules, add/rm/status, write-tree, CLI | |
| C | Refs/HEAD, commit, log, tree diff, checkout, reset | |
| D | Myers diff, diff output, merge base, diff3, tree merge, merge command | |

**On-disk formats (shared knowledge, §2.2–2.3):**
- **Object id:** `SHA-256("<type> <size>\0" + payload)`, held in memory as `std::array<uint8_t,32>`.
- **Object file:** `.mgit/objects/ab/<62 hex>`, laid out as `[codec:1][rawSize:8][payload]`. Codec is 0 = raw, 1 = Huffman.
- **Tree:** repeated `<mode> <name>\0<32 raw bytes>`, sorted by name, with directories compared as `name + "/"`.
- **Commit:** text lines `tree`, `parent` ×0..n, `author <name> <<email>> <epoch> <±hhmm>`, `generation <n>`, then a blank line and the message.
- **Refs:** `refs/heads/<name>` holds 64 hex characters. `HEAD` holds `ref: refs/heads/<b>` or a bare hash.

---

## A: Storage

| ID | Task | Pts | Weeks |
|---|---|---|---|
| A0 | CMake (C++17, `-Wall -Wextra -Wpedantic -Werror`, ASan/UBSan in Debug), `mgit::Error` hierarchy, `MemoryObjectStore` | 1 | 1 |
| A1 | SHA-256 | 4 | 1–2 |
| A2 | Object codecs | 4 | 2–3 |
| A3 | Platform layer, LockFile, FileObjectStore | 5 | 2–3 |
| A4 | Huffman codec | 5 | 4–5 |
| A5 | LRU cache | 2 | 4–5 |
| A6 | `hash-object`, `cat-file`, `fsck`, `gc` | 4 | 3, 6–7 |

**A1 SHA-256 (FIPS 180-4).**
- Streaming `update(span)` / `finish()`.
- 512-bit blocks, 64-round compression, big-endian length padding.
- Test vectors: `""`, `"abc"`, 1,000,000 × `"a"`, and inputs that split across the block boundary.

**A2 Codecs.**
- `serialize` and `parse` for Blob, Tree and Commit.
- `parse` validates:
  - modes are in {100644, 100755, 040000};
  - tree names are not `.` or `..` and contain no `/`, `\` or NUL;
  - entries are strictly sorted with no duplicates;
  - author fields contain no `\n`, `\r`, `<` or `>`.
- Bad input throws `CorruptObject` and never causes undefined behaviour.

**A3 Storage.**
- `Platform::createExclusive`:
  - Windows: `CreateFileW(CREATE_NEW)`.
  - POSIX: `open(O_CREAT|O_EXCL)`.
- `Platform::atomicReplace`:
  - Windows: `MoveFileExW(MOVEFILE_REPLACE_EXISTING)`.
  - POSIX: `rename`.
- UTF-8 paths via `u8path`.
- `LockFile` (RAII):
  - create `X.lock`, write, close, then replace `X`;
  - set `committed_` after the replace; the destructor removes the lock only if `!committed_`.
- `FileObjectStore::put`:
  - stream into `objects/tmp-*` while hashing;
  - if the object exists, delete the temp file;
  - otherwise `atomicReplace` it into place.
- `get` decodes and **re-hashes**; a mismatch throws `CorruptObject`.
- `putFile` / `readBlobTo` stream in 64 KB chunks, so memory stays constant.
- `resolvePrefix` needs at least 4 hex characters. It scans only `objects/<2 hex>/` (O(N/256)); an ambiguous prefix is an error that lists the candidates.

**A4 Huffman.**
- Count frequencies with `uint64_t[256]`.
- Build the tree with a min-heap (`std::priority_queue`).
- Compute code lengths, then canonical codes: sort by (length, symbol) and store only the 256 length bytes.
- Bit writer/reader. Decode with canonical `firstCode[len]` / `count[len]` tables, never a 2³² table.
- Fall back to raw when:
  - the input is empty;
  - a code would exceed 32 bits;
  - the output is not smaller than the input.
- If there is a single distinct symbol, it gets length 1.
- `putFile` is two passes (count, then encode). Pass 2 must match pass 1's size and hash, otherwise abort.

**A5 LRU.**
- `std::list<pair<ObjectId,Object>>` + `unordered_map<ObjectId, list::iterator>`, giving O(1) get and put.
- Bounded by total bytes (default 64 MB).
- `std::hash<ObjectId>` returns the first 8 bytes; they are already uniformly random.

**A6 Tools.**
- `hash-object` and `cat-file -t/-p` (week 3, a debugging aid for everyone).
- `fsck`:
  - verifies every object's hash;
  - checks commit `generation == 1 + max(parent gens)`;
  - reports missing and dangling objects;
  - exits non-zero on corruption.
- `gc`:
  - **mark:** iterative DFS from all refs, HEAD, ORIG_HEAD, MERGE_HEAD **and index entries**, with an `unordered_set` of visited ids;
  - **sweep:** delete unmarked objects and `tmp-*` files older than the grace period (default 2 weeks; override with `--prune=now`);
  - `--dry-run`; abort if the mark phase hits any missing or corrupt object.

**Tests:**
- SHA vectors.
- Huffman round-trip property test on 10k random buffers (empty, 1 byte, 1 symbol, skewed).
- Codec fuzzing: truncated or garbage input must throw, never crash.
- Stray temp file left after a simulated crash.
- LRU eviction order.
- gc keeps staged blobs and young objects.

**Bench:** put/get ops per second; compression ratio on a source tree.

---

## B: Worktree and index

| ID | Task | Pts | Weeks |
|---|---|---|---|
| B0 | `main()` single catch boundary → exit codes (0 ok, 1 user error, 2 conflict, 128 fatal), `ArgParser`, command registry | 1 | 1 |
| B1 | Repo init/discovery/config | 3 | 1–2 |
| B2 | Index | 5 | 2–3 |
| B3 | Scanner + ignore matcher | 5 | 4–5 |
| B4 | `add` / `rm` (B4a: files, weeks 2–3; B4b: dirs and `.`, weeks 4–5) | 3 | 2–5 |
| B5 | `status` | 4 | 4–5 |
| B6 | write-tree | 4 | 2–3 |

**B1 Repo.**
- `init` creates the `.mgit` layout and is idempotent.
- Discovery walks up parent directories until it finds `.mgit`; `-C <dir>` overrides the start directory.
- `config` is a `key = value` file.
- Author resolution: config, then `MGIT_AUTHOR_NAME` / `MGIT_AUTHOR_EMAIL`, then an error.
- `MGIT_DATE` overrides the clock, so tests get reproducible hashes.

**B2 Index (§2.6).**
- `std::vector<IndexEntry>` sorted by path; `find` is a binary search, O(log n).
- `IndexEntry` = `{path, mode, size, mtimeNs, id, flags}`, where `flags` bit 0 means conflicted.
- File: `"MGIX"` | version | count | big-endian entries | SHA-256 trailer.
- Saved under `index.lock`.
- **Stat cache:** if `(size, mtime)` matches the file, skip re-hashing.
- **Racy-clean:**
  - re-hash when `entry.mtime >= index mtime`;
  - on save, smudge entries with `mtime >= saveTime − granularity` by setting `size = UINT64_MAX`.
- Store `mtime` as the raw `file_time_type` tick count.
- Reject file/directory collisions (`a` and `a/b`).

**B3 Scanner + ignore (§2.7).**
- Manual DFS with `directory_iterator`. Do not use `recursive_directory_iterator`: it is unordered and follows symlinks.
- Sort children bytewise in the index order.
- Use `symlink_status`; symlinks are skipped with a warning.
- Use the `error_code` overloads.
- Skip `.mgit/`, and prune ignored directories without descending into them.
- **Glob matcher:** memoized DP over (pattern index, text index), O(P·T).
  - `*` does not match `/`; `**` does; `?` matches one character.
  - A leading `/` anchors the pattern; a trailing `/` matches directories only; `!` negates; `#` starts a comment.
  - As in Git, `!` cannot re-include a file under an ignored directory.

**B4 add/rm.**
- Normalize paths to UTF-8 with `/`.
- Reject `..`, absolute paths outside the repo, and any `.mgit` component.
- Hash with `putFile`.
- Batch the new entries, sort once (O(k log k)), merge into the index (O(n)), save.
- `add .` also stages deletions of tracked files.
- `rm [--cached]`.

**B5 status.**
- One linear 3-way merge-join over three sorted sequences:
  - the HEAD tree flattened by DFS;
  - the index;
  - the worktree scan.
- Each path is classified as: staged new / modified / deleted, unstaged modified / deleted, untracked, or conflicted.
- Cost: O(n + u) stat calls plus the bytes of files whose stat changed.
- `--porcelain` output is tab-separated.

**B6 write-tree (§2.6).**
- A single pass over the sorted index using a stack of directory frames. Non-root frame directories keep a trailing `/` (`"src/"`), so `foobar/x` cannot match the frame `foo`.
- On leaving a directory, write its tree and add `(040000, name, id)` to the parent frame.
- Store dedup makes unchanged subtrees free.
- Exposed as the `write-tree` command.

**Tests:**
- Index round-trip and corrupt trailer.
- 40+ glob cases.
- write-tree vs a recursive reference implementation on random path sets.
- A full status-state matrix.

**Bench:** `status` on 10k/50k files with 0% and 1% changed.

---

## C: History

| ID | Task | Pts | Weeks |
|---|---|---|---|
| C0 | Test framework (`TEST_CASE`/`CHECK`, about 60 lines) + e2e runner (run the CLI, diff against golden output) | 1 | 1 |
| C1 | RefStore | 4 | 1–3 |
| C2 | commit | 4 | 2–3 |
| C3 | log | 3 | 2–3 |
| C4 | branch | 2 | 4–5 |
| C5 | Tree diff | 3 | 3–4 |
| C6 | checkout | 6 | 4–5 |
| C7 | reset | 2 | 6–7 |

**C1 RefStore (§2.5).**
- `head()` returns either a symbolic branch or a detached id.
- `resolve(rev)` tries, in order: `HEAD`, branch, full hash, unique short hash.
- `updateRef(ref, new, expectedOld)` is a **compare-and-swap** under `ref.lock`: re-read the ref and refuse if it changed.
- Name validation rejects:
  - empty, `@`, `HEAD`;
  - a leading `-` or `.`;
  - `..`, `//`, control characters, spaces, or any of `~^:?*[\`;
  - a trailing `/`, `.` or `.lock`;
  - a case-insensitive collision with an existing branch.
- Also provides `rev-parse`.

**C2 commit.**
- Refuse if:
  - any index entry is flagged conflicted;
  - the tree equals HEAD's tree ("nothing to commit");
  - the message is empty.
- Tree comes from write-tree (B6).
- Parents are HEAD plus `MERGE_HEAD` if present (then delete `MERGE_HEAD`).
- `generation = 1 + max(parent gens)`; a root commit has 1.
- Timezone offset via `localtime` / `gmtime`.
- Hold `HEAD.lock`, then CAS the branch.
- Write order: objects, then the ref.

**C3 log.**
- A max-heap keyed by (commit time, generation) plus an `unordered_set` of visited commits.
- Handles merges and diamond-shaped histories; each commit is printed once.
- `-n N` stops early, so the cost is O(L log L).
- Supports `--oneline` and `--porcelain`.

**C4 branch.**
- Create at HEAD or at a given rev.
- List with `*` marking the current branch.
- `-d` refuses to delete the current branch.

**C5 diffTrees (§2.8).**
- Recursive merge-join of two sorted tree entry lists.
- Equal ids are skipped without descending, giving O(c·d) tree visits.
- Emits `{path, oldId?, newId?, oldMode, newMode}`.
- Handles file↔directory changes.
- Also used by D2.

**C6 checkout (§2.8).**
1. Resolve the target.
2. Run `diffTrees(HEAD, target)`.
3. **Safety check before writing anything:**
   - every affected path must be clean (worktree = index = HEAD);
   - no untracked file may be overwritten.

   If the check fails, list the files and exit 1.
4. Apply deletions first (pruning empty directories), then writes via `readBlobTo`.
5. Update the index for the changed paths.
6. Write HEAD **last**.

Also:
- Windows: reject `:`, reserved device names (`CON`/`NUL`/`COM1`…), and names ending in `.` or a space.
- Detached HEAD: warn about commits unreachable from any branch when leaving.

**C7 reset.**
- Saves `ORIG_HEAD` first.
- `--soft` moves the ref; `--mixed` also resets the index to the target tree; `--hard` also updates the worktree using the C6 machinery with force.

**Tests:**
- 30+ ref names.
- CAS conflict; stale lock.
- Log over a hand-built diamond DAG.
- diffTrees vs brute-force flatten-and-compare on random trees.
- Checkout safety matrix; file↔directory swaps.

**Bench:** `log` over 10k commits; checkout between branches that differ in 1% of 10k files.

---

## D: Diff and merge

| ID | Task | Pts | Weeks |
|---|---|---|---|
| D0 | Bench harness: synthetic repo generator (N files, depth, K commits, p% churn) + timing table | 1 | 1 |
| D1 | Myers diff | 7 | 1–3 |
| D2 | Diff output + `diff` command | 4 | 3–5 |
| D3 | Merge base | 5 | 4–5 |
| D4 | diff3 + tree merge | 6 | 4–7 |
| D5 | `merge` command | 2 | 6–7 |

**D1 Myers (§2.9).**
1. Split lines (O(bytes)) and intern them via `unordered_map<string_view,int>`, so every comparison is an int compare.
2. Trim the common prefix and suffix, O(min(N, M)).
3. Greedy forward pass: for d = 0…D, set `V[k]` = furthest x on diagonal k, with `V` a `std::vector<int>` offset by max. Save **only the `[-d, d]` slice** per d, so the trace is O(D²) memory.
4. Backtrack through the slices to build the `Keep/Insert/Delete` edit script.
5. If D exceeds `D_cap` (default 2000, about 16 MB), emit a whole-block replace for the trimmed region.

Overall O((N+M)·D) time. Stretch: the linear-space middle-snake variant.

**D2 Output.**
- Group edits into unified hunks (`@@ -a,b +c,d @@`) with 3 lines of context, merging nearby hunks.
- A NUL byte in the first 8 KB prints `Binary files differ`.
- `diff` modes:
  - worktree vs index (default);
  - `--cached` (index vs HEAD);
  - `<a> <b>` (commit vs commit, using C5);
  - `--stat`.

**D3 Merge base (§2.8).**
- **Paint-down LCA:**
  - `flags`: `unordered_map<ObjectId,uint8_t>` with bits P1, P2, STALE;
  - a max-heap on (generation, id);
  - an `active` counter of queued non-STALE commits.
- Loop: pop c; if c has P1|P2 and is not STALE, it is a result and becomes STALE; propagate c's flags to its parents and push any parent whose flags changed. Stop when `active == 0`.
- Then drop any candidate that is an ancestor of another.
- Criss-cross histories: pick the smallest id deterministically.
- Cost: O((V+E) log V) over commits newer than the base.
- `isAncestor(a, b)`: rejected in O(1) if `gen(a) > gen(b)`; otherwise BFS from b, pruning commits with `gen < gen(a)`.

**D4 diff3 + tree merge (§2.9).**
- **diff3:**
  1. Run Myers base→ours and base→theirs.
  2. Partition the base into stable sync regions (both sides match the base) and unstable intervals `[bᵢ, bᵢ₊₁)`, including empty ones for pure insertions.
  3. For each interval:
     - only one side changed → take it;
     - both made the same change → take it once;
     - otherwise → `<<<<<<< ours` / `=======` / `>>>>>>> theirs`.
- **Tree merge:**
  - recursive 3-way merge-join of base/ours/theirs entries; skip subtrees where the ids are equal;
  - apply the full rules table in §2.9: one-sided change, same change, add/add, modify/delete, file/directory, both deleted;
  - binary files: keep ours and flag the entry, no markers;
  - modes: one-sided change wins; if both sides changed it differently, it is a conflict.

**D5 merge.**
- Refuse if the index or worktree is dirty.
- base == theirs → "Already up to date".
- base == HEAD → fast-forward (checkout plus ref update).
- Otherwise run the tree merge:
  - **clean:** write a 2-parent commit;
  - **conflicts:** write markers, flag the index entries, write `MERGE_HEAD` and `ORIG_HEAD`, exit 2.
- `--abort` = `reset --hard ORIG_HEAD` + delete `MERGE_HEAD`.

**Tests:**
- Myers vs an LCS-DP oracle on 5k random small pairs:
  - script length = N + M − 2·LCS;
  - applying the script reproduces b.
- diff3 golden cases.
- Merge base vs brute-force ancestor-set intersection on random DAGs, including criss-cross.
- The full tree-merge rules table.

**Bench:** diffing 20k-line files with 0.1/1/10% edits; merge base across 10k commits.

---

## Dependencies

| Needed by | Provided by | Due |
|---|---|---|
| Everyone | A: `MemoryObjectStore` | End of week 1 |
| Everyone | A: `FileObjectStore`, `LockFile`, `cat-file` | End of week 3 |
| C2 commit | B: write-tree, Index API | End of week 3 |
| B5 status | C: HEAD/ref resolution | End of week 3 |
| D2 commit diff | C5 `diffTrees` | End of week 4 |
| D5 fast-forward / abort | C6 checkout, C7 reset | Weeks 5 / 7 |
| D5 conflict marking | B: index conflict flag | End of week 5 |
| A6 gc roots | B: index entries; C: ref list | Week 6 |

**Critical path:** A3 → C5 → C6 → D5. D builds diff3 on plain text in weeks 4–5, without waiting on checkout.

## Milestones

| End of week | Must work |
|---|---|
| 1 | Shared headers agreed (Part 4 contract sketch), skeleton builds, `ctest` runs |
| 3 | `init`, `add <file>`, `commit -m`, `log`, `cat-file` |
| 5 | `branch`, `checkout`, `status`, `diff`, `add .` with `.mgitignore` |
| 7 | `merge` (fast-forward, clean, conflict, `--abort`), `reset`, `gc`, `fsck` |
| 8 | Buffer; all §2.11 edge-case tests pass; ASan/UBSan clean; benchmark table recorded |

## Workflow

- One branch per task (`A4-huffman`). PR into `main` with one reviewer, rotating A→B→C→D→A. Green tests required.
- Changing a shared header requires agreement from everyone who uses it.
- A module writes only its own on-disk files: objects belong to A, the index to B, refs and HEAD to C.
- Done means merged, unit and e2e tested (including that task's §2.11 rows), zero warnings and clean under the sanitizers.
- If a task is clearly bigger than its points, flag it early so it can be rebalanced.
