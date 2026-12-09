package com.travelmind.controller;

import cn.hutool.core.util.StrUtil;
import com.travelmind.dto.Result;
import com.travelmind.dto.agent.AgentPrincipal;
import com.travelmind.dto.agent.AgentSessionVO;
import com.travelmind.service.IAgentSessionService;
import com.travelmind.utils.UserHolder;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import jakarta.annotation.Resource;

@RestController
@RequestMapping("/assistant")
public class AssistantController {

    @Resource
    private IAgentSessionService agentSessionService;

    @GetMapping("/session")
    public Result getSession(
            @RequestHeader(value = "X-Agent-Token",required = false) String agentToken){
        Long userId = UserHolder.getUser().getId();
        String userNickName = UserHolder.getUser().getNickName();
        AgentPrincipal current = new AgentPrincipal(userId,userNickName,null);
        AgentSessionVO result = agentSessionService.bootstrap(current,agentToken);
        return Result.ok(result);
    }

    @DeleteMapping("/session")
    public ResponseEntity<Result> deleteSession(
        @RequestHeader(value = "X-Agent-Token",required = false) String agentToken
    ){
        if(StrUtil.isBlank(agentToken)){
            return ResponseEntity.status(401).build();
        }
        Long userId =UserHolder.getUser().getId();
        boolean result = agentSessionService.revoke(userId, agentToken);
        if(!result){
            return ResponseEntity.status(403).build();
        }
        return ResponseEntity.ok(Result.ok());
    }
}
