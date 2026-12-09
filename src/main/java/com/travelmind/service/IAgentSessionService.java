package com.travelmind.service;

import com.travelmind.dto.agent.AgentPrincipal;
import com.travelmind.dto.agent.AgentSessionVO;

public interface IAgentSessionService {

    /**
     * 进入聊天页：优先复用现有 Token，其次复用账号最近会话，最后新建。
     */
    AgentSessionVO bootstrap(AgentPrincipal current, String existingToken);

    /**
     * 校验 Agent Token 并滑动续期，无效返回 null。
     */
    AgentPrincipal resolve(String agentToken);

    /**
     * 注销当前 Agent Token。
     */
    boolean revoke(Long userId, String agentToken);
}
