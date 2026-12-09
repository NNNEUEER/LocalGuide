package com.travelmind.dto.agent;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 存在 Redis 里的 Agent 会话记录，不对外暴露。
 * 只做凭证与会话绑定，不放聊天内容。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentSessionRecord {

    private String sessionId;

    private Long userId;

    private String nickName;

    /** epoch millis；时间统一存 long，避免 Hutool JSON 往返 Instant/LocalDateTime 出问题 */
    private long createdAt;
}
