package com.travelmind.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.mcp.client.McpClient;

import java.net.http.HttpTimeoutException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.travelmind.agent.tools.BusinessToolResult.failure;

public final class AmapMcpClient {

    public static final String TIMEOUT_MESSAGE = "AMAP_MCP_TIMEOUT";

    private final Supplier<McpClient> clients;
    private final ObjectMapper mapper;

    public AmapMcpClient(Supplier<McpClient> clients, ObjectMapper mapper) {
        this.clients = clients;
        this.mapper = mapper;
    }

    BusinessToolResult query(String name, Map<String, String> arguments, Function<JsonNode, BusinessToolResult> read) {
        try {
            McpClient client = clients.get();
            if (client.listTools().stream().noneMatch(tool -> tool.name().equals(name))) {
                return failure("MAP_TOOL_UNAVAILABLE", "高德服务暂未提供该地图能力。");
            }

            var request = ToolExecutionRequest.builder().id(UUID.randomUUID().toString())
                    .name(name).arguments(mapper.writeValueAsString(arguments)).build();
            var response = client.executeTool(request);
            String text = response.resultText();
            if (response.isError()) {
                return TIMEOUT_MESSAGE.equals(text) ? timeout() : unavailable();
            }

            JsonNode body = text == null ? null : mapper.readTree(text);
            if (body == null || !body.isObject()) {
                return invalidResponse();
            }
            return read.apply(body);
        } catch (JsonProcessingException e) {
            return invalidResponse();
        } catch (RuntimeException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof TimeoutException || cause instanceof HttpTimeoutException) {
                    return timeout();
                }
            }
            return unavailable();
        }
    }

    static BusinessToolResult invalidResponse() {
        return failure("INVALID_MAP_RESPONSE", "高德服务返回了无法解析的数据。");
    }

    private static BusinessToolResult timeout() {
        return failure("MAP_TIMEOUT", "高德地图查询超时。");
    }

    private static BusinessToolResult unavailable() {
        return failure("MAP_UNAVAILABLE", "暂时无法完成高德地图查询。");
    }
}
