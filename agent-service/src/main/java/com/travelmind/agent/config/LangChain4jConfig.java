package com.travelmind.agent.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.Map;

@Configuration(proxyBeanMethods = false)
public class LangChain4jConfig {

    // 关闭Deepseek思考模式
    private static final Map<String, Object> DEEPSEEK_NO_THINKING =
            Map.of("thinking", Map.of("type", "disabled"));

    @Bean
    @ConditionalOnProperty(prefix = "agent.model", name = "provider", havingValue = "openai-compatible")
    ChatModel chatModel(@Value("${agent.model.base-url}") String baseUrl,
                        @Value("${agent.model.api-key}") String apiKey,
                        @Value("${agent.model.name}") String modelName,
                        @Value("${agent.model.reasoning-effort}") String reasoningEffort) {
        Assert.hasText(baseUrl, "AGENT_MODEL_BASE_URL is required");
        Assert.hasText(apiKey, "AGENT_MODEL_API_KEY is required");
        Assert.hasText(modelName, "AGENT_MODEL_NAME is required");

        var builder = OpenAiChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)
                .maxTokens(512)
                .timeout(Duration.ofSeconds(12))
                .maxRetries(0)
                .logRequests(false)
                .logResponses(false);
        if (modelName.startsWith("deepseek-")) {
            builder.customParameters(DEEPSEEK_NO_THINKING);
        } else if (StringUtils.hasText(reasoningEffort)) {
            builder.reasoningEffort(reasoningEffort);
        }
        return builder.build();
    }
    @Bean
    @ConditionalOnProperty(
            prefix = "agent.model",
            name = "provider",
            havingValue = "openai-compatible"
    )
    StreamingChatModel streamingChatModel(
            @Value("${agent.model.base-url}") String baseUrl,
            @Value("${agent.model.api-key}") String apiKey,
            @Value("${agent.model.name}") String modelName,
            @Value("${agent.model.reasoning-effort}") String reasoningEffort) {

        Assert.hasText(baseUrl, "AGENT_MODEL_BASE_URL is required");
        Assert.hasText(apiKey, "AGENT_MODEL_API_KEY is required");
        Assert.hasText(modelName, "AGENT_MODEL_NAME is required");

        var builder = OpenAiStreamingChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .modelName(modelName)
                .maxTokens(4096)
                .timeout(Duration.ofSeconds(90))
                .logRequests(false)
                .logResponses(false);

        if (modelName.startsWith("deepseek-")) {
            builder.customParameters(DEEPSEEK_NO_THINKING);
        } else if (StringUtils.hasText(reasoningEffort)) {
            builder.reasoningEffort(reasoningEffort);
        }

        return builder.build();
    }
}
