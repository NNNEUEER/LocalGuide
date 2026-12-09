package com.travelmind.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.travelmind.agent.tools.BusinessToolResult.failure;
import static com.travelmind.agent.tools.BusinessToolResult.success;

final class BusinessQueryClient {

    private static final int MAX_REQUESTS_PER_TURN = 6;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final ObjectReader jsonReader;
    private final String businessToken;
    //线程安全的整形计数器
    private final AtomicInteger requests = new AtomicInteger();

    BusinessQueryClient(RestClient restClient, ObjectMapper objectMapper, String businessToken) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.jsonReader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.businessToken = businessToken;
    }

    BusinessToolResult getItem(String path, List<String> fields, Object... variables) {
        return get(path, body -> {
            JsonNode data = body.path("data");
            if (data.isMissingNode() || data.isNull()) {
                return failure("NOT_FOUND", "未找到对应记录。");
            }
            ObjectNode item = selectFields(data, fields);
            return item == null ? invalidResponse() : success(item, null);
        }, variables);
    }

    BusinessToolResult getList(String path, List<String> fields, Object... variables) {
        return get(path, body -> readList(body, fields, null, 0), variables);
    }

    BusinessToolResult getPage(String path, List<String> fields, int current, int pageSize, Object... variables) {
        return get(path, body -> readList(body, fields, current, pageSize), variables);
    }

    //对返回的列表进行加工
    private BusinessToolResult readList(JsonNode body, List<String> fields, Integer current, int pageSize) {
        JsonNode data = body.path("data");
        if (!data.isArray()) {
            return invalidResponse();
        }

        ArrayNode items = objectMapper.createArrayNode();
        for (JsonNode row : data) {
            ObjectNode item = selectFields(row, fields);
            if (item == null) {
                return invalidResponse();
            }
            items.add(item);
        }

        JsonNode count = body.path("total");
        Long total = count.isIntegralNumber() && count.canConvertToLong() && count.longValue() >= 0
                ? count.longValue() : null;
        var page = current == null ? null : new BusinessToolResult.Page(current, pageSize, items.size(), total);
        return success(items, page);
    }

    //对readList返回的单条JSON进行加工
    //fields是应该返回的字段
    private ObjectNode selectFields(JsonNode row, List<String> fields) {
        JsonNode id = row.path("id");
        if (!row.isObject() || !id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() < 1) {
            return null;
        }
        ObjectNode selected = objectMapper.createObjectNode();
        for (String field : fields) {
            JsonNode value = row.path(field);
            if (value.isNumber() || (value.isTextual() && (businessToken == null || !value.textValue().contains(businessToken)))) {
                selected.set(field, value);
            }
        }
        return selected;
    }

    //发送并处理HTTP请求
    private BusinessToolResult get(String path, Function<JsonNode, BusinessToolResult> readData, Object... variables) {
        //readData就是结果的处理逻辑
        for (int attempt = 0; ; attempt++) {
            if (requests.getAndIncrement() >= MAX_REQUESTS_PER_TURN) {
                return failure("CALL_LIMIT", "本轮业务查询次数已达上限。");
            }
            try {
                return restClient.get().uri(path, variables).accept(MediaType.APPLICATION_JSON)
                        .headers(headers -> {
                            if (businessToken != null) {
                                headers.set(HttpHeaders.AUTHORIZATION, businessToken);
                            }
                        })
                        //这里开始发送请求
                        .exchange((request, response) -> {
                            if (!response.getStatusCode().is2xxSuccessful()) {
                                return httpError(response.getStatusCode().value());
                            }
                            JsonNode body;
                            try {
                                body = jsonReader.readTree(response.getBody());
                            } catch (JsonProcessingException e) {
                                return invalidResponse();
                            }
                            if (body == null || !body.path("success").isBoolean()) {
                                return invalidResponse();
                            }
                            return body.path("success").booleanValue() ? readData.apply(body) : businessError(body);
                        });
            } catch (ResourceAccessException e) {
                if (attempt == 0 && (hasCause(e, ConnectException.class) || hasCause(e, HttpConnectTimeoutException.class))) {
                    continue;
                }
                if (hasCause(e, HttpTimeoutException.class) || hasCause(e, SocketTimeoutException.class)) {
                    return failure("TIMEOUT", "业务服务查询超时。");
                }
                return failure("UPSTREAM_UNAVAILABLE", "暂时无法连接或读取业务服务。");
            }
        }
    }

    private static BusinessToolResult businessError(JsonNode body) {
        return switch (body.path("errorMsg").asText()) {
            case "店铺不存在！", "店铺类型不存在" -> failure("NOT_FOUND", "未找到对应记录。");
            default -> failure("BUSINESS_ERROR", "业务服务未能完成查询。");
        };
    }

    private static BusinessToolResult httpError(int status) {
        return switch (status) {
            case 401, 403 -> failure("AUTH_FAILED", "业务服务拒绝访问，请检查登录状态或权限。");
            case 404 -> failure("NOT_FOUND", "未找到对应记录。");
            case 408, 504 -> failure("TIMEOUT", "业务服务查询超时。");
            case 429 -> failure("UPSTREAM_BUSY", "业务服务请求过于频繁，请稍后再试。");
            default -> failure("UPSTREAM_HTTP_ERROR", "业务服务暂时无法完成查询（HTTP " + status + "）。");
        };
    }

    private static BusinessToolResult invalidResponse() {
        return failure("INVALID_RESPONSE", "业务服务返回了无法解析的查询结果。");
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }
}
