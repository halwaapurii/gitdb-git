# mgit: Team Plan

Each person's tasks are written as concrete build instructions: files, interfaces, steps, edge cases, tests, and a "done when" check. Reasons behind each design choice are in [CPP_GIT_PLAN.md](CPP_GIT_PLAN.md) (§ refs). The more complex alternatives are in [ADVANCED_OPTIONS.md](ADVANCED_OPTIONS.md), mapped in CPP_GIT_PLAN.md §4.6. The team decides what to upgrade.

| Role | Area | Name |
|---|---|---|
| A | Hashing, objects, object store, cache, stats, fsck/gc | |
| B | CLI, repo setup, index, scanner/ignore, add/rm, write-tree, status | |
| C | Test framework, refs/HEAD, commit, log, branch, tree diff, checkout, reset | |
| D | Benchmark tool, line diff, diff command, merge base, merge | |

Each role is 25 points (points estimate difficulty, not line count). The schedule is 8 weeks, with milestones at the end of weeks 1, 3, 5, 7 and 8.

---

## Week 1 (everyone): write the shared headers together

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
  ObjectId    resolvePrefix(std::string_view hexPrefix) const;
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
ObjectId writeTree(ObjectStore&, const Index&);

// refs/ref_store.hpp (C)
struct Head { bool detached; std::string branch; ObjectId id; };   // id empty = no commits yet
class RefStore { public:
  explicit RefStore(const Repo&);
  Head head() const;  ObjectId headCommit() const;               // "" if none
  std::optional<ObjectId> resolve(std::string_view rev) const;   // branch | full hash | short hash | "HEAD"
  void setBranch(const std::string& name, const ObjectId&);  void deleteBranch(const std::string& name);
  void setHead(const Head&);  std::vector<std::string> branches() const;
  static void validateBranchName(const std::string& name, const std::vector<std::string>& existing); };

// history/tree_diff.hpp (C)
struct Change { std::string path; char kind; ObjectId oldId, newId; std::string oldMode, newMode; };  // kind 'A','M','D'
std::vector<Change> diffTrees(ObjectStore&, const ObjectId& a, const ObjectId& b);   // "" = empty tree
std::unordered_map<std::string, ObjectId> flattenTree(ObjectStore&, const ObjectId& tree);

// history/checkout.hpp (C)
void applyTree(Repo&, Index&, const ObjectId& fromTree, const ObjectId& toTree);   // used by checkout, reset --hard, merge
bool hasUncommittedChanges(Repo&, const Index&, const ObjectId& headTree);

// diff/line_diff.hpp (D)
enum class Op { Keep, Del, Ins };
struct DiffLine { Op op; std::string_view text; };
std::vector<DiffLine> diffLines(std::string_view a, std::string_view b);
std::string formatUnified(const std::vector<DiffLine>&, const std::string& pathA, const std::string& pathB);

