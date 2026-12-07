# mgit: Team Plan

> **Read this first.** This is the plain-language version of the plan, written for the four of us to split the work.
> Every algorithm and edge case is explained in depth in the technical guide, [CPP_GIT_PLAN.md](CPP_GIT_PLAN.md). This plan points to the right section ("§2.6" and so on) whenever you need the details.

---

## 1. What are we building?

We are building **`mgit`**, a small version-control tool like Git, written in **C++17**, that you use from the **terminal**. With it you can:

- **save snapshots** of a folder (*commits*),
- **keep separate lines of work** (*branches*) and **switch between them** (*checkout*),
- **see what changed** (*status*, *diff*, *log*),
- **combine two lines of work** (*merge*), including handling conflicts,
- **undo** (*reset*) and **clean up and check the repository** (*gc*, *fsck*).

**What matters for the grade:**

1. Good data structures and algorithms, *and* being able to explain why we picked them.
2. **Scalability:** commands stay fast as the folder and its history grow.
3. **Edge cases:** the tool never corrupts data, even when something goes wrong.
4. **Clean code.**

There is **no GUI**. Everything is a terminal command with predictable output, so it is also easy to script and to test.

---

## 2. How it works, in plain words

You only need these five ideas to understand the whole project.

**1. Every piece of content gets a fingerprint.**
We run a file's bytes through SHA-256 and get a 64-character "fingerprint" (the *hash*). The same content always gives the same fingerprint. We store each piece of content once, in a file **named after its fingerprint**. Two identical files are therefore stored only once.

**2. A folder is a list of fingerprints.**
A folder is saved as a small list of `name → fingerprint`. A sub-folder is just an entry that points to *another* list.

```
root list ──► "README.md" → 3f9a…   (a file)
          └─► "src"       → 8c21…   (another list)
                                └─► "main.cpp" → 77de…
```

If you change `src/main.cpp`, only that file and the lists above it (`src`, then the root) get new fingerprints. **Everything else is reused.** This is why the tool stays fast and small on big projects (§2.3).

**3. A commit is a note.**
A commit says: "the folder looked like *this* (the root fingerprint), written by *me*, at *this time*, because *this message*, and the previous commit was *that one*." Following the "previous" links gives you the history.

**4. A branch is a sticky note.**
A branch is a tiny file holding one commit fingerprint. Making a new commit moves the sticky note forward. **HEAD** records which sticky note you are currently on.

**5. The staging area is a shopping basket.**
`mgit add file` puts the file's current version into the basket (the *index*). `mgit commit` turns whatever is in the basket into a snapshot.

That's it. Everything else is making these five things **fast**, **safe** and **correct in weird situations**.

---

## 3. The four roles

The four roles are **equal effort: 25 points each**. Points measure *difficulty*, not lines of code. That is why Role D has fewer tasks: its tasks are the hardest algorithms.

### Role A: Storage Keeper
*Saves and loads everything safely, and keeps the storage healthy.*

| Task | What you build, in plain words | Pts | When |
|---|---|---|---|
| A0 | Project build file (CMake), the shared error types, and a **fake in-memory storage** so everyone can start testing on day 2 | 1 | Week 1 |
| A1 | The **SHA-256 fingerprint** function | 4 | Weeks 1–2 |
| A2 | Writing and reading the three kinds of objects (file content, folder list, commit), with strict checks on bad input | 4 | Weeks 2–3 |
| A3 | **Crash-safe storage on disk:** write to a temporary file, then rename it into place. Includes the lock-file helper everyone uses, streaming for huge files, and short-fingerprint lookup | 5 | Weeks 2–3 |
| A4 | **Huffman compression** for stored objects | 5 | Weeks 4–5 |
| A5 | An **LRU cache**, so recently used objects are not re-read from disk | 2 | Weeks 4–5 |
| A6 | Debug commands `hash-object` / `cat-file` (week 3), then `fsck` (health check) and `gc` (delete objects nothing points to) | 4 | Weeks 3 and 6–7 |

- **DSA highlights:** hashing, min-heap + binary tree (Huffman), hash map + linked list (LRU), graph traversal (gc).
- **Good fit if you like:** bits and bytes, file handling, making things bullet-proof.

### Role B: Folder Watcher
*Knows what is in the folder, what is staged, and what changed.*

| Task | What you build, in plain words | Pts | When |
|---|---|---|---|
| B0 | The command-line skeleton: `main()`, argument parsing, and the list of commands | 1 | Week 1 |
| B1 | `mgit init`, finding the repository from any sub-folder, and the config file (author name and email) | 3 | Weeks 1–2 |
| B2 | The **staging basket (index):** a sorted list saved to disk, which remembers file size and time so unchanged files don't have to be re-read | 5 | Weeks 2–3 |
| B3 | The **folder scanner** and **`.mgitignore` rules** (`*.o`, `build/`, `!keep.txt`, …) | 5 | Weeks 4–5 |
| B4 | `add` and `rm`: single files first (weeks 2–3), then whole folders and `add .` (weeks 4–5) | 3 | Weeks 2–5 |
| B5 | `mgit status`: compares the last commit, the basket and the folder in one pass | 4 | Weeks 4–5 |
| B6 | **write-tree:** turns the basket into the nested folder lists for a commit | 4 | Weeks 2–3 |

