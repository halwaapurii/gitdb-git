# mgit: Team Plan

What each person builds. For the how and why, see the full guide, [CPP_GIT_PLAN.md](CPP_GIT_PLAN.md) (§ numbers below). For more complex alternatives, see [ADVANCED_OPTIONS.md](ADVANCED_OPTIONS.md).

| Role | Area | Name |
|---|---|---|
| A | Hashing and storage | |
| B | CLI, working tree, staging | |
| C | Branches and history | |
| D | Diff, merge, benchmarks | |

**Week 1, all together:** agree on the shared header files (function signatures only) before writing any code.

---

## A: Hashing and storage

- [ ] CMake build setup, error types, `--stats` counters, file helpers (atomic write, repo lock) (§0, §2.4, §4.1)
- [ ] In-memory object store for everyone to test with (week 1)
- [ ] SHA-256 (§2.3)
- [ ] Blob / tree / commit formats: write and read back, rejecting bad input (§2.3)
- [ ] Object store on disk: save, load with hash check, short-hash lookup, streaming for big files (§2.3)
- [ ] `hash-object` and `cat-file` commands (week 3, everyone uses them for debugging)
- [ ] LRU cache for trees and commits (§2.3)
- [ ] `fsck` command (§2.12)
- [ ] `gc` command (§2.12)

## B: CLI, working tree, staging

- [ ] `main()`, argument parsing, command list, exit codes (§2.1)
- [ ] `init`, finding the repo from a sub-folder, config / author (§2.2)
- [ ] Index: load, save, find, update (§2.5)
- [ ] `write-tree`: index → folder trees (§2.6)
- [ ] `add` and `rm` for files (week 3), then folders and `add .` (§2.5, §2.6)
- [ ] Folder scanner + `.mgitignore` (§2.6)
- [ ] `status` and `status --porcelain` (§2.7)

## C: Branches and history

- [ ] Unit-test framework + end-to-end test runner (§4.4)
- [ ] Branches and HEAD: read, write, name rules, resolving names and short hashes (§2.4)
- [ ] `commit` (§2.8)
- [ ] `log` and `log -n` (§2.8)
- [ ] Compare two trees + flatten a tree into a file list (§2.9)
- [ ] `branch` (create / list / delete) (§2.8)
- [ ] `checkout` for a branch or a hash (§2.9)
- [ ] `reset --soft` and `reset --hard` (§2.9)

## D: Diff, merge, benchmarks

- [ ] Benchmark tool: generate test repos, time the commands, record the stats (§4.3)
- [ ] Line diff (§2.10)
- [ ] Unified diff output + `diff`, `diff --cached`, `diff <a> <b>` (§2.10)
- [ ] Merge base (§2.11)
- [ ] Three-way merge of trees with conflict markers (§2.11)
- [ ] `merge` and `merge --abort` (§2.11)

Every task above also needs its own tests. The edge-case list is in §2.13.

---

## Who needs what, by when

| Needed by | What | From | By end of week |
|---|---|---|---|
| Everyone | Build setup, helpers, in-memory store | A | 1 |
| Everyone | Disk object store, `cat-file` | A | 3 |
| C (`commit`) | Index, `write-tree` | B | 3 |
| B (`status`) | Reading HEAD | C | 3 |
| B (`status`), D (diff, merge) | Tree compare + flatten | C | 4 |
| D (`merge`) | `checkout` | C | 5 |
| D (`merge --abort`) | `reset --hard` | C | 7 |

## Milestones

| End of week | Working |
|---|---|
| 1 | Shared headers agreed, project builds, tests run |
| 3 | `init`, `add`, `commit`, `log`, `cat-file` |
| 5 | `add .`, `.mgitignore`, `status`, `branch`, `checkout`, `diff`, `--stats` |
| 7 | `merge`, `merge --abort`, `reset`, `fsck`, `gc` |
| 8 | All edge-case tests pass, benchmark results recorded (§4.2) |

## Rules

- One branch per task. Every pull request gets one reviewer, and tests must pass before merging.
- Changing a shared header requires agreement from everyone who uses it.
- A task is done when it is merged, tested, and builds with no warnings.
