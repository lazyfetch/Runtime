package com.runtime.engine;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

@Component
@ConditionalOnProperty(name = "executor.backend", havingValue = "bwrap")
public class CgroupManager
{
    private static final String CONTROLLERS = "+memory +pids +cpu";
    private static final String CPU_MAX = "50000 100000";

    private Path base;

    @PostConstruct
    public void init() throws IOException
    {
        String own = Files.readAllLines(Path.of("/proc/self/cgroup")).stream()
                .filter(l -> l.startsWith("0::"))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("cgroup v2 is required for the bwrap executor"))
                .substring(3);
        Path current = Path.of("/sys/fs/cgroup" + own);
        base = current.getFileName() != null && current.getFileName().toString().equals("backend")
                ? current.getParent()
                : current;

        String available = Files.readString(base.resolve("cgroup.controllers"));
        for (String c : new String[]{"memory", "pids", "cpu"}) {
            if (!available.contains(c)) {
                throw new IllegalStateException("cgroup controller '" + c + "' not delegated to " + base
                        + " (run the service with Delegate=yes)");
            }
        }

        try {
            Path backend = base.resolve("backend");
            Files.createDirectories(backend);
            for (String pid : Files.readAllLines(base.resolve("cgroup.procs"))) {
                if (!pid.isBlank()) {
                    Files.writeString(backend.resolve("cgroup.procs"), pid.trim());
                }
            }
            if (!Files.readString(base.resolve("cgroup.subtree_control")).contains("memory")) {
                Files.writeString(base.resolve("cgroup.subtree_control"), CONTROLLERS);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot manage cgroup " + base + " (run the service with Delegate=yes): " + e.getMessage(), e);
        }

        try (DirectoryStream<Path> stale = Files.newDirectoryStream(base, "run-*")) {
            for (Path p : stale) destroy(p);
        }
        System.out.println("Sandbox cgroups ready under " + base);
    }

    public Path createRun() throws IOException
    {
        Path run = base.resolve("run-" + UUID.randomUUID());
        Files.createDirectory(run);
        Files.writeString(run.resolve("memory.max"), String.valueOf(LanguageSupport.MEMORY_LIMIT_BYTES));
        Path swap = run.resolve("memory.swap.max");
        if (Files.exists(swap)) {
            Files.writeString(swap, String.valueOf(LanguageSupport.MEMORY_LIMIT_BYTES));
        }
        Files.writeString(run.resolve("pids.max"), String.valueOf(LanguageSupport.PIDS_LIMIT));
        Files.writeString(run.resolve("cpu.max"), CPU_MAX);
        return run;
    }

    public void kill(Path run)
    {
        try {
            Path killFile = run.resolve("cgroup.kill");
            if (Files.exists(killFile)) {
                Files.writeString(killFile, "1");
                return;
            }
            for (String pid : Files.readAllLines(run.resolve("cgroup.procs"))) {
                if (!pid.isBlank()) {
                    ProcessHandle.of(Long.parseLong(pid.trim())).ifPresent(ProcessHandle::destroyForcibly);
                }
            }
        } catch (IOException | NumberFormatException ignored) {
        }
    }

    public void destroy(Path run)
    {
        if (run == null || !Files.isDirectory(run)) return;
        kill(run);
        for (int i = 0; i < 40; i++) {
            try {
                Files.delete(run);
                return;
            } catch (IOException e) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        System.err.println("Could not remove cgroup " + run);
    }
}
