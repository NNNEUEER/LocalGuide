package com.travelmind.agent.security;

import cn.hutool.core.util.StrUtil;
import jakarta.annotation.Resource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

import static com.travelmind.agent.utils.RedisConstants.AGENT_LOCK_KEY;

@Component
public class TurnLock {

    private static final RedisScript<Long> RELEASE_SCRIPT =
            RedisScript.of(new ClassPathResource("mapper/lock.lua"), Long.class);

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    public String tryAcquire(String sessionId) {
        String key = AGENT_LOCK_KEY + sessionId;
        String lockId = StrUtil.uuid();
        Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(key, lockId, Duration.ofSeconds(120));
        return Boolean.TRUE.equals(acquired) ? lockId : null;
    }

    public Boolean release(String sessionId, String owner) {
        if (StrUtil.isBlank(sessionId) || StrUtil.isBlank(owner)) {
            return false;
        }

        String key = AGENT_LOCK_KEY + sessionId;
        Long deleted = stringRedisTemplate.execute(RELEASE_SCRIPT, List.of(key), owner);
        return Long.valueOf(1L).equals(deleted);
    }
}