// merge/merge_base.hpp (D)
std::optional<ObjectId> mergeBase(ObjectStore&, const ObjectId& a, const ObjectId& b);
```

**End of week 1 check:** the project builds, `mgit` with no arguments prints usage, `ctest` runs, and `MemoryStore` tests pass (A0).

---

## Role A: Hashing and storage

### A0: Project skeleton and utilities (2 pts, week 1)
1. Create `CMakeLists.txt`:
   - C++17, executables `mgit`, `mgit_tests` and `mgit_bench`;
   - warnings `-Wall -Wextra -Wpedantic -Werror` (MSVC: `/W4 /WX`);
   - a `Debug` config with `-fsanitize=address,undefined` on GCC/Clang.
2. Implement `util/error.hpp`, `util/stats.{hpp,cpp}` and `util/fs.{hpp,cpp}`:
   - `writeFileAtomic(dst, data, tmpDir)`: write to `tmpDir/tmp-<random>` (default: the directory of `dst`; the object store passes `objects/`), flush, close, then `replaceFile`.
   - `replaceFile`: call `std::filesystem::rename(tmp, dst)`. If it throws and `dst` exists (older MinGW), `remove(dst)`, then rename again.
   - `RepoLock`: `std::filesystem::create_directory(mgitDir/"lock")`. If it returns `false`, throw `UserError("another mgit command is running (delete .mgit/lock if a previous run crashed)")`. The destructor calls `remove(mgitDir/"lock")`.
   - `Timer`: `std::chrono::steady_clock`.

**Done when:** the project builds with zero warnings on Windows and Linux, and `writeFileAtomic` leaves no temp file behind after it succeeds.

### A1: SHA-256 (5 pts, weeks 1–2)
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

### A2: Object formats (4 pts, week 2)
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
   - a blank line, then the message (which may span several lines);
   - reject `<`, `>` or LF inside the author name or email. (An empty message is refused by C2 `commit`, not by the codec.)
4. `wrapObject(type, payload)` returns `type + " " + to_string(size) + '\0' + payload`. `unwrapObject(bytes)` checks that the header size equals the payload size.

**Tests:**

- Round-trip trees and commits (0, 1 and 2 parents; multi-line message).
- Every invalid case above throws.
- Random garbage input never crashes (run 10k random buffers under ASan).

### A3: Object store (6 pts, weeks 2–3)
Files: `store/object_store.{hpp,cpp}`, plus `store/memory_store` for tests (deliver in week 1).
1. Path of id `abcd…`: `objects/ab/cd…`.
2. `putBlob`, `putTree`, `putCommit`:
   1. `bytes = wrapObject(...)`, `id = sha256Hex(bytes)`.
   2. If `exists(id)`, return `id` (dedup).
   3. Otherwise `create_directories(objects/ab)`, then `writeFileAtomic(path, bytes, objectsDir)`, so the temp file is `objects/tmp-*`.
   4. `++objectsWritten`.
3. `putFile(file)`, streaming with constant memory:
   1. `size = file_size(file)`. Write the header `"blob <size>\0"` into the hasher **and** into the temp file `objects/tmp-<random>`.
   2. Loop: read 64 KB, `hasher.update(chunk)`, write the chunk to the temp file.
   3. If the number of bytes read differs from `size` (the file changed while being read), delete the temp file and throw `UserError`.
   4. If the object already exists, delete the temp file; otherwise `replaceFile(temp, final)`.
4. `get*`:
   1. Read the file (missing → `UserError("object not found: <id>")`).
   2. **`sha256Hex(bytes) != id` → `CorruptObject`.**
   3. `unwrapObject`; check the type; parse.
   4. `++objectsRead`.
5. `resolvePrefix(p)`:
   - require 4–64 lowercase hex characters;
   - list `objects/<p[0..2]>/` and collect names starting with `p[2..]`;
   - 0 matches → "unknown revision"; 2 or more → "ambiguous", listing them.
6. `forEach`: iterate the fan-out directories, skipping `tmp-*`.

**Tests:**

- put/get round-trip.
- Putting the same content twice writes only once (`objectsWritten == 1`).
- Flipping one byte in an object file makes `get` throw `CorruptObject`.
- A truncated file → `CorruptObject`.
- A 200 MB `putFile` keeps peak memory low (check in Task Manager or `/usr/bin/time`).
- Ambiguous and unknown prefixes.
- A leftover `tmp-*` file is ignored by `forEach`.

### A4: LRU cache and `--stats` output (3 pts, weeks 4–5)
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

### A5: fsck and gc (3 pts, weeks 6–7)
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

### A6: `hash-object` and `cat-file` (2 pts, week 3)
1. `mgit hash-object <file>`: prints the id. `-w` stores the object; without it, only the hash is computed.
2. `mgit cat-file <rev>`: resolves the rev (short hashes allowed) and prints the type on the first line, then the payload. A blob is printed raw; a tree or commit is printed as its text form.

These are everyone's debugging tools, so deliver them early.

**Role A demo commands:** `mgit hash-object -w f.txt`, `mgit cat-file <id>`, `mgit fsck`, `mgit gc`, `mgit gc --prune`, and any command with `--stats`.

---

## Role B: CLI, working tree and index

### B0: CLI entry point (3 pts, week 1)
Files: `main.cpp`, `cli/arg_parser.{hpp,cpp}`, `cli/commands.{hpp,cpp}`.
1. `main`:
   1. Parse the global flags `-C <dir>` and `--stats`.
   2. Look the command up in a `std::unordered_map<std::string, CommandFn>` registry.
   3. Run it inside **one** `try`.
   4. `catch (const Error& e)` prints `error: <msg>` to stderr and returns `e.exitCode`.
   5. `catch (const std::exception& e)` prints `fatal: <msg>` and returns 128.
   6. With `--stats`, call `printStats(std::cerr)`, even after an error. In week 1, A0 provides a stub that prints the counters; A4 completes it in weeks 4–5.
2. `ArgParser`:
   - positional arguments plus `--flag` / `-f value`;
   - an unknown flag → `UserError`;
   - `mgit help <cmd>` prints that command's usage line.
3. Stub every command (prints "not implemented", exits 1) so the e2e runner works from day 1.

**Done when:** `mgit`, `mgit help`, `mgit nosuch` (exit 1) and `mgit -C /nonexistent status` (exit 128) behave as described.

### B1: init, repo discovery, config (2 pts, weeks 1–2)
1. `Repo::init(dir)`:
   - create `.mgit/`, `objects/`, `refs/heads/`;
   - write `HEAD` = `ref: refs/heads/main` and an empty `config`;
   - if `.mgit` already exists, print "already initialized" and exit 0.
2. `Repo::discover(start)`: walk up from `start` through `parent_path()` until `start/.mgit` is a directory. If the filesystem root is reached, throw `NotARepo`.
3. `author()`:
   - read `author.name` / `author.email` from `config` (`key=value` lines);
   - environment variables `MGIT_AUTHOR_NAME` / `MGIT_AUTHOR_EMAIL` override them;
   - if either is missing, throw `UserError("set author.name and author.email in .mgit/config")`.
4. `now()`: returns `MGIT_DATE` if it is set (`"<unix> <±hhmm>"`); otherwise the current time and the local UTC offset (computed from `localtime` and `gmtime`).

**Tests:** run from a sub-folder, from outside any repo, init twice, and with the environment overrides.

### B2: Index (5 pts, weeks 2–3)
Files: `worktree/index.{hpp,cpp}`. Format: §2.5.
1. `load`:
   - if the file is missing, the index is empty;
   - otherwise parse lines `mode size mtimeNs id\tpath` into `std::vector<IndexEntry>`;
   - verify the result is sorted with no duplicate paths; otherwise throw `CorruptObject("index corrupt")`.
2. `find(path)`: `std::lower_bound` by path, then compare for equality. O(log n).
3. `upsert(e)`: `lower_bound`; replace on an exact match, otherwise `vector::insert` at that position. For bulk adds, B4 builds a batch and calls `mergeBatch` (sort + merge), not repeated inserts.
4. `remove(path)`: `lower_bound` + `erase`.
5. `save`:
   - serialize in order;
   - `writeFileAtomic(.mgit/index)`;
   - the caller holds `RepoLock`.
6. Helper `isUnchanged(entry, file, indexMtime)`:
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

### B3: Scanner and `.mgitignore` (4 pts, weeks 4–5)
Files: `worktree/scanner.{hpp,cpp}`, `worktree/ignore.{hpp,cpp}`.
1. `scan(root, ignore) → std::vector<ScannedFile{path, size, mtimeNs, executable}>`, sorted by path. Write your own recursive function over `directory_iterator`, so you control the order and can prune:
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

### B4: add and rm (3 pts; files in week 3, directories in weeks 4–5)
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
6. If a path is listed in `MERGE_CONFLICTS`, remove that line.
7. `rm <path>`: remove from the index and delete the file. `rm --cached <path>`: remove from the index only. An untracked path → `UserError`.

**Tests:** add a file; add a directory; `add .` after deleting a file stages the deletion; rejected paths; `rm --cached` keeps the file on disk.

### B5: status (4 pts, weeks 4–5; uses C5 `flattenTree`)
1. Load:
   - `head = flattenTree(HEAD tree)` (an empty map if there are no commits);
   - the index;
   - `work = scan(...)`.
2. **Staged:** for each index entry: not in `head` → `new file`; different id → `modified`. For each `head` path not in the index → `deleted`.
3. **Unstaged:** walk the index and `work` together with a two-pointer merge (both are sorted):
   - in the index but missing on disk → `deleted`;
   - `!isUnchanged(...)` → `modified`.
4. **Untracked:** in `work` but not in the index.
5. **Conflicted:** every line of `MERGE_CONFLICTS`.
6. Output:
   - the human format: the branch line (or "HEAD detached at <short>"), then the sections, each sorted;
   - `--porcelain`: `<XY>\t<path>`, where X is the staged code and Y is the unstaged code (`A`, `M`, `D`, `?`, `U`, or a space).

**Tests:** one e2e case per category, plus a combined one.

**Counter checks:** on 10k files with no changes, `files_rehashed == 0`; after editing 1 file, `files_rehashed == 1`.

### B6: write-tree (4 pts, weeks 2–3)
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

---

## Role C: Tests, refs and history

### C0: Test framework and e2e runner (2 pts, week 1)
1. `tests/test.hpp`:
   - a `TEST_CASE(name)` macro that registers a function in a global vector;
   - `CHECK(expr)` and `CHECK_THROWS(expr, Type)` record failures with file and line;
   - `main` runs every test (or the ones matching a filter) and prints pass/fail counts.

   About 60 lines, no dependencies.
2. `tests/e2e/run.sh` and `run.ps1`:
   - for each `case_name/` folder, make a fresh temp directory;
   - run `cmds.txt` line by line, with `MGIT_DATE`, `MGIT_AUTHOR_NAME` and `MGIT_AUTHOR_EMAIL` fixed;
   - capture stdout, stderr and the exit code, and diff them against `expected.txt`;
   - print one line per case.
3. Register both with `ctest`.

**Done when:** a passing and a failing sample case are both reported correctly.

### C1: RefStore (4 pts, weeks 1–3)
1. `head()`:
   - read `HEAD`;
   - `ref: refs/heads/<b>` → `{false, b, contents of refs/heads/<b> or ""}`;
   - a 64-hex value → `{true, "", hash}`;
   - anything else → `CorruptObject`.
2. `resolve(rev)`, in order:
   - `HEAD`;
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

### C2: commit (3 pts, weeks 2–3)
1. Take `RepoLock`.
2. Refuse when:
   - the message is empty;
   - `MERGE_CONFLICTS` exists and is not empty ("fix conflicts and add the files first").
3. `tree = writeTree(store, index)`. Let `parentTree` be HEAD's commit tree (or the empty tree). **If `tree == parentTree` and there is no MERGE_HEAD**, throw `UserError("nothing to commit")`. This is a single string compare.
4. Build `Commit{tree, parents, author(), now()}`:
   - parents = HEAD commit (if any), plus the MERGE_HEAD contents (if present).
5. `putCommit`.
6. Then update: the current branch (`setBranch`), or `setHead` with the new id if detached.
7. Delete `MERGE_HEAD` and `MERGE_CONFLICTS`.
8. Print `[<branch|detached> <short-id>] <first line of message>`. When detached, also print to stderr: `warning: commit is not on any branch; create one with 'mgit branch <name>'`.

**Tests:** first commit (no parent); second commit (1 parent); nothing to commit; empty message; detached commit (prints the warning); a merge commit has 2 parents.

**Counter check:** after `add` of an edited `a/b/c/f.txt` (which writes 1 blob), `commit` writes exactly 5 objects: 4 trees (root, `a`, `a/b`, `a/b/c`) + 1 commit.

### C3: log (3 pts, week 3)
1. `std::priority_queue<std::pair<int64_t, ObjectId>>`, ordered by commit time (newest first), and `std::unordered_set<ObjectId> seen`.
2. Push HEAD's commit. Loop:
   1. pop;
   2. print `commit <id>`, `Author:`, `Date:` and the indented message;
   3. push each parent not in `seen` (insert it into `seen` when pushing).
3. `-n N`: stop after N commits. `--oneline`: `<short-id> <first line>`.
4. If there are no commits, print "no commits yet" and exit 0.

**Tests:**

- A linear history of 5 commits.
- A diamond (merge): every commit exactly once, newest first.
- `-n 2`.

**Counter check:** `log -n 20` on 10k commits → `objects_read <= 25`.

### C4: branch (2 pts, week 4)
- `mgit branch`: list branches with `*` marking the current one.
- `mgit branch <name> [<rev>]`:
  - validate the name;
  - resolve the rev (default HEAD); if there is no commit yet, refuse ("make a commit first");
  - `setBranch`.
- `mgit branch -d <name>`: refuse when it is the current branch or does not exist.

### C5: Tree diff and flatten (4 pts, weeks 3–4; B5 and D use them)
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

### C6: checkout (5 pts, weeks 4–5)
1. Take `RepoLock`. Resolve the target: branch name first, otherwise `resolve(rev)`. Unknown → `UserError`.
2. `hasUncommittedChanges(...)`: true if status (B5 logic, staged or unstaged, ignoring untracked files) would print anything. If true, refuse: "commit or reset your changes first".
3. `changes = diffTrees(HEAD tree, target tree)`. For every change of kind `A`: if an untracked file already exists at that path, refuse and list the paths. **Nothing has been written yet.**
4. `applyTree(...)`:
   1. First, for every `D`: delete the file and remove any parent directories that become empty.
   2. Then, for every `A`/`M`: `create_directories(parent)`; write `getBlob(newId)` via a temp file + rename; set the executable bit if the mode is `100755` (POSIX).
   3. Update the index entry for each changed path (re-stat the written file to get its size and mtime), then `index.save`.
5. Write HEAD **last**:
   - a branch target → `setHead({false, name})`;
   - a commit target → `setHead({true, "", id})`, and print "detached HEAD at <short>".

**Tests:**

- Switch between two branches; the files match each commit exactly.
- Dirty tracked file → refused, and nothing changed (compare a checksum of the worktree before and after).
- Untracked file in the way → refused.
- A file↔directory swap.
- Detached checkout, then back to a branch.

**Counter check:** branches differing in 10 of 10k files → exactly 10 files written.

### C7: reset (2 pts, weeks 6–7)
1. Take `RepoLock`. Resolve the target; write the current HEAD commit to `ORIG_HEAD`.
2. `--soft`: move the current branch (or the detached HEAD) to the target only.
3. `--hard`:
   - `applyTree(current HEAD tree → target tree)` **without** the dirty refusal;
   - then rebuild the index entries for **all** paths of the target tree, which discards any staged changes;
   - then restore any locally modified tracked files from the target;
   - then move the ref.
4. Neither mode deletes untracked files.

**Tests:** soft keeps the index and the files; hard restores everything; `ORIG_HEAD` is written; `reset --hard ORIG_HEAD` undoes a reset.

**Role C demo commands:** `commit -m`, `log`, `log -n 3 --oneline`, `branch`, `branch x`, `branch -d x`, `checkout x`, `checkout <hash>`, `reset --soft <c>`, `reset --hard <c>`.

---

## Role D: Benchmark, diff and merge

### D0: Benchmark tool (3 pts; skeleton in week 1, scenarios added at every milestone)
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
5. Check the counter targets in CPP_GIT_PLAN.md §4.2 automatically, and print PASS/FAIL per target.

**Done when:** a single command produces the full table at each milestone, and its CSV is committed.

### D1: Line diff (6 pts, weeks 1–3)
Files: `diff/line_diff.{hpp,cpp}`. Algorithm: §2.10.
1. Split each input into `std::vector<std::string_view>` lines, keeping track of whether the file ends with a newline. Compute `std::vector<size_t> h` with `std::hash<std::string_view>`.
2. `equal(i, j)` = `ha[i] == hb[j] && a[i] == b[j]`.
3. Trim: advance `p` while the lines at the front are equal, and `s` while the lines at the back are equal. These become `Keep` lines.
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

### D2: Unified output and the `diff` command (4 pts, weeks 3–5)
1. `formatUnified`:
   - group the changes into hunks with 3 lines of context, merging hunks separated by fewer than 6 unchanged lines;
   - headers: `--- a/<path>`, `+++ b/<path>`, `@@ -l,s +l,s @@`;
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

### D3: Merge base (3 pts, weeks 4–5)
Files: `merge/merge_base.{hpp,cpp}`.
1. BFS from `a` with `std::queue` and an `std::unordered_set<ObjectId> ancestorsOfA` (`a` included).
2. BFS from `b` with its own visited set. The first popped commit that is in `ancestorsOfA` is the result.
3. If there is no common commit, return `nullopt` (unrelated histories → `UserError`).
4. Helper `isAncestor(x, y)`: BFS from `y` looking for `x`.

**Tests:**

- Linear history: base(c5, c3) = c3.
- A fork; a diamond.
- Unrelated roots → nullopt.
- **Reference test:** on 200 random DAGs (up to 50 commits, 1–2 parents each), the result must be a common ancestor, and no other common ancestor may be a descendant of it.

### D4: Three-way tree merge (6 pts, weeks 5–7)
Files: `merge/merge_trees.{hpp,cpp}`. Interface:

```cpp
struct MergeResult { std::map<std::string, std::string> files; std::vector<std::string> conflicts; };
MergeResult mergeTrees(ObjectStore&, base, ours, theirs);
```

`files` maps `path → blob id`; conflicted contents are stored as new blobs.

1. `B`, `O`, `T` = `flattenTree` of each (a missing base is an empty map). Iterate over the sorted union of their paths.
2. Apply the rules table in CPP_GIT_PLAN.md §2.11 exactly. Write one function `decide(b, o, t)` that returns `Take(id)`, `Delete` or `Conflict`, and cover all 13 rows with tests.
3. On a conflict:
   - **both are text:** build the content `"<<<<<<< ours\n" + ours + "=======\n" + theirs + ">>>>>>> theirs\n"` (make sure each side ends with a newline), `putBlob` it, and record the conflict;
   - **one side deleted:** keep the existing version and record the conflict;
   - **binary:** keep ours and record the conflict.
4. Return the result, sorted.

**Tests:** one test per table row; a binary conflict; add/add; modify/delete; a merge of 3 directories where only one file conflicts.

### D5: `merge` command (3 pts, weeks 6–7)
1. Take `RepoLock`. Refuse if `hasUncommittedChanges`, or if `MERGE_HEAD` already exists.
2. Resolve `theirs`; let `ours` = the HEAD commit; `base = mergeBase(ours, theirs)`.
   - **`base == theirs`:** print "Already up to date", exit 0.
   - **`base == ours`:** fast-forward: `applyTree(ours tree → theirs tree)` and move the current branch to `theirs`. Print "Fast-forward".
3. Otherwise, `r = mergeTrees(...)`. Write `ORIG_HEAD` = `ours`.
   1. Build the target tree from `r.files`: put the entries into a temporary `Index` and call `writeTree`.
   2. `applyTree(ours tree → merged tree)` to update the files and the index.
   3. **No conflicts:** write a commit with parents `[ours, theirs]` and the message `Merge branch '<name>'`; move the branch; exit 0.
   4. **Conflicts:** write `MERGE_HEAD` = `theirs` and `MERGE_CONFLICTS` (one path per line); print `CONFLICT: <path>` for each; exit 2.

      Then C2 `commit` creates the 2-parent commit once B4 `add` has cleared every conflict.
4. `merge --abort`:
   - requires `MERGE_HEAD`;
   - `reset --hard ORIG_HEAD` (C7);
   - delete `MERGE_HEAD` and `MERGE_CONFLICTS`.

**Tests:** up to date; fast-forward; a clean 3-way merge (2 parents, correct files); a conflict, then fix + add + commit; abort restores the pre-merge state exactly; merging while dirty is refused.

**Role D demo commands:** `diff`, `diff --cached`, `diff <a> <b>`, `merge <branch>` (each outcome), `merge --abort`, and `mgit_bench`.

---

## Hand-offs

| Needed by | What | From | Due |
|---|---|---|---|
| Everyone | `util/*`, `MemoryStore` | A0, A3 | End of week 1 |
| Everyone | `ObjectStore` on disk, `cat-file` | A3, A6 | End of week 3 |
| C2 commit | `Index`, `writeTree` | B2, B6 | End of week 3 |
| B5 status, D2, D4 | `flattenTree`, `diffTrees` | C5 | End of week 4 |
| B5 status | `RefStore::head` | C1 | End of week 3 |
| D5 merge | `applyTree`, `hasUncommittedChanges` | C6 | End of week 5 |
| D5 `--abort` | `reset --hard` | C7 | Week 7 |
| A5 gc | index entries, branch list | B2, C1 | Week 6 |
| Everyone | `--stats` output | A4 + B0 | Week 5 |

## Milestones

| End of week | Must pass (e2e + bench) |
|---|---|
| 1 | Headers agreed; build + `ctest` + e2e runner work; `MemoryStore` usable |
| 3 | `init`, `add <file>`, `commit -m`, `log`, `cat-file`; LCS diff passes its reference test |
| 5 | `add .` with ignore rules, `status`, `branch`, `checkout`, `diff` (3 modes), `--stats`; bench table v1 |
| 7 | `merge` (all outcomes), `merge --abort`, `reset`, `fsck`, `gc`; bench table v2 |
| 8 | Every §2.13 edge case has a passing test; ASan/UBSan clean; all §4.2 counter targets PASS; final bench CSV committed |

## Working rules

- One branch per task (`B2-index`). Every PR into `main` gets one reviewer, rotating A→B→C→D→A, and must have green tests.
- **Only the owner writes its files on disk:** objects belong to A; the index, scanning and status to B; HEAD and refs to C; `MERGE_*` to D. Everyone else calls the owner's functions.
- Every mutating command takes `RepoLock` first and writes refs/HEAD last.
- Each task is done when it is merged with its tests, has zero warnings, is sanitizer-clean, and its counter check passes.
- Want an advanced option (ADVANCED_OPTIONS.md)? Propose it with bench numbers showing why, keep the same header interface, and swap it in.
