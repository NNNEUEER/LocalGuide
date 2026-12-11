package com.travelmind.agent.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.travelmind.agent.controller.TurnController;
import com.travelmind.agent.dto.AgentSession;
import com.travelmind.agent.memory.RedisChatMemoryStore;
import com.travelmind.agent.memory.SessionMetaDataStore;
import com.travelmind.agent.security.TurnDeduplicator;
import com.travelmind.agent.security.TurnLock;
import com.travelmind.agent.service.RecentSummaryService;
import com.travelmind.agent.tools.BusinessToolsFactory;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AmapMcpIntegrationTest {

    private static final String FAKE_KEY = "test+map&key";
    private static final String[] MAP_TOOLS = {
            "maps_geo", "maps_regeocode", "maps_direction_walking", "maps_direction_transit_integrated"
    };

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<JsonNode> remoteCalls = new CopyOnWriteArrayList<>();
    private final AtomicInteger unexpectedCredential = new AtomicInteger();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", this::handleMcp);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void executesMapQueriesAndEnforcesTheTurnLimit() throws Exception {
        try (var context = startContext(FAKE_KEY)) {
            var factory = context.getBean(BusinessToolsFactory.class);
            var tools = factory.executorsForTurn("business-user-token");
            assertThat(tools.specifications()).extracting(ToolSpecification::name)
                    .contains("geocode", "reverseGeocode", "planRoute").hasSize(8);
            assertThat(remoteCalls).isEmpty();

            assertThat(invoke(tools, "planRoute", """
                    {"origin":"999,41.8","destination":"123.4,41.8","mode":"walking"}
                    """).at("/error/code").asText()).isEqualTo("INVALID_ARGUMENT");
            var geocode = invoke(tools, "geocode", "{\"address\":\"沈阳故宫\"}");
            assertThat(geocode.at("/data/0/location").asText()).isEqualTo("123.454343,41.797344");
            var area = invoke(tools, "reverseGeocode", "{\"lng\":123.454343,\"lat\":41.797344}");
            assertThat(area.at("/data/district").asText()).isEqualTo("沈河区");
            String endpoints = "\"origin\":\"123.44, 41.79\",\"destination\":\"123.45,41.80\"";
            var walking = invoke(tools, "planRoute", "{" + endpoints + ",\"mode\":\"walking\"}");
            assertThat(walking.at("/data/routes/0/durationSeconds").longValue()).isEqualTo(1571);
            var transit = invoke(tools, "planRoute", "{" + endpoints + ",\"mode\":\"transit\"}");
            var options = transit.at("/data/routes/0/segments/0/lineOptions");
            assertThat(options.size()).isEqualTo(2);
            assertThat(options.get(0).path("departureStop").asText()).isEqualTo("奉天街北热闹路");

            assertThat(remoteCalls).extracting(call -> call.path("name").asText()).containsExactly(MAP_TOOLS);
            assertThat(remoteCalls.getFirst().at("/arguments/city").asText()).isEqualTo("沈阳");
            assertThat(remoteCalls.getLast().at("/arguments/cityd").asText()).isEqualTo("沈阳");
            assertThat(remoteCalls.getLast().at("/arguments/origin").asText()).isEqualTo("123.44,41.79");
            for (int i = MAP_TOOLS.length; i < 15; i++) {
                assertThat(invoke(tools, "geocode", "{\"address\":\"沈阳故宫\"}")
                        .path("success").asBoolean()).isTrue();
            }
            assertThat(invoke(tools, "geocode", "{\"address\":\"沈阳故宫\"}").at("/error/code").asText())
                    .isEqualTo("MAP_CALL_LIMIT");
            assertThat(remoteCalls).hasSize(15);
            assertThat(unexpectedCredential.get()).isZero();
            assertThat(invoke(factory.executorsForTurn(null), "geocode", "{\"address\":\"沈阳故宫\"}")
                    .path("success").asBoolean()).isTrue();
        }
    }

    @Test
    void returnsStructuredErrorsForNoRouteAndRemoteFailure() throws Exception {
        try (var context = startContext(FAKE_KEY)) {
            var tools = context.getBean(BusinessToolsFactory.class).executorsForTurn(null);
            assertThat(invoke(tools, "planRoute", """
                    {"origin":"0,0","destination":"123.45,41.8","mode":"walking"}
                    """).at("/error/code").asText()).isEqualTo("NOT_FOUND");
            var failed = invoke(tools, "geocode", "{\"address\":\"remote-error\"}");
            assertThat(failed.at("/error/code").asText()).isEqualTo("MAP_UNAVAILABLE");
        }
    }

    @Test
    void turnsReturnsMcpResultToTheModelAndStreamsTheFinalAnswer() throws Exception {
        try (var context = startContext(FAKE_KEY)) {
            var factory = context.getBean(BusinessToolsFactory.class);
            var model = mock(StreamingChatModel.class);
            var rounds = new AtomicInteger();
            String timestampPattern = "\\{\\d{4}-\\d{1,2}-\\d{1,2} \\d{2}：\\d{2}：\\d{2}\\}：";
            doAnswer(invocation -> {
                ChatRequest chat = invocation.getArgument(0);
                StreamingChatResponseHandler handler = invocation.getArgument(1);
                try {
                    if (rounds.incrementAndGet() == 1) {
                        assertThat(chat.toolSpecifications()).extracting(ToolSpecification::name).contains("geocode");
                        assertThat(((UserMessage) chat.messages().getLast()).singleText())
                                .matches(timestampPattern + "请查沈阳故宫的坐标");
                        var call = ToolExecutionRequest.builder().id("map-call-1")
                                .name("geocode").arguments("{\"address\":\"沈阳故宫\"}").build();
                        var unknownCall = ToolExecutionRequest.builder().id("map-call-2")
                                .name("unknown_tool").arguments("invalid JSON").build();
                        handler.onCompleteResponse(ChatResponse.builder()
                                .aiMessage(AiMessage.from(call, unknownCall)).build());
                    } else {
                        assertThat(chat.messages().get(chat.messages().size() - 2)).isInstanceOfSatisfying(
                                ToolExecutionResultMessage.class, message -> {
                                    assertThat(message.id()).isEqualTo("map-call-1");
                                    assertThat(message.text()).contains("123.454343,41.797344").doesNotContain(FAKE_KEY);
                                });
                        assertThat(chat.messages().getLast()).isInstanceOfSatisfying(
                                ToolExecutionResultMessage.class, message -> {
                                    assertThat(message.id()).isEqualTo("map-call-2");
                                    assertThat(message.text()).contains("UNKNOWN_TOOL");
                                });
                        handler.onPartialResponse("沈阳故宫的坐标");
                        handler.onPartialResponse("已查到。");
                        handler.onCompleteResponse(ChatResponse.builder()
                                .aiMessage(AiMessage.from("沈阳故宫的坐标已查到。")).build());
                    }
                } catch (AssertionError e) {
                    handler.onError(e);
                }
                return null;
            }).when(model).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));

            StringRedisTemplate redis = mock(StringRedisTemplate.class);
            @SuppressWarnings("unchecked")
            ValueOperations<String, String> values = mock(ValueOperations.class);
            when(redis.opsForValue()).thenReturn(values);
            var locks = mock(TurnLock.class);
            when(locks.tryAcquire("test-session")).thenReturn("owner");
            var memory = mock(RedisChatMemoryStore.class);
            when(memory.getMessages("test-session")).thenReturn(List.of());
            var controller = new TurnController(locks, mock(TurnDeduplicator.class), memory,
                    mock(SessionMetaDataStore.class), mock(RecentSummaryService.class), redis, model, factory, mapper);
            var mvc = MockMvcBuilders.standaloneSetup(controller).build();

            var turn = mvc.perform(post("/turns").requestAttr("session",
                            new AgentSession("test-session", 1L, "test", 0L))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"client_message_id":"client-1","input":{"text":"请查沈阳故宫的坐标"}}
                                    """))
                    .andExpect(request().asyncStarted()).andReturn();
            turn.getAsyncResult(10_000);
            var response = mvc.perform(asyncDispatch(turn)).andExpect(status().isOk()).andReturn().getResponse();
            String body = response.getContentAsString(StandardCharsets.UTF_8);
            assertThat(body).doesNotContain(FAKE_KEY);
            String[] events = body.strip().split("\\R\\R");
            assertThat(Arrays.stream(events).map(event -> event.lines().findFirst().orElseThrow()).toList())
                    .containsExactly("event:progress", "event:ai_message", "event:tool_result", "event:tool_result",
                            "event:text_delta", "event:text_delta", "event:ai_message", "event:done");

            JsonNode toolRequest = readSseData(events[1]);
            assertThat(toolRequest.path("final").asBoolean()).isFalse();
            assertThat(toolRequest.path("text").asText()).isEmpty();
            assertThat(toolRequest.at("/tool_calls/0/name").asText()).isEqualTo("geocode");
            assertThat(toolRequest.at("/tool_calls/0/arguments/address").asText()).isEqualTo("沈阳故宫");
            assertThat(toolRequest.at("/tool_calls/1/arguments").asText()).isEqualTo("invalid JSON");

            JsonNode success = readSseData(events[2]);
            assertThat(success.path("call_id")).isEqualTo(toolRequest.at("/tool_calls/0/call_id"));
            assertThat(success.path("result").isObject()).isTrue();
            assertThat(success.path("result").toString()).contains("123.454343,41.797344");
            JsonNode failure = readSseData(events[3]);
            assertThat(failure.path("call_id")).isEqualTo(toolRequest.at("/tool_calls/1/call_id"));
            assertThat(failure.at("/result/error/code").asText()).isEqualTo("UNKNOWN_TOOL");

            JsonNode finalMessage = readSseData(events[6]);
            assertThat(finalMessage.path("final").asBoolean()).isTrue();
            assertThat(finalMessage.path("tool_calls")).isEmpty();
            assertThat(finalMessage.path("text").asText()).isEqualTo("沈阳故宫的坐标已查到。");
            assertThat(readSseData(events[4]).path("delta").asText()).isEqualTo("沈阳故宫的坐标");
            assertThat(readSseData(events[5]).path("delta").asText()).isEqualTo("已查到。");
            assertThat(readSseData(events[4]).path("message_id")).isEqualTo(finalMessage.path("message_id"));
            assertThat(readSseData(events[7]).path("assistant_message_id")).isEqualTo(finalMessage.path("message_id"));
            assertThat(rounds.get()).isEqualTo(2);
            assertThat(remoteCalls).hasSize(1);
            ArgumentCaptor<List<ChatMessage>> savedMessages = ArgumentCaptor.captor();
            verify(memory).updateMessages(eq("test-session"), savedMessages.capture());
            assertThat(savedMessages.getValue()).hasSize(2);
            assertThat(((UserMessage) savedMessages.getValue().getFirst()).singleText())
                    .matches(timestampPattern + "请查沈阳故宫的坐标");
            assertThat(((AiMessage) savedMessages.getValue().getLast()).text())
                    .matches(timestampPattern + "沈阳故宫的坐标已查到。");
            verify(locks).release("test-session", "owner");
        }
    }

    @Test
    void keepsTheFiveBusinessToolsWhenAmapIsDisabled() {
        try (var context = startContext(" ")) {
            var tools = context.getBean(BusinessToolsFactory.class).executorsForTurn(null);
            assertThat(tools.executors()).hasSize(5).doesNotContainKey("geocode");
            assertThat(remoteCalls).isEmpty();
        }
    }

    private ConfigurableApplicationContext startContext(String key) {
        return new SpringApplicationBuilder(AmapMcpConfig.class, BusinessToolsFactory.class, Fixtures.class)
                .web(WebApplicationType.NONE).logStartupInfo(false)
                .run("--AMAP_MAPS_API_KEY=" + key, "--spring.main.banner-mode=off",
                        "--agent.amap.mcp-url=http://127.0.0.1:" + server.getAddress().getPort() + "/mcp");
    }

    private JsonNode readSseData(String event) throws IOException {
        String dataLine = event.lines().skip(1).findFirst().orElseThrow();
        assertThat(dataLine).startsWith("data:");
        return mapper.readTree(dataLine.substring("data:".length()));
    }

    private JsonNode invoke(BusinessToolsFactory.TurnTools tools, String name, String args) throws IOException {
        var request = ToolExecutionRequest.builder().id("test-call").name(name).arguments(args).build();
        var result = tools.executors().get(name).executeWithContext(request,
                InvocationContext.builder().chatMemoryId("test-session").build());
        assertThat(result.isError()).isFalse();
        assertThat(result.resultText()).doesNotContain(FAKE_KEY, "business-user-token");
        return mapper.readTree(result.resultText());
    }

    private void handleMcp(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"key=test%2Bmap%26key".equals(exchange.getRequestURI().getRawQuery())
                    || exchange.getRequestHeaders().containsKey("Authorization")) {
                unexpectedCredential.incrementAndGet();
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            JsonNode message = mapper.readTree(exchange.getRequestBody());
            JsonNode id = message.path("id");
            if (id.isMissingNode()) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            ObjectNode response = mapper.createObjectNode().put("jsonrpc", "2.0");
            response.set("id", id);
            switch (message.path("method").asText()) {
                case "initialize" -> setInitResult(message, response);
                case "tools/list" -> {
                    var definitions = response.putObject("result").putArray("tools");
                    for (String tool : MAP_TOOLS) {
                        definitions.addObject().put("name", tool)
                                .putObject("inputSchema").put("type", "object").putObject("properties");
                    }
                }
                case "tools/call" -> {
                    JsonNode call = message.path("params");
                    remoteCalls.add(call);
                    boolean failed = "remote-error".equals(call.at("/arguments/address").asText());
                    response.putObject("result").put("isError", failed)
                            .putArray("content").addObject().put("type", "text")
                            .put("text", failed ? FAKE_KEY : responseFor(call));
                }
                default -> response.putObject("error").put("code", -32601).put("message", "Method not found");
            }
            byte[] bytes = mapper.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static void setInitResult(JsonNode request, ObjectNode response) {
        var result = response.putObject("result")
                .put("protocolVersion", request.at("/params/protocolVersion").asText());
        result.putObject("capabilities").putObject("tools");
        result.putObject("serverInfo").put("name", "amap-fixture").put("version", "1");
    }

    private static String responseFor(JsonNode call) {
        return switch (call.path("name").asText()) {
            case "maps_geo" -> """
                    {"results":[{"city":"沈阳市","district":"沈河区","location":"123.454343,41.797344"}]}
                    """;
            case "maps_regeocode" -> """
                    {"country":"中国","province":"辽宁省","city":"沈阳市","district":"沈河区"}
                    """;
            case "maps_direction_walking" -> "0,0".equals(call.at("/arguments/origin").asText())
                    ? "{\"route\":{\"paths\":[]}}" : """
                    {"route":{"paths":[{"distance":1964,"duration":1571,"steps":[{"instruction":"沿盛京路步行"}]}]}}
                    """;
            case "maps_direction_transit_integrated" -> """
                    {"transits":[{"duration":"1782","walking_distance":"1372","segments":[{"bus":{"buslines":[
                      {"name":"126路","departure_stop":{"name":"奉天街北热闹路"},"arrival_stop":{"name":"万寿寺街大西路"}},
                      {"name":"293路","departure_stop":{"name":"奉天街北热闹路"},"arrival_stop":{"name":"万寿寺街大西路"}}
                    ]}}]}]}
                    """;
            default -> "{}";
        };
    }

    @Configuration(proxyBeanMethods = false)
    static class Fixtures {

        @Bean
        RestClient businessRestClient() {
            return RestClient.create();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }
}
