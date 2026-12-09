package com.travelmind.agent.utils;

import cn.hutool.core.bean.BeanUtil;
import com.travelmind.agent.dto.AgentSession;
import com.travelmind.agent.security.AgentSessionStore;
import com.travelmind.agent.security.RateLimiter;
import jakarta.annotation.Resource;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class AgentTokenInterceptor implements HandlerInterceptor {

    @Resource
    private AgentSessionStore agentSessionStore;

    @Resource
    private RateLimiter rateLimiter;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if(request.getDispatcherType()== DispatcherType.ASYNC && request.getAttribute("session") instanceof AgentSession){
            return true;
        }
        String token = request.getHeader("X-Agent-Token");
        AgentSession session = new AgentSession();
        //黑马点评服务为用户初始化一个Agent Token，然后用户之后向Agent服务发请求的时候就带着这个，
        // agent:session:<token>就能拿到session信息
        try {
            session = agentSessionStore.resolve(token);
        } catch (DataAccessException e) {
            response.setStatus(503);
            return false;
        }
        if(BeanUtil.isEmpty(session)){
            response.setStatus(401);
            return false;
        }
        try {
            if (!rateLimiter.tryAcquire(session.getSessionId())) {
                response.setStatus(429);
                return false;
            }
        } catch (DataAccessException e) {
            response.setStatus(503);
            return false;
        }
        request.setAttribute("session",session);
        return true;
    }
}
