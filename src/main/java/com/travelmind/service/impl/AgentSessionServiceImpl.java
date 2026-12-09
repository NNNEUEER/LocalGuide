package com.travelmind.service.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.travelmind.dto.agent.AgentPrincipal;
import com.travelmind.dto.agent.AgentSessionRecord;
import com.travelmind.dto.agent.AgentSessionVO;
import com.travelmind.service.IAgentSessionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.travelmind.utils.RedisConstants.AGENT_METADATA_KEY;
import static com.travelmind.utils.RedisConstants.AGENT_SESSION_KEY;
import static com.travelmind.utils.RedisConstants.AGENT_SESSION_TTL_USER;
import static com.travelmind.utils.RedisConstants.AGENT_SUMMARY_KEY;
import static com.travelmind.utils.RedisConstants.AGENT_USER_SESSION_KEY;

@Slf4j
@Service
public class AgentSessionServiceImpl implements IAgentSessionService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final RedisScript<Long> REFRESH_RECENT_SESSION =
            RedisScript.of(new ClassPathResource("refresh-agent-session.lua"), Long.class);

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /**
     * 为登录用户准备 Agent 会话。优先复用该用户的有效 Token，否则为最近会话签发新 Token。
     * 用户没有最近会话时，创建会话后再签发。
     */
    @Override
    public AgentSessionVO bootstrap(AgentPrincipal current, String existingToken) {
        if (current == null || current.getUserId() == null) {
            throw new IllegalStateException("agent session requires a logged-in user");
        }
        // 1. 现有 Token 有效且是同一用户：续期复用，不新建会话
        if (StrUtil.isNotBlank(existingToken)) {
            AgentSessionVO reused = tryReuse(existingToken, current);
            if (reused != null) {
                return reused;
            }
        }
        // 2. 沿用账号最近一次会话
        String sessionId = stringRedisTemplate.opsForValue()
                .get(AGENT_USER_SESSION_KEY + current.getUserId());
        // 3. 没有就新建
        if (StrUtil.isBlank(sessionId)) {
            sessionId = "s_" + UUID.randomUUID().toString().replace("-", "");
        }
        String token = generateToken();
        AgentSessionRecord record = new AgentSessionRecord(
                sessionId, current.getUserId(), current.getNickName(),
                System.currentTimeMillis());
        stringRedisTemplate.opsForValue().set(AGENT_SESSION_KEY + token,
                JSONUtil.toJsonStr(record), AGENT_SESSION_TTL_USER, TimeUnit.MINUTES);
        refreshRecentSession(record);
        log.info("agent session created sessionId={} userId={}", sessionId, current.getUserId());
        return buildVO(token, record);
    }

    /**
     * 校验 Agent Token。有效时续期并返回请求身份，无效时返回 null。
     */
    @Override
    public AgentPrincipal resolve(String agentToken) {
        AgentSessionRecord record = read(agentToken);
        if (record == null) {
            return null;
        }
        stringRedisTemplate.expire(AGENT_SESSION_KEY + agentToken,
                AGENT_SESSION_TTL_USER, TimeUnit.MINUTES);
        return buildPrincipal(record);
    }

    /**
     * 尝试吊销当前用户的 Agent Token。记录不存在时视为已吊销，归属其他用户时返回 false。
     */
    @Override
    public boolean revoke(Long userId, String agentToken) {
        AgentSessionRecord record = read(agentToken);
        if(record == null){
            return true;
        }
        if(!record.getUserId().equals(userId)){return false;}
        String token = AGENT_SESSION_KEY+agentToken;
        stringRedisTemplate.delete(token);
        return true;
    }

    /**
     * 尝试复用属于当前用户的有效 Token，同时续期最近会话和已有的 Metadata、摘要。
     */
    private AgentSessionVO tryReuse(String token, AgentPrincipal current) {
        AgentSessionRecord record = read(token);
        if (record == null || !current.getUserId().equals(record.getUserId())) {
            return null;
        }
        stringRedisTemplate.expire(AGENT_SESSION_KEY + token,
                AGENT_SESSION_TTL_USER, TimeUnit.MINUTES);
        refreshRecentSession(record);
        return buildVO(token, record);
    }

    private void refreshRecentSession(AgentSessionRecord record) {
        long ttlMillis = TimeUnit.MINUTES.toMillis(AGENT_SESSION_TTL_USER);
        String sessionId = record.getSessionId();
        stringRedisTemplate.execute(
                REFRESH_RECENT_SESSION,
                Arrays.asList(AGENT_USER_SESSION_KEY + record.getUserId(),
                        AGENT_METADATA_KEY + sessionId,
                        AGENT_SUMMARY_KEY + sessionId),
                sessionId,
                Long.toString(ttlMillis)
        );
    }

    /**
     * 读取并解析 Redis 中的会话记录。记录缺失时返回 null，损坏记录在返回前清理。
     */
    private AgentSessionRecord read(String token) {
        if (StrUtil.isBlank(token)) {
            return null;
        }
        String key = AGENT_SESSION_KEY + token;
        String json = stringRedisTemplate.opsForValue().get(key);
        if (StrUtil.isBlank(json)) {
            return null;
        }
        try {
            AgentSessionRecord record = JSONUtil.toBean(json, AgentSessionRecord.class);
            if (record == null
                    || StrUtil.isBlank(record.getSessionId())
                    || record.getUserId() == null) {
                log.warn("agent session record invalid, dropped");
                stringRedisTemplate.delete(key);
                return null;
            }
            return record;
        } catch (Exception e) {
            // 日志里不带 token 和完整 key
            log.warn("agent session record unreadable, dropped");
            stringRedisTemplate.delete(key);
            return null;
        }
    }

    /**
     * 组装返回给前端的会话响应，包括 Token、会话 ID、用户摘要和预计过期时间。
     */
    private AgentSessionVO buildVO(String token, AgentSessionRecord record) {
        AgentSessionVO vo = new AgentSessionVO();
        vo.setSessionId(record.getSessionId());
        vo.setAgentToken(token);
        // sessionId 在顶层已有，principal 里不再重复
        vo.setPrincipal(new AgentPrincipal(record.getUserId(),
                record.getNickName(), null));
        vo.setExpiresAt(Instant.now().plus(AGENT_SESSION_TTL_USER, ChronoUnit.MINUTES));
        vo.setHasHistory(false);
        return vo;
    }

    /**
     * 将有效的会话记录转换成请求身份，供后续逻辑获取用户和会话 ID。
     */
    private AgentPrincipal buildPrincipal(AgentSessionRecord record) {
        return new AgentPrincipal(record.getUserId(),
                record.getNickName(), record.getSessionId());
    }

    /**
     * 用 32 字节安全随机数生成 43 字符的无填充 Base64 URL Token。
     */
    private String generateToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
