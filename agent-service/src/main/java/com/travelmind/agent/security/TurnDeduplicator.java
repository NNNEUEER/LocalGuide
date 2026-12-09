package com.travelmind.agent.security;

import jakarta.annotation.Resource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;

import static com.travelmind.agent.utils.RedisConstants.AGENT_TURN_KEY;

@Component
public class TurnDeduplicator {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    public void tryRegister(String sessionId, String clientMessageId) {
        String key = AGENT_TURN_KEY + sessionId + ":" + clientMessageId;
        Boolean registered = stringRedisTemplate.opsForValue()
                .setIfAbsent(key, "1", Duration.ofMinutes(10));
        if (registered == null) {
            throw new DataRetrievalFailureException("消息去重登记未返回结果");
        }
        if (!registered) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "重复提交消息"
            );
        }
    }
}
