# mgit: Team Plan

A Git-style VCS in C++17, console only. The details for every task are in [CPP_GIT_PLAN.md](CPP_GIT_PLAN.md) (§ numbers below).

| Role | Owns | Name |
|---|---|---|
| A | Object store, hashing, compression, gc/fsck | |
| B | Repo setup, index, worktree scan, add/rm/status, write-tree, CLI | |
| C | Refs/HEAD, commit, log, tree diff, checkout, reset | |
| D | Line diff, diff command, merge base, 3-way merge | |

Each role is 25 points. Points measure difficulty, not line count.

---

## A: Storage

| ID | Task | Key DS/algorithm | Pts | Weeks |
|---|---|---|---|---|
| A0 | CMake, `Error` hierarchy, `MemoryObjectStore` | n/a | 1 | 1 |
| A1 | Streaming SHA-256 + NIST vectors | n/a | 4 | 1–2 |
| A2 | Blob/Tree/Commit encode/decode + validation (§2.3) | n/a | 4 | 2–3 |
| A3 | `Platform` (exclusive create, atomic replace), `LockFile`, `FileObjectStore`, streaming, prefix lookup (§2.4, §2.5) | n/a | 5 | 2–3 |
| A4 | Huffman codec with raw fallback (§2.9) | Min-heap, canonical codes | 5 | 4–5 |
| A5 | Byte-bounded object cache | LRU (hash map + list) | 2 | 4–5 |
| A6 | `hash-object`, `cat-file` (week 3); `fsck`, `gc` (weeks 6–7) | DFS mark-and-sweep | 4 | 3, 6–7 |

## B: Worktree and index

| ID | Task | Key DS/algorithm | Pts | Weeks |
|---|---|---|---|---|
| B0 | `main()` error boundary, arg parser, command registry | n/a | 1 | 1 |
| B1 | `init`, repo discovery, config/author | n/a | 3 | 1–2 |
| B2 | Index: binary format, stat cache, racy-clean handling, lock (§2.6) | Sorted vector + binary search | 5 | 2–3 |
| B3 | Scanner + `.mgitignore` (§2.7) | DFS, memoized glob DP | 5 | 4–5 |
| B4 | `add`/`rm`: files first (B4a, weeks 2–3), then dirs and `.` (B4b, weeks 4–5) | n/a | 3 | 2–5 |
| B5 | `status` + `--porcelain` | 3-way merge-join | 4 | 4–5 |
| B6 | write-tree: index → nested trees | Stack grouping | 4 | 2–3 |

## C: History

| ID | Task | Key DS/algorithm | Pts | Weeks |
|---|---|---|---|---|
| C0 | Test framework + e2e golden-output runner | n/a | 1 | 1 |
| C1 | `RefStore`: HEAD, CAS ref updates, name validation, `rev-parse` (§2.5) | n/a | 4 | 1–3 |
| C2 | `commit`: generation numbers, `MERGE_HEAD` parents | n/a | 4 | 2–3 |
| C3 | `log [-n] [--oneline]` | Priority queue + visited set | 3 | 2–3 |
| C4 | `branch` create/list/delete | n/a | 2 | 4–5 |
| C5 | `diffTrees`, skipping equal subtrees | Recursive merge-join | 3 | 3–4 |
| C6 | `checkout` (branch/hash): safety check, ordered apply, HEAD last (§2.8) | n/a | 6 | 4–5 |
| C7 | `reset --soft/--mixed/--hard`, `ORIG_HEAD` | n/a | 2 | 6–7 |

## D: Diff and merge

| ID | Task | Key DS/algorithm | Pts | Weeks |
|---|---|---|---|---|
| D0 | Benchmark harness (synthetic repo + timings) | n/a | 1 | 1 |
| D1 | Line interning, prefix/suffix trim, `D_cap` (§2.9) | Myers O(ND) | 7 | 1–3 |
| D2 | Unified hunks, binary detection, `diff` (worktree/`--cached`/commits) | n/a | 4 | 3–5 |
| D3 | `mergeBase`, `isAncestor` (§2.8) | Paint-down LCA with generation heap | 5 | 4–5 |
| D4 | diff3 + tree merge rules (§2.9) | diff3, 3-way merge-join | 6 | 4–7 |
| D5 | `merge`: fast-forward, 2-parent commit, conflicts (exit 2), `--abort` | n/a | 2 | 6–7 |

---

## Dependencies

| Needed by | Provided by | Due |
|---|---|---|
| Everyone | A: `MemoryObjectStore` | End of week 1 |
| Everyone | A: `FileObjectStore`, `LockFile`, `cat-file` | End of week 3 |
| C (commit) | B: write-tree, Index API | End of week 3 |
| B (status) | C: HEAD/ref resolution | End of week 3 |
| D (diff between commits) | C: `diffTrees` | End of week 4 |
| D (fast-forward, abort) | C: `checkout` | End of week 5 |
| D (conflict marking) | B: index conflict flag | End of week 5 |
| A (gc roots) | B/C: index entries, ref list | Week 6 |

**Critical path:** A3 → C5 → C6 → D5. D can build and test diff3 on plain text before checkout lands.

## Milestones

| End of week | Must work |
|---|---|
| 1 | Shared headers agreed (Part 4 contract sketch), skeleton builds, `ctest` runs |
| 3 | `init`, `add <file>`, `commit -m`, `log` |
| 5 | `branch`, `checkout`, `status`, `diff`, `add .` with ignore rules |
| 7 | `merge` (clean + conflict), `reset`, `gc`, `fsck` |
| 8 | Buffer, the §2.11 edge-case tests pass, clean sanitizer runs, benchmark numbers recorded |

## Workflow

- One branch per task (`A4-huffman`). PR into `main` with one reviewer, rotating A→B→C→D→A. Green tests required.
- Changing a shared header requires agreement from everyone who uses it.
- A module writes only its own on-disk files: refs belong to C, the index to B, objects to A.
- Done means merged, tested (including that task's §2.11 rows), zero warnings and clean under ASan/UBSan.
- If a task is clearly bigger than its points, flag it early so it can be rebalanced.
