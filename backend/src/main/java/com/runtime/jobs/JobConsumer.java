package com.runtime.jobs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.runtime.engine.CodeExecutor;
import com.runtime.model.ApiResponse;
import com.runtime.model.ExecutionResult;
import com.runtime.service.SubmissionService;

import jakarta.annotation.PreDestroy;

@Service
@ConditionalOnProperty(name = "redis.enabled", havingValue = "true")
public class JobConsumer
{
    private final StringRedisTemplate redisTemplate;
    private static final String QUEUE_NAME = "Runtime";
    private final CodeExecutor codeExecutor;
    private final SubmissionService submissionService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${executor.workers:1}")
    private int workers;

    @Value("${executor.min-free-mb:0}")
    private long minFreeMb;

    @Value("${executor.max-memory-pressure:0}")
    private double maxMemoryPressure;

    private final List<Thread> workerThreads = new ArrayList<>();
    private volatile boolean running = true;

    public JobConsumer(StringRedisTemplate redisTemplate,
                       CodeExecutor codeExecutor,
                       SubmissionService submissionService)
    {
        this.redisTemplate = redisTemplate;
        this.codeExecutor = codeExecutor;
        this.submissionService = submissionService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startWorkers()
    {
        int count = Math.max(1, workers);
        for (int i = 0; i < count; i++)
        {
            final boolean primary = i == 0;
            Thread t = new Thread(() -> workerLoop(primary), "job-worker-" + i);
            t.setDaemon(true);
            t.start();
            workerThreads.add(t);
        }
        System.out.println("Started " + count + " job worker(s), min free memory " + minFreeMb
                + " MB, max memory pressure " + maxMemoryPressure + "%");
    }

    @PreDestroy
    public void stopWorkers()
    {
        running = false;
        workerThreads.forEach(Thread::interrupt);
    }

    private void workerLoop(boolean primary)
    {
        while (running)
        {
            try
            {
                if (!primary && memoryConstrained())
                {
                    Thread.sleep(500);
                    continue;
                }
                String jobData = redisTemplate.opsForList().rightPop(QUEUE_NAME, Duration.ofSeconds(5));
                if (jobData != null)
                {
                    processJob(jobData);
                }
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                return;
            }
            catch (Exception e)
            {
                if (!running) return;
                System.err.println("Job worker error: " + e.getMessage());
                try
                {
                    Thread.sleep(1000);
                }
                catch (InterruptedException ie)
                {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private boolean memoryConstrained()
    {
        if (minFreeMb > 0 && availableMemoryMb() < minFreeMb)
        {
            return true;
        }
        return maxMemoryPressure > 0 && memoryPressure() > maxMemoryPressure;
    }

    private static double memoryPressure()
    {
        try
        {
            for (String line : Files.readAllLines(Path.of("/proc/pressure/memory")))
            {
                if (line.startsWith("some "))
                {
                    for (String field : line.split(" "))
                    {
                        if (field.startsWith("avg10="))
                        {
                            return Double.parseDouble(field.substring(6));
                        }
                    }
                }
            }
        }
        catch (IOException | NumberFormatException ignored)
        {
        }
        return 0;
    }

    private static long availableMemoryMb()
    {
        try
        {
            for (String line : Files.readAllLines(Path.of("/proc/meminfo")))
            {
                if (line.startsWith("MemAvailable:"))
                {
                    return Long.parseLong(line.replaceAll("\\D+", "")) / 1024;
                }
            }
        }
        catch (IOException | NumberFormatException ignored)
        {
        }
        return Long.MAX_VALUE;
    }

    private void processJob(String jobData)
    {
        System.out.println("Popped job: " + jobData);
        String jobId = null;

        try
        {
            JsonNode node = objectMapper.readTree(jobData);
            jobId            = node.get("jobId").asText();
            String code     = node.get("code").asText();
            String language = node.get("language").asText();
            String stdin    = node.get("stdin").asText();
            String cacheKey = node.has("cacheKey") ? node.get("cacheKey").asText() : null;

            redisTemplate.opsForValue().set("status:" + jobId, "RUNNING");

            ApiResponse<ExecutionResult> result = codeExecutor.execute(code, language, stdin);

            String resultJson = objectMapper.writeValueAsString(result);

            redisTemplate.opsForValue().set("result:" + jobId, resultJson, Duration.ofHours(1));
            redisTemplate.opsForValue().set("status:" + jobId, "COMPLETED", Duration.ofHours(1));

            // Only cache real program results
            if (cacheKey != null && result.getData() != null)
            {
                redisTemplate.opsForValue().set(cacheKey, resultJson, Duration.ofHours(1));
                System.out.println("Result cached: " + cacheKey);
            }

            if (result.getData() != null && node.has("userId"))
            {
                try
                {
                    Long userId    = Long.parseLong(node.get("userId").asText());
                    Long projectId = node.has("projectId") ? Long.parseLong(node.get("projectId").asText()) : null;
                    submissionService.record(userId, language, code, result.getData(), projectId);
                }
                catch (Exception e)
                {
                    System.err.println("Failed to record submission: " + e.getMessage());
                }
            }

            System.out.println("Job completed: " + jobId);
        }
        catch (Throwable e)
        {
            System.err.println("Failed to process job: " + e.getMessage());
            if (jobId != null)
            {
                redisTemplate.opsForValue().set("status:" + jobId, "FAILED");
            }
        }
    }
}
