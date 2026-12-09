package com.travelmind.agent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelmind.agent.tools.AmapMcpClient;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@Conditional(AmapMcpConfig.HasKey.class)
public class AmapMcpConfig {

    @Bean(destroyMethod = "close")//当IOC容器关闭时，调用这个Bean的close()方法，释放资源
    @Lazy//等到真正需要这个Bean时再创建它
    McpClient amapRemoteClient(@Value("${agent.amap.mcp-url}") URI endpoint,
                              @Value("${agent.amap.api-key}") String apiKey) {
        //是否有Api key
        Assert.hasText(apiKey, "AMAP_MAPS_API_KEY 不能为空");
        Assert.isTrue(endpoint.getHost() != null
                        && ("https".equalsIgnoreCase(endpoint.getScheme()) || "http".equalsIgnoreCase(endpoint.getScheme()))
                        && endpoint.getUserInfo() == null && endpoint.getQuery() == null && endpoint.getFragment() == null,
                "agent.amap.mcp-url 必须是无查询参数的 HTTP 或 HTTPS 地址");

        String url = UriComponentsBuilder.fromUri(endpoint).
                queryParam("key", "{key}")//查询参数
                .encode()
                .buildAndExpand(apiKey.strip())//构建URI并替换占位符
                .toUriString();
        var transport = StreamableHttpMcpTransport.builder()
                .url(url)
                .timeout(Duration.ofSeconds(4))
                .followRedirects(false)//禁止自动跟随HTTP重定向
                .logRequests(false)//不记录请求
                .logResponses(false)//不记录响应
                .maxMessageSize(1024 * 1024)//限制单条消息大小为 1 MiB
                .build();

        return DefaultMcpClient.builder()
                .transport(transport)
                .clientName("TravelMind")
                .protocolDetectionTimeout(Duration.ofSeconds(1))
                .initializationTimeout(Duration.ofSeconds(3))
                .toolExecutionTimeout(Duration.ofSeconds(4))
                .toolExecutionTimeoutErrorMessage(AmapMcpClient.TIMEOUT_MESSAGE)
                .autoHealthCheck(false)
                .build();
    }

    @Bean
    AmapMcpClient amapMcpClient(@Qualifier("amapRemoteClient") ObjectProvider<McpClient> client,
                               ObjectMapper mapper) {//ObjectProvider是Spring提供的一种延迟获取Bean的机制
        return new AmapMcpClient(client::getObject, mapper);
    }

    static class HasKey implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return StringUtils.hasText(context.getEnvironment().getProperty("agent.amap.api-key"));
        }
    }
}
