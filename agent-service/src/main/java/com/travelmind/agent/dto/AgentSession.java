package com.travelmind.agent.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class AgentSession {

    private String sessionId;

    private Long userId;

    private String nickName;

    /** epoch millis；时间统一存 long，避免 Hutool JSON 往返 Instant/LocalDateTime 出问题 */
    private long createdAt;
}
