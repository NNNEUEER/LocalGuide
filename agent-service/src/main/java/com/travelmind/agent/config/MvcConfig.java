package com.travelmind.agent.config;

import com.travelmind.agent.security.AgentSessionStore;
import com.travelmind.agent.utils.AgentTokenInterceptor;
import jakarta.annotation.Resource;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class MvcConfig implements WebMvcConfigurer {

    @Resource
    private AgentTokenInterceptor agentTokenInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(agentTokenInterceptor)
                .addPathPatterns("/turns");
    }
}
