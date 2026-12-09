package com.travelmind.dto.agent;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 请求级身份，由拦截器解析 Agent Token 后放进 request attribute。
 * 不走 ThreadLocal。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentPrincipal {

    private Long userId;

    private String nickName;

    private String sessionId;

}
