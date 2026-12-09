package com.travelmind.agent.memory;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

import java.util.List;

import static com.travelmind.agent.utils.RedisConstants.AGENT_SUMMARY_KEY;
import static com.travelmind.agent.utils.RedisConstants.AGENT_USER_SESSION_KEY;

@Component
public class RecentSummaryStore {

    private static final RedisScript<Long> SAVE_SUMMARY =
            RedisScript.of(new ClassPathResource("mapper/save-recent-summary.lua"), Long.class);

    private final StringRedisTemplate redis;

    public RecentSummaryStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public String load(String sessionId) {
        return redis.opsForValue().get(key(sessionId));
    }

    /**
     * 按最近会话的剩余保留期覆盖摘要。指针无效或指向其他会话时返回 false。
     */
    public boolean save(Long userId, String sessionId, String summary) {
        Assert.notNull(userId, "userId is required");
        Assert.hasText(summary, "summary is required");
        Long result = redis.execute(
                SAVE_SUMMARY,
                List.of(AGENT_USER_SESSION_KEY + userId, key(sessionId)),
                sessionId,
                summary
        );
        return Long.valueOf(1).equals(result);
    }

    public void delete(String sessionId) {
        redis.delete(key(sessionId));
    }

    private static String key(String sessionId) {
        Assert.hasText(sessionId, "sessionId is required");
        return AGENT_SUMMARY_KEY + sessionId;
    }
}