- **DSA highlights:** sorted array + binary search, merging sorted lists, dynamic programming (pattern matching), stack-based grouping.
- **Good fit if you like:** file systems, sorting and searching, user-facing commands.

### Role C: Historian
*Owns branches, commits, history and switching between them.*

| Task | What you build, in plain words | Pts | When |
|---|---|---|---|
| C0 | A tiny test framework and the end-to-end test runner (runs `mgit` commands and compares the output with expected files) | 1 | Week 1 |
| C1 | **Branches and HEAD:** reading and writing them safely with locks, branch-name rules, and turning a name or short fingerprint into a commit | 4 | Weeks 1–3 |
| C2 | `mgit commit` | 4 | Weeks 2–3 |
| C3 | `mgit log`: history in time order, correct even after merges | 3 | Weeks 2–3 |
| C4 | `mgit branch`: create, list and delete | 2 | Weeks 4–5 |
| C5 | **Tree diff:** finds which files differ between two snapshots, skipping identical folders | 3 | Weeks 3–4 |
| C6 | `mgit checkout`: switches the folder to another branch or commit, changes only the files that differ, and **refuses** if that would destroy unsaved work | 6 | Weeks 4–5 |
| C7 | `mgit reset --soft / --mixed / --hard` | 2 | Weeks 6–7 |

- **DSA highlights:** graphs (commit history is a DAG), priority queue + hash set (log), recursive tree comparison.
- **Good fit if you like:** graph problems and getting state changes exactly right.

### Role D: Diff & Merge Specialist
*Shows what changed inside files and combines two lines of work.*

| Task | What you build, in plain words | Pts | When |
|---|---|---|---|
| D0 | The benchmark tool: generates a big fake project and times our commands | 1 | Week 1 |
| D1 | **Myers line diff:** the shortest set of line insertions and deletions that turns file A into file B | 7 | Weeks 1–3 |
| D2 | Pretty diff output (`@@ -3,4 +3,5 @@` hunks) and the `mgit diff` command | 4 | Weeks 3–5 |
| D3 | **Merge base:** the most recent commit that two branches share | 5 | Weeks 4–5 |
| D4 | **Three-way merge:** combines two versions of a file using their shared ancestor and writes `<<<<<<<` conflict markers when both sides changed the same lines. Then the same idea for whole folders | 6 | Weeks 4–7 |
| D5 | The `mgit merge` command: fast-forward, normal merge, conflicts, `--abort` | 2 | Weeks 6–7 |

- **DSA highlights:** Myers algorithm (shortest path in an edit graph), lowest common ancestor in a DAG with a heap, diff3.
- **Good fit if you like:** algorithm puzzles. This role has the hardest algorithms. Start early.

---

## 4. Choosing who does what

1. Everyone reads sections 1–3 and **ranks the roles 1st to 4th**.
2. Give everyone their first choice where possible.
3. If two people want the same role, use these tie-breakers:
   - **Role D:** whoever is most comfortable with tricky algorithms.
   - **Role A:** whoever is most careful about files, bytes and failure cases.
   - **Role C:** whoever is best at graphs and step-by-step state changes.
   - **Role B:** whoever likes building the user-facing commands.
4. Write the final assignment at the top of this file:

| Role | Name |
|---|---|
| A: Storage Keeper | |
| B: Folder Watcher | |
| C: Historian | |
| D: Diff & Merge | |

---

## 5. Who needs what from whom

This is the most important section for avoiding "I'm blocked waiting for you". It lists every hand-off and when it is due.

| From | To | What | Due |
|---|---|---|---|
| A | everyone | Fake in-memory storage (start testing without disk) | **End of week 1** |
| A | everyone | Real disk storage + `cat-file` for debugging | End of week 3 |
| A | B, C | Lock-file helper (safe writes for the index and branches) | End of week 3 |
| B | C | write-tree (commit needs it) and the index API | End of week 3 |
| C | B | Reading HEAD and branches (status needs the last commit) | End of week 3 |
| C | D | Tree diff (used by `diff` between commits) | **End of week 4** |
| C | D | Checkout (merge uses it for fast-forward and `--abort`) | **End of week 5** |
| B | D | Index API with a "conflicted" flag (merge marks conflicted files) | End of week 5 |
| B, C | A | The list of everything to keep (index entries, branches) for `gc` | Week 6 |

```
            ┌──────── A: storage (everyone uses it) ────────┐
            ▼                    ▼                          ▼
     B: index, write-tree ──► C: commit, tree diff ──► C: checkout ──► D: merge
            ▲                                               ▲
            └─────────── D: line diff (Myers) ─── diff3 ────┘
```

**Rule:** if you are going to miss a hand-off date, tell the person waiting on you **as soon as you know**, not on the due date.

---

## 6. The schedule (8 weeks)

