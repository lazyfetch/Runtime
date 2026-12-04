package com.runtime.engine;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.model.*;
import com.runtime.model.ExecutionResult;
import com.runtime.model.ApiResponse;
import com.runtime.model.InteractiveSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.*;

@Component
@ConditionalOnProperty(name = "executor.backend", havingValue = "docker", matchIfMissing = true)
public class DockerExecutorUtil implements CodeExecutor {

    private final DockerClient dockerClient;

    public DockerClient getDockerClient()
    {
        return dockerClient;
    }

    @Value("${runner.image.java:eclipse-temurin:17}")
    private String javaImage;
    @Value("${runner.image.python:python:3.11}")
    private String pythonImage;
    @Value("${runner.image.gcc:gcc:latest}")
    private String gccImage;
    @Value("${runner.image.node:node:18}")
    private String nodeImage;

    public DockerExecutorUtil(DockerClient dockerClient) {
        this.dockerClient = dockerClient;
    }

    @Override
    public ApiResponse<ExecutionResult> execute(String code, String language, String stdin) {

        ApiResponse<ExecutionResult> securityError = LanguageSupport.checkSecurity(code);
        if (securityError != null) return securityError;

        String containerId = null;
        Path tempDir = null;

        try {
            long startTime = System.currentTimeMillis();

            String tempDirPath = System.getProperty("java.io.tmpdir") + "/code_" + UUID.randomUUID();
            tempDir = Paths.get(tempDirPath);
            Files.createDirectories(tempDir);

            String fileName = LanguageSupport.getFileName(language, code);
            Files.writeString(tempDir.resolve(fileName), code);

            if (stdin != null && !stdin.isEmpty()) {
                Files.writeString(tempDir.resolve("input.txt"), stdin);
            }

            String dockerImage = getDockerImage(language);
            String[] command = LanguageSupport.getRunCommand(language, code, stdin, "");

            CreateContainerResponse container = dockerClient.createContainerCmd(dockerImage)
                    .withCmd(command)
                    .withHostConfig(HostConfig.newHostConfig()
                            .withBinds(new Bind(tempDirPath, new Volume("/code")))
                            .withMemory(LanguageSupport.MEMORY_LIMIT_BYTES)
                            .withNanoCPUs(500_000_000L)
                            .withNetworkMode("none")
                            .withReadonlyRootfs(false)
                            .withPidsLimit(LanguageSupport.PIDS_LIMIT))
                    .withWorkingDir("/code")
                    .exec();

            containerId = container.getId();
            dockerClient.startContainerCmd(containerId).exec();
            System.out.println("Docker container started: " + containerId);

            final String finalContainerId = containerId;
            ExecutorService executor = Executors.newSingleThreadExecutor();
            Future<Integer> future = executor.submit(() ->
                    dockerClient.waitContainerCmd(finalContainerId).start().awaitStatusCode()
            );

            int exitCode;
            boolean timedOut = false;
            try {
                exitCode = future.get(LanguageSupport.EXECUTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                timedOut = true;
                exitCode = -1;
                future.cancel(true);
                dockerClient.killContainerCmd(finalContainerId).exec();
                System.out.println("Container killed due to timeout: " + finalContainerId);
            } finally {
                executor.shutdownNow();
            }

            long executionTime = System.currentTimeMillis() - startTime;

            if (timedOut)
            {
                ExecutionResult result = new ExecutionResult(
                        "",
                        "Execution timed out after " + LanguageSupport.EXECUTION_TIMEOUT_SECONDS + " seconds",
                        "TIMEOUT",
                        exitCode,
                        executionTime
                );
                return ApiResponse.success("Execution timed out", result);
            }

            StringBuilder output = new StringBuilder();
            StringBuilder error = new StringBuilder();

            dockerClient.logContainerCmd(containerId)
                    .withStdOut(true)
                    .withStdErr(true)
                    .exec(new com.github.dockerjava.api.async.ResultCallback.Adapter<Frame>() {
                        @Override
                        public void onNext(Frame frame) {
                            String log = new String(frame.getPayload());
                            StringBuilder target = frame.getStreamType().name().equals("STDOUT") ? output : error;
                            int room = LanguageSupport.MAX_OUTPUT_CHARS - target.length();
                            if (room > 0) {
                                target.append(log, 0, Math.min(log.length(), room));
                            }
                        }
                    }).awaitCompletion();

            String stdoutStr = output.toString();
            String stderrStr = error.toString();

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

            if (containerId != null) {
                try {
                    dockerClient.removeContainerCmd(containerId).withForce(true).exec();
                    System.out.println("Docker container removed: " + containerId);
                } catch (Exception ignored) {}
            }
            if (tempDir != null) {
                LanguageSupport.deleteDirectory(tempDir.toFile());
            }
        }
    }

    private String getDockerImage(String language) {
        return switch (language.toLowerCase()) {
            case "java"             -> javaImage;
            case "python"           -> pythonImage;
            case "c", "cpp"         -> gccImage;
            case "js", "javascript" -> nodeImage;
            default -> throw new IllegalArgumentException("Unsupported language: " + language);
        };
    }

    @Override
    public InteractiveSession executeInteractive(String code, String language, java.util.function.Consumer<byte[]> onOutput) throws IOException
    {
        ApiResponse<ExecutionResult> securityError = LanguageSupport.checkSecurity(code);
        if (securityError != null)
        {
            throw new SecurityException("Blocked: " + securityError.getMessage());
        }

        String tempDirPath = System.getProperty("java.io.tmpdir") + "/interactive_" + UUID.randomUUID();
        Path tempDir = Paths.get(tempDirPath);
        Files.createDirectories(tempDir);

        String fileName = LanguageSupport.getFileName(language, code);
        Files.writeString(tempDir.resolve(fileName), code);

        String[] command = LanguageSupport.getRunCommandInteractive(language, code, "");
        String dockerImage = getDockerImage(language);

        CreateContainerResponse container = dockerClient.createContainerCmd(dockerImage)
                .withCmd(command)
                .withTty(false)
                .withStdinOpen(true)
                .withAttachStdin(true)
                .withAttachStdout(true)
                .withAttachStderr(true)
                .withHostConfig(HostConfig.newHostConfig()
                        .withBinds(new Bind(tempDirPath, new Volume("/code")))
                        .withMemory(LanguageSupport.MEMORY_LIMIT_BYTES)
                        .withNanoCPUs(500_000_000L)
                        .withNetworkMode("none")
                        .withReadonlyRootfs(false)
                        .withPidsLimit(LanguageSupport.PIDS_LIMIT))
                .withWorkingDir("/code")
                .exec();

        String containerId = container.getId();

        dockerClient.startContainerCmd(containerId).exec();

        PipedOutputStream pipedOut = new PipedOutputStream();
        PipedInputStream pipedIn = new PipedInputStream(pipedOut);

        dockerClient.attachContainerCmd(containerId)
                .withStdIn(pipedIn)
                .withStdOut(true)
                .withStdErr(true)
                .withFollowStream(true)
                .exec(new com.github.dockerjava.api.async.ResultCallback.Adapter<Frame>()
                {
                    @Override
                    public void onNext(Frame frame) {
                        if (frame != null && frame.getPayload() != null) {
                            onOutput.accept(frame.getPayload());
                        }
                    }
                });
        return new InteractiveSession(containerId, pipedOut, tempDirPath);
    }

    @Override
    public void terminate(InteractiveSession session)
    {
        try {
            dockerClient.killContainerCmd(session.getContainerId()).exec();
        } catch (Exception ignored) {}

        try {
            dockerClient.removeContainerCmd(session.getContainerId()).withForce(true).exec();
            System.out.println("Removed container: " + session.getContainerId());
        } catch (Exception ignored) {}
    }
}
