package com.runtime.controller;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController
{
    private final DataSource dataSource;
    private final ObjectProvider<RedisConnectionFactory> redis;

    public HealthController(DataSource dataSource, ObjectProvider<RedisConnectionFactory> redis)
    {
        this.dataSource = dataSource;
        this.redis = redis;
    }

    @GetMapping("/api/health")
    public ResponseEntity<Map<String, String>> health()
    {
        Map<String, String> checks = new LinkedHashMap<>();
        checks.put("status", "UP");
        checks.put("database", databaseUp() ? "UP" : "DOWN");
        RedisConnectionFactory factory = redis.getIfAvailable();
        if (factory != null)
        {
            checks.put("redis", redisUp(factory) ? "UP" : "DOWN");
        }
        boolean up = !checks.containsValue("DOWN");
        checks.put("status", up ? "UP" : "DOWN");
        return ResponseEntity.status(up ? 200 : 503).body(checks);
    }

    private boolean databaseUp()
    {
        try (Connection connection = dataSource.getConnection())
        {
            return connection.isValid(2);
        }
        catch (Exception e)
        {
            return false;
        }
    }

    private boolean redisUp(RedisConnectionFactory factory)
    {
        try (RedisConnection connection = factory.getConnection())
        {
            return "PONG".equals(connection.ping());
        }
        catch (Exception e)
        {
            return false;
        }
    }
}