### Week 1: Agree, then set up
- [ ] **All together:** write the header files (`.hpp`) for the shared pieces. These contain only function names, inputs, outputs and the errors they can throw (see "Contract sketch" in the technical guide, Part 4). Nobody writes `.cpp` code until these are agreed.
- [ ] A: CMake build + error types + fake in-memory storage
- [ ] B: `main()` + argument parsing + command list
- [ ] C: test framework + test runner
- [ ] D: benchmark tool skeleton
- **Demo at the end of the week:** the project builds, `mgit help` prints something, and `ctest` runs (even with zero tests).

### Weeks 2–3: Milestone 1, "first commit"
- [ ] A: SHA-256, object formats, real disk storage, `hash-object`, `cat-file`
- [ ] B: `init`, index, `add <file>`, write-tree
- [ ] C: branches and HEAD, `commit`, `log`; start tree diff
- [ ] D: Myers diff working and tested; start diff output
- **Demo:**
  ```
  mgit init
  mgit add hello.txt
  mgit commit -m "first"
  mgit log
  ```

### Weeks 4–5: Milestone 2, "branches"
- [ ] A: Huffman compression, LRU cache
- [ ] B: folder scanner, `.mgitignore`, `add .`, `status`
- [ ] C: finish tree diff (week 4), `branch`, `checkout`
- [ ] D: `diff` command, merge base, three-way merge on plain text
- **Demo:**
  ```
  mgit branch feature
  mgit checkout feature
  (edit a file)
  mgit status
  mgit diff
  mgit add .
  mgit commit -m "work"
  mgit checkout main
  ```

### Weeks 6–7: Milestone 3, "merge"
- [ ] A: `fsck` and `gc`
- [ ] B: polish: the tricky timestamp case (§2.6), `--porcelain` output, odd file names
- [ ] C: `reset`, checkout polish
- [ ] D: whole-folder merge, `merge` command with conflicts and `--abort`
- **Demo:** a clean merge, a merge with a conflict (fix it, `add`, `commit`), then `mgit gc --dry-run` and `mgit fsck`.

### Week 8: Buffer and hardening
- [ ] Finish anything that slipped.
- [ ] Every row of the edge-case table (technical guide §2.11) has a passing test.
- [ ] Run the benchmark tool and record the numbers.
- [ ] Debug build with sanitizers runs clean (no memory errors).

---

## 7. How we work together

- **One branch per task**, named after the task ID: `A4-huffman`, `C6-checkout`, and so on.
- **Every merge into `main` is reviewed by one teammate**, rotating A→B, B→C, C→D, D→A. The reviewer checks that tests pass, the code is readable and nothing outside the task changed.
- **Never merge with failing tests.**
- **Shared header files are a promise.** If you need to change one, agree it first with everyone who uses it.
- **Only your own module touches your own files on disk.** For example, only Role C's code writes branch files, and only Role B's code writes the index. Everyone else calls their functions.
- **A short weekly sync** (15–30 minutes): what works, what's next, who is blocked.

### "Done" means
- [ ] The code is merged into `main`, with tests.
- [ ] The edge cases for your task (technical guide §2.11) have tests.
- [ ] It builds with **zero warnings**.
- [ ] It runs clean under the sanitizers (debug build).

---

## 8. Code style in six rules

1. **One class per file pair** (`thing.hpp` + `thing.cpp`), in your role's folder.
2. **No raw `new`/`delete`.** Use objects, `std::vector`, `std::unique_ptr` and RAII.
3. **Errors are exceptions**, caught in exactly one place (`main()`), which prints a message and returns an exit code: 0 OK, 1 user error, 2 merge conflict, 128 fatal.
4. **Never write important files directly.** Always write to a temporary file or lock file first, then rename it into place (Role A's helper does this).
5. **Output is predictable:** sorted, no colours, no questions asked. Results go to stdout and errors go to stderr.
6. **Lower layers never include higher layers:** storage → index/branches/diff → checkout/merge → commands.

---

## 9. When you are stuck

1. Read the matching section of the technical guide. Each task lists its section.
2. Test against the **fake in-memory storage**, so you don't need anyone else's unfinished code.
3. Ask in the group. If your problem is in someone else's module, pair with them for 20 minutes.
4. If a task is clearly bigger than its points, say so early, and we rebalance.

---

## 10. Words you will hear

| Word | Meaning |
|---|---|
| **Hash / fingerprint** | The 64-character ID computed from content. Same content, same ID. |
| **Blob** | Stored file content. |
| **Tree** | A stored folder listing (`name → fingerprint`). |
| **Commit** | A snapshot: root tree + author + time + message + previous commit(s). |
| **Branch / ref** | A small file that holds one commit's fingerprint. |
| **HEAD** | Which branch (or commit) you are currently on. |
| **Detached HEAD** | You are on a commit directly, not on a branch. |
| **Index / staging area** | The "basket" of what goes into the next commit. |
| **Working tree** | The actual files in your folder. |
| **Merge base** | The latest commit both branches share. |
| **Fast-forward** | A merge where your branch can simply move ahead, so no merge commit is needed. |
| **Conflict** | Both branches changed the same lines, so a human has to choose. |
| **gc** | Garbage collection: deleting stored objects that nothing points to anymore. |
| **fsck** | A file-system check: verifying that every stored object is intact. |
