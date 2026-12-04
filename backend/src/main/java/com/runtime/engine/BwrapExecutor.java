package com.runtime.engine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.runtime.model.ApiResponse;
import com.runtime.model.ExecutionResult;
import com.runtime.model.InteractiveSession;

import jakarta.annotation.PostConstruct;

@Component
@ConditionalOnProperty(name = "executor.backend", havingValue = "bwrap")
public class BwrapExecutor implements CodeExecutor
{
    private static final String JVM_MEMORY_FLAG = "-XX:MaxRAM=" + LanguageSupport.MEMORY_LIMIT_BYTES;
    private static final String JAVA_CDS_ARCHIVE = "/opt/cds/app.jsa";
    private static final String LAUNCHER =
            "echo $$ > \"$1/cgroup.procs\" || exit 125; ulimit -c 0; ulimit -f 20480; s=$2; shift 2; exec \"$@\" 9<\"$s\"";

    private final CgroupManager cgroups;

    @Value("${executor.bwrap.binary:bwrap}")
    private String bwrapBinary;

    @Value("${executor.bwrap.rootfs-dir:/opt/runtime/rootfs}")
    private String rootfsDir;

    @Value("${executor.bwrap.seccomp-file:/opt/runtime/seccomp.bpf}")
    private String seccompFile;

    private final Map<String, List<String>> runnerEnv = new HashMap<>();
    private boolean disableUserns;
    private String javaExtraFlags = JVM_MEMORY_FLAG;

    public BwrapExecutor(CgroupManager cgroups)
    {
        this.cgroups = cgroups;
    }

    @PostConstruct
    public void init() throws IOException, InterruptedException
    {
        if (!Files.isReadable(Path.of(seccompFile))) {
            throw new IllegalStateException("Seccomp filter not found: " + seccompFile);
        }
        for (String key : new String[]{"java", "python", "gcc", "node"}) {
            Path root = Path.of(rootfsDir, key);
            if (!Files.isDirectory(root.resolve("code"))) {
                throw new IllegalStateException("Runner rootfs missing or incomplete: " + root);
            }
            List<String> env = new ArrayList<>();
            Path envFile = Path.of(rootfsDir, key + ".env");
            if (Files.exists(envFile)) {
                for (String line : Files.readAllLines(envFile)) {
                    int eq = line.indexOf('=');
                    if (eq > 0) {
                        env.add(line.substring(0, eq));
                        env.add(line.substring(eq + 1));
                    }
                }
            }
            runnerEnv.put(key, env);
        }

        Process p = new ProcessBuilder(bwrapBinary, "--version").redirectErrorStream(true).start();
        String version = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor();
        Matcher m = Pattern.compile("(\\d+)\\.(\\d+)").matcher(version);
        disableUserns = m.find() && (Integer.parseInt(m.group(1)) > 0 || Integer.parseInt(m.group(2)) >= 8);

        if (Files.isReadable(Path.of(rootfsDir, "java", JAVA_CDS_ARCHIVE.substring(1)))) {
            javaExtraFlags = JVM_MEMORY_FLAG + " -XX:SharedArchiveFile=" + JAVA_CDS_ARCHIVE + " -Xlog:cds=off -Xlog:cds+dynamic=off";
        }
        System.out.println("bwrap executor ready: " + version + ", rootfs " + rootfsDir
                + (javaExtraFlags.contains("SharedArchiveFile") ? ", Java CDS archive enabled" : ""));
    }

    private List<String> sandboxCommand(String language, Path cgroup, String codeDir, String[] command)
    {
        String key = LanguageSupport.getRunnerKey(language);
        List<String> cmd = new ArrayList<>(List.of(
                "sh", "-c", LAUNCHER, "sandbox", cgroup.toString(), seccompFile,
                bwrapBinary,
                "--unshare-all", "--unshare-user"));
        if (disableUserns) cmd.add("--disable-userns");
        cmd.addAll(List.of(
                "--die-with-parent", "--new-session", "--hostname", "runtime",
                "--ro-bind", Path.of(rootfsDir, key).toString(), "/",
                "--bind", codeDir, "/code",
                "--tmpfs", "/tmp",
                "--proc", "/proc",
                "--dev", "/dev",
                "--chdir", "/code",
                "--clearenv"));
        List<String> env = runnerEnv.get(key);
        for (int i = 0; i + 1 < env.size(); i += 2) {
            cmd.addAll(List.of("--setenv", env.get(i), env.get(i + 1)));
        }
        cmd.addAll(List.of("--setenv", "HOME", "/tmp", "--seccomp", "9", "--"));
        cmd.addAll(List.of(command));
        return cmd;
    }

