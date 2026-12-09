package com.travelmind.agent.memory;

import cn.hutool.json.JSONException;
import cn.hutool.json.JSONUtil;
import com.travelmind.agent.dto.SessionMetaData;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.travelmind.agent.utils.RedisConstants.AGENT_METADATA_KEY;
import static com.travelmind.agent.utils.RedisConstants.AGENT_SUMMARY_KEY;
import static com.travelmind.agent.utils.RedisConstants.AGENT_USER_SESSION_KEY;

@Component
@Slf4j
public class SessionMetaDataStore {

    private static final Duration RECENT_SESSION_TTL = Duration.ofDays(7);
    private static final RedisScript<Long> SAVE_FOR_RECENT_SESSION =
            RedisScript.of(new ClassPathResource("mapper/save-session-metadata.lua"), Long.class);

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    public SessionMetaData load(String sessionId) {
        String json = stringRedisTemplate.opsForValue().get(key(sessionId));
        if (json == null) {
            return null;
        }
        if (!JSONUtil.isJsonObj(json)) {
            log.warn("会话元数据不是 JSON 对象，sessionId={}", sessionId);
            return null;
        }
        try {
            return JSONUtil.toBean(json, SessionMetaData.class);
        } catch (JSONException e) {
            log.warn("会话元数据解析失败，sessionId={}", sessionId);
            return null;
        }
    }

    public void save(String sessionId, SessionMetaData sessionMetaData, Instant expiresAt) {
        String key = key(sessionId);
        Assert.notNull(sessionMetaData, "sessionMetaData is required");
        Assert.notNull(expiresAt, "expiresAt is required");
        long ttlMillis = Duration.between(Instant.now(), expiresAt).toMillis();
        Assert.isTrue(ttlMillis > 0, "expiresAt must be in the future");

        String data = JSONUtil.toJsonStr(sessionMetaData);
        stringRedisTemplate.opsForValue().set(key, data, ttlMillis, TimeUnit.MILLISECONDS);
    }

    public void saveForRecentSession(Long userId, String sessionId, SessionMetaData sessionMetaData) {
        Assert.notNull(userId, "userId is required");
        Assert.notNull(sessionMetaData, "sessionMetaData is required");
        String metadataKey = key(sessionId);
        stringRedisTemplate.execute(
                SAVE_FOR_RECENT_SESSION,
                //这里对Recent Summary仅做续期处理，更新在专用类的lua脚本
                List.of(AGENT_USER_SESSION_KEY + userId, metadataKey, AGENT_SUMMARY_KEY + sessionId),
                sessionId,
                JSONUtil.toJsonStr(sessionMetaData),
                Long.toString(RECENT_SESSION_TTL.toMillis())
        );
    }

    public void delete(String sessionId) {
        stringRedisTemplate.delete(key(sessionId));
    }

    private static String key(String sessionId) {
        Assert.hasText(sessionId, "sessionId is required");
        return AGENT_METADATA_KEY + sessionId;
    }
}
