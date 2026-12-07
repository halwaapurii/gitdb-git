package com.gitdb.vcs;

import com.gitdb.core.Commit;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minimal console REPL for Repository. Mirrors QueryExecutor's catch-all error boundary. */
public final class Main {

    private static final String NL = System.lineSeparator();
    private static final Pattern P_COMMIT = Pattern.compile("^commit\\s+-m\\s+(.+)$", Pattern.CASE_INSENSITIVE);

    private static final String HELP = String.join(NL,
            "GitDB-Git Commands",
            "put <key> <value...>     Store UTF-8 value as a blob in working set",
            "get <key>                Read value for key from working set",
            "rm <key>                 Remove key from working set",
            "ls                       List keys and blob hashes in working set",
            "commit -m \"<message>\"    Commit current working set snapshot",
            "branch <name>            Create a new branch at current HEAD",
            "branches                 List branches (marking current)",
            "checkout <name>          Switch to branch (blocked if dirty)",
            "log                      Show commit history with per-commit diffs",
            "diff <branchA> <branchB> Show key diff between two branches",
            "rollback <40-hex-hash>   Create rollback commit restoring target tree",
            "status                   Show HEAD, dirty state, and working set count",
            "help                     Show this help",
            "exit                     Exit REPL");

    public static void main(String[] args) {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));

        Path repoRoot = resolveRepoRoot(args);
        Repository repo = new Repository(repoRoot);
        String author = resolveAuthor();
        boolean interactive = System.console() != null;

        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        while (true) {
            if (interactive) {
                System.out.print("gitdb (" + repo.headLabel() + ")> ");
                System.out.flush();
            }

            String line;
            try {
                line = reader.readLine();
            } catch (IOException e) {
                System.out.println("error: Failed to read input");
                return;
            }
            if (line == null) return;

            String cmd = line.trim();
            if (!cmd.isEmpty() && cmd.charAt(0) == '\uFEFF') cmd = cmd.substring(1).trim();
            if (cmd.isEmpty()) continue;

            // Single catch-all boundary mirroring QueryExecutor.execute()
            try {
                if (!dispatch(repo, author, cmd)) return;
            } catch (RuntimeException e) {
                String msg = e.getMessage();
                System.out.println("error: " + (msg != null ? msg : e.getClass().getSimpleName()));
            }
        }
    }

    private static boolean dispatch(Repository repo, String author, String cmd) {
        String verb = firstToken(cmd).toLowerCase(Locale.ROOT);
        switch (verb) {
            case "exit", "quit" -> {
                return false;
            }
            case "help" -> System.out.println(HELP);
            case "put" -> {
                String rest = cmd.substring(verb.length()).stripLeading();
                int sp = indexOfWhitespace(rest);
                if (sp <= 0) throw new IllegalArgumentException("Usage: put <key> <value...>");
                String key = rest.substring(0, sp);
                String value = rest.substring(sp).stripLeading();
                if (value.isEmpty()) throw new IllegalArgumentException("Usage: put <key> <value...>");
                String hash = repo.put(key, value.getBytes(StandardCharsets.UTF_8));
                System.out.println("put " + key + " -> " + hash);
            }
            case "get" -> {
                String key = singleArg(cmd, "get");
                byte[] data = repo.get(key)
                        .orElseThrow(() -> new IllegalArgumentException("Key not found: " + key));
                System.out.println(new String(data, StandardCharsets.UTF_8));
            }
            case "rm" -> {
                String key = singleArg(cmd, "rm");
                if (!repo.remove(key)) throw new IllegalArgumentException("Key not found: " + key);
                System.out.println("removed " + key);
            }
            case "ls" -> {
                noArgs(cmd, "ls");
                Map<String, String> entries = repo.workingSet();
                if (entries.isEmpty()) {
                    System.out.println("(empty)");
                } else {
                    for (var e : entries.entrySet()) {
                        System.out.println(e.getKey() + " -> " + e.getValue());
                    }
                }
            }
            case "commit" -> {
                Matcher m = P_COMMIT.matcher(cmd);
                if (!m.matches()) throw new IllegalArgumentException("Usage: commit -m \"<message>\"");
                String msg = parseCommitMessage(m.group(1));
                Commit c = repo.commit(author, msg);
                System.out.println("Committed " + c.hash());
            }
            case "branch" -> {
                String name = singleArg(cmd, "branch");
                repo.createBranch(name);
                System.out.println("Created branch " + name);
            }
            case "branches" -> {
                noArgs(cmd, "branches");
                String current = repo.headLabel();
                List<String> branches = repo.listBranches();
                if (branches.isEmpty()) {
                    System.out.println("(none)");
                } else {
                    for (String b : branches) {
                        System.out.println((b.equals(current) ? "* " : "  ") + b);
                    }
                }
            }
            case "checkout" -> {
                String name = singleArg(cmd, "checkout");
                repo.checkoutBranch(name);
                System.out.println("Checked out branch " + name);
            }
            case "log" -> {
                noArgs(cmd, "log");
                List<Repository.LogEntry> entries = repo.logHistory();
                if (entries.isEmpty()) {
                    System.out.println("No commits");
                } else {
                    StringBuilder sb = new StringBuilder();
                    for (Repository.LogEntry e : entries) {
                        if (sb.length() > 0) sb.append(NL).append(NL);
                        sb.append("commit ").append(e.hash()).append(NL)
                                .append("author ").append(e.commit().author()).append(NL)
                                .append("date   ").append(e.commit().timestamp()).append(NL)
                                .append("message ").append(e.commit().message()).append(NL)
                                .append(renderDiff(repo.diffCommits(e.commit().parentHash(), e.hash())));
                    }
                    System.out.println(sb);
                }
            }
            case "diff" -> {
                String[] args = exactArgs(cmd, 2, "diff <branchA> <branchB>");
                System.out.println(renderDiff(repo.diff(args[0], args[1])));
            }
            case "rollback" -> {
                String hash = singleArg(cmd, "rollback");
                Commit c = repo.rollback(hash);
                System.out.println("Rolled back to " + hash + " (commit " + c.hash() + ")");
            }
            case "status" -> {
                noArgs(cmd, "status");
                String cur = repo.currentCommit();
                System.out.println("HEAD: " + repo.head() + " (" + (cur == null ? "no commits" : cur) + ")");
                System.out.println("dirty: " + repo.dirty());
                System.out.println("keys: " + repo.workingSet().size());
            }
            default -> throw new IllegalArgumentException("Unsupported command: " + cmd);
        }
        return true;
    }

    private static String renderDiff(Repository.DiffResult d) {
        StringBuilder sb = new StringBuilder("diff +")
                .append(d.added().size())
                .append(" -").append(d.removed().size())
                .append(" ~").append(d.modified().size());
        if (d.isEmpty()) {
            sb.append(NL).append("(no changes)");
            return sb.toString();
        }
        for (String k : d.added()) sb.append(NL).append("  + ").append(k);
        for (String k : d.removed()) sb.append(NL).append("  - ").append(k);
        for (String k : d.modified()) sb.append(NL).append("  ~ ").append(k);
        return sb.toString();
    }

    private static Path resolveRepoRoot(String[] args) {
        String chosen = (args.length >= 1 && !args[0].isBlank()) ? args[0] : null;
        return (chosen != null ? Paths.get(chosen) : Paths.get(".")).toAbsolutePath().normalize();
    }

    private static String resolveAuthor() {
        String user = System.getenv("USERNAME");
        if (user == null || user.isBlank()) user = System.getenv("USER");
        return (user == null || user.isBlank()) ? "gitdb" : user.trim();
    }

    private static String firstToken(String cmd) {
        int sp = indexOfWhitespace(cmd);
        return sp < 0 ? cmd : cmd.substring(0, sp);
    }

    private static int indexOfWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return i;
        }
        return -1;
    }

    private static void noArgs(String cmd, String name) {
        if (!cmd.equalsIgnoreCase(name)) {
            throw new IllegalArgumentException("Usage: " + name);
        }
    }

    private static String singleArg(String cmd, String name) {
        return exactArgs(cmd, 1, name + " <arg>")[0];
    }

    private static String[] exactArgs(String cmd, int count, String usage) {
        String[] parts = cmd.split("\\s+");
        if (parts.length != count + 1) throw new IllegalArgumentException("Usage: " + usage);
        String[] args = new String[count];
        System.arraycopy(parts, 1, args, 0, count);
        return args;
    }

    // Mirrors QueryParser.parseString
    private static String parseCommitMessage(String raw) {
        String t = raw.trim();
        if (t.isEmpty()) throw new IllegalArgumentException("String cannot be blank");
        boolean quoted = (t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'"));
        if (quoted) {
            if (t.length() < 2) throw new IllegalArgumentException("String cannot be blank");
            t = t.substring(1, t.length() - 1).trim();
            if (t.isEmpty()) throw new IllegalArgumentException("String cannot be blank");
        }
        return t;
    }
}
