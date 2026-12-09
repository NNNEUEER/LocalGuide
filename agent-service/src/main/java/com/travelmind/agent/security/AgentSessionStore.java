package com.travelmind.agent.security;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONException;
import cn.hutool.json.JSONUtil;
import com.travelmind.agent.dto.AgentSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.Resource;
import java.time.Duration;

import static com.travelmind.agent.utils.RedisConstants.AGENT_SESSION_KEY;

@Slf4j
@Component
public class AgentSessionStore {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    public AgentSession resolve(String token){
        if(StrUtil.isBlank(token)){
            return null;
        }
        String key = AGENT_SESSION_KEY+token;
        String json = stringRedisTemplate.opsForValue().get(key);
        AgentSession session = null;
        try {
            session = JSONUtil.toBean(json, AgentSession.class);
        } catch (JSONException e) {
            log.error("Agent会话反序列化失败", e);
            return null;
        }
        Long userId = session.getUserId();
        String sessionId = session.getSessionId();
        if(userId == null ||sessionId ==null ||StrUtil.isBlank(session.getSessionId())){
            return null;
        }
        if(Boolean.TRUE.equals(stringRedisTemplate.expire(key, Duration.ofDays(7)))){
            return new AgentSession(sessionId,userId,session.getNickName(),session.getCreatedAt());
        }
        return null;
    }
}
