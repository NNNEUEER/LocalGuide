package com.travelmind.agent.controller;

import jakarta.annotation.Resource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class HealthzController {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @GetMapping("/healthz")
    public ResponseEntity<Map<String, String>> healthz(){
        try {
            String pong = stringRedisTemplate.execute(
                    (RedisCallback<String>) connection -> connection.ping()
            );

            if ("PONG".equals(pong)) {
                return ResponseEntity.ok(Map.of("status", "UP"));
            }
        } catch (DataAccessException e) {
            // Redis 连接异常或命令执行失败
        }

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("status", "DOWN"));
    }
}
