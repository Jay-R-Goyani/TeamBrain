package com.teambrain.connectors.handbook;

import com.teambrain.connectors.spi.ConnectorException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Minimal read-only wrapper around the git CLI for one repository. */
class Git {

    private final Path repo;

    Git(Path repo) {
        this.repo = repo;
    }

    void requireRepository() throws ConnectorException {
        if (!Files.isDirectory(repo.resolve(".git"))) {
            throw new ConnectorException("handbook repository not found at " + repo.toAbsolutePath()
                    + " (run: make handbook-clone)", false);
        }
    }

    String head() throws ConnectorException {
        return run("rev-parse", "HEAD").trim();
    }

    boolean hasCommit(String sha) throws ConnectorException {
        return tryRun("cat-file", "-e", sha + "^{commit}");
    }

    /** All files under {@code dir} at {@code commit}. */
    List<String> listFiles(String commit, String dir) throws ConnectorException {
        return split(run("ls-tree", "-r", "-z", "--name-only", commit, "--", dir));
    }

    record Change(char status, String path) {
    }

    /** Added/modified/deleted files under {@code dir} between two commits (renames show as D + A). */
    List<Change> diff(String from, String to, String dir) throws ConnectorException {
        List<String> parts = split(run("diff", "--name-status", "-z", "--no-renames", from, to, "--", dir));
        var changes = new ArrayList<Change>();
        for (int i = 0; i + 1 < parts.size(); i += 2) {
            changes.add(new Change(parts.get(i).charAt(0), parts.get(i + 1)));
        }
        return changes;
    }

    private static List<String> split(String nulSeparated) {
        var out = new ArrayList<String>();
        for (String s : nulSeparated.split("\0")) {
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    private boolean tryRun(String... args) throws ConnectorException {
        return exec(args).exit == 0;
    }

    private String run(String... args) throws ConnectorException {
        Result r = exec(args);
        if (r.exit != 0) {
            throw new ConnectorException("git " + args[0] + " failed: " + r.stderr.strip(), false);
        }
        return r.stdout;
    }

    private record Result(int exit, String stdout, String stderr) {
    }

    private Result exec(String... args) throws ConnectorException {
        var cmd = new ArrayList<String>(List.of("git", "-C", repo.toString()));
        cmd.addAll(List.of(args));
        try {
            Process p = new ProcessBuilder(cmd).start();
            p.getOutputStream().close();
            var out = new ByteArrayOutputStream();
            var err = new ByteArrayOutputStream();
            Thread errReader = Thread.ofVirtual().start(() -> copy(p.getErrorStream(), err));
            copy(p.getInputStream(), out);
            if (!p.waitFor(5, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                throw new ConnectorException("git " + args[0] + " timed out", true);
            }
            errReader.join();
            return new Result(p.exitValue(), out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new ConnectorException("could not run git (is it installed?): " + e.getMessage(), false, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConnectorException("interrupted while running git", true, e);
        }
    }

    private static void copy(InputStream in, ByteArrayOutputStream out) {
        try (in) {
            in.transferTo(out);
        } catch (IOException ignored) {
            // the exit code tells us whether the command worked
        }
    }
}
