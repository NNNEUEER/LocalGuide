package com.travelmind.dto.agent;

import lombok.Data;

import java.time.Instant;

/**
 * 进入聊天页时返回给浏览器的会话凭据。
 */
@Data
public class AgentSessionVO {

    private String sessionId;

    private String agentToken;

    private AgentPrincipal principal;

    private Instant expiresAt;

    /** 第一阶段没有 Python 会话存储，固定 false */
    private boolean hasHistory;
}
