package com.travelmind.agent.security;

import jakarta.annotation.Resource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

import static com.travelmind.agent.utils.RedisConstants.AGENT_RATE_KEY;

@Component
public class RateLimiter {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    private static final DefaultRedisScript<Long> SCRIPT = loadScript();

    private final StringRedisTemplate redis;

    public RateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public boolean tryAcquire(String sessionId) {
        String key = "agent:rate:" + sessionId;
        Long count = redis.execute(SCRIPT, List.of(key));
        if (count == null) {
            throw new DataRetrievalFailureException("限流脚本未返回计数");
        }
        return count <= 10;
    }

    private static DefaultRedisScript<Long> loadScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("mapper/rate.lua"));
        script.setResultType(Long.class);
        return script;
    }
}
