package com.travelmind.agent.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Duration;

@Configuration(proxyBeanMethods = false)
public class BusinessHttpConfig {

    @Bean
    RestClient businessRestClient(RestClient.Builder builder,
                                  @Value("${agent.business.base-url}") URI baseUrl,
                                  @Value("${agent.business.connect-timeout}") Duration connectTimeout,
                                  @Value("${agent.business.read-timeout}") Duration readTimeout) {
        Assert.isTrue(baseUrl.getHost() != null
                        && ("http".equalsIgnoreCase(baseUrl.getScheme()) || "https".equalsIgnoreCase(baseUrl.getScheme()))
                        && baseUrl.getUserInfo() == null && baseUrl.getQuery() == null && baseUrl.getFragment() == null,
                "agent.business.base-url 必须是 HTTP 或 HTTPS 服务地址");
        var requestFactory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String method) throws IOException {
                super.prepareConnection(connection, method);
                //防止重定向
                connection.setInstanceFollowRedirects(false);
            }
        };
        //建立连接的超时时间
        requestFactory.setConnectTimeout(connectTimeout);
        //读取响应的超时时间
        requestFactory.setReadTimeout(readTimeout);
        return builder.baseUrl(baseUrl.toString()).requestFactory(requestFactory).build();
    }
}