    @Override
    public ApiResponse<ExecutionResult> execute(String code, String language, String stdin)
    {
        ApiResponse<ExecutionResult> securityError = LanguageSupport.checkSecurity(code);
        if (securityError != null) return securityError;

        Path tempDir = null;
        Path cgroup = null;

        try {
            long startTime = System.currentTimeMillis();

            tempDir = Paths.get(System.getProperty("java.io.tmpdir"), "code_" + UUID.randomUUID());
            Files.createDirectories(tempDir);
            Files.writeString(tempDir.resolve(LanguageSupport.getFileName(language, code)), code);
            if (stdin != null && !stdin.isEmpty()) {
                Files.writeString(tempDir.resolve("input.txt"), stdin);
            }

            String[] command = LanguageSupport.getRunCommand(language, code, stdin, javaExtraFlags);
            cgroup = cgroups.createRun();

            Process process = new ProcessBuilder(sandboxCommand(language, cgroup, tempDir.toString(), command))
                    .redirectInput(new File("/dev/null"))
                    .start();

            OutputCollector out = new OutputCollector(process.getInputStream());
            OutputCollector err = new OutputCollector(process.getErrorStream());
            out.start();
            err.start();

            boolean finished = process.waitFor(LanguageSupport.EXECUTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                cgroups.kill(cgroup);
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                long executionTime = System.currentTimeMillis() - startTime;
                ExecutionResult result = new ExecutionResult(
                        "",
                        "Execution timed out after " + LanguageSupport.EXECUTION_TIMEOUT_SECONDS + " seconds",
                        "TIMEOUT",
                        -1,
                        executionTime
                );
                return ApiResponse.success("Execution timed out", result);
            }

            int exitCode = process.exitValue();
            out.join(2000);
            err.join(2000);
            long executionTime = System.currentTimeMillis() - startTime;

            String stdoutStr = out.text();
            String stderrStr = err.text();
            String errorType = LanguageSupport.classifyError(exitCode, stdoutStr, stderrStr);

            ExecutionResult result = new ExecutionResult(stdoutStr, stderrStr, errorType, exitCode, executionTime);
            return ApiResponse.success("Code executed successfully", result);
        }
        catch (Exception e)
        {
            return ApiResponse.error("Execution failed: " + e.getMessage());
        }
        finally
        {
            cgroups.destroy(cgroup);
            if (tempDir != null) {
                LanguageSupport.deleteDirectory(tempDir.toFile());
            }
        }
    }

    @Override
    public InteractiveSession executeInteractive(String code, String language, Consumer<byte[]> onOutput) throws IOException
    {
        ApiResponse<ExecutionResult> securityError = LanguageSupport.checkSecurity(code);
        if (securityError != null)
        {
            throw new SecurityException("Blocked: " + securityError.getMessage());
        }

        Path tempDir = Paths.get(System.getProperty("java.io.tmpdir"), "interactive_" + UUID.randomUUID());
        Files.createDirectories(tempDir);
        Files.writeString(tempDir.resolve(LanguageSupport.getFileName(language, code)), code);

        String[] command = LanguageSupport.getRunCommandInteractive(language, code, javaExtraFlags);
        Path cgroup = cgroups.createRun();

        Process process;
        try {
            process = new ProcessBuilder(sandboxCommand(language, cgroup, tempDir.toString(), command))
                    .redirectErrorStream(true)
                    .start();
        } catch (IOException e) {
            cgroups.destroy(cgroup);
            LanguageSupport.deleteDirectory(tempDir.toFile());
            throw e;
        }

        Thread reader = new Thread(() -> {
            byte[] buf = new byte[4096];
            try (InputStream in = process.getInputStream()) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    byte[] chunk = new byte[n];
                    System.arraycopy(buf, 0, chunk, 0, n);
                    onOutput.accept(chunk);
                }
            } catch (IOException ignored) {
            }
        }, "sandbox-output");
        reader.setDaemon(true);
        reader.start();

        InteractiveSession session = new InteractiveSession("bwrap-" + cgroup.getFileName(), process.getOutputStream(), tempDir.toString());
        session.setProcess(process);
        session.setCgroupPath(cgroup.toString());
        return session;
    }

    @Override
    public void terminate(InteractiveSession session)
    {
        if (session.getCgroupPath() != null) {
            cgroups.destroy(Path.of(session.getCgroupPath()));
        }
        if (session.getProcess() != null) {
            session.getProcess().destroyForcibly();
        }
    }

    private static final class OutputCollector extends Thread
    {
        private final InputStream in;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        OutputCollector(InputStream in)
        {
            this.in = in;
            setDaemon(true);
        }

        @Override
        public void run()
        {
            byte[] buf = new byte[8192];
            try (in) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    int room = LanguageSupport.MAX_OUTPUT_CHARS - buffer.size();
                    if (room > 0) buffer.write(buf, 0, Math.min(n, room));
                }
            } catch (IOException ignored) {
            }
        }

        String text()
        {
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }
}
