package com.travelmind.agent.controller;

import cn.hutool.core.bean.BeanUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.travelmind.agent.dto.AgentSession;
import com.travelmind.agent.dto.SessionMetaData;
import com.travelmind.agent.service.RecentSummaryService;
import com.travelmind.agent.memory.RedisChatMemoryStore;
import com.travelmind.agent.memory.SessionMetaDataStore;
import com.travelmind.agent.security.TurnDeduplicator;
import com.travelmind.agent.security.TurnLock;
import com.travelmind.agent.tools.BusinessToolsFactory;
import com.travelmind.agent.utils.ChatPromptBuilder;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.*;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.tool.ToolExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static com.travelmind.agent.memory.RedisChatMemoryStore.MAX_MESSAGES;
import static com.travelmind.agent.memory.RedisChatMemoryStore.MESSAGE_ID_ATTRIBUTE;
import static com.travelmind.agent.utils.RedisConstants.AGENT_MEMORY_KEY;
import static com.travelmind.agent.utils.RedisConstants.AGENT_SUMMARY_KEY;

@Slf4j
@RestController
public class TurnController {

    private static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter MESSAGE_TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("uuuu-M-d HH：mm：ss");

    private final TurnLock turnLock;
    private final TurnDeduplicator turnDeduplicator;
    private final RedisChatMemoryStore redisChatMemoryStore;
    private final SessionMetaDataStore sessionMetaDataStore;
    private final RecentSummaryService recentSummaryService;
    private final StreamingChatModel streamingChatModel;
    private final StringRedisTemplate stringRedisTemplate;
    private final BusinessToolsFactory businessToolsFactory;
    private final ObjectReader toolJsonReader;

    public TurnController(TurnLock turnLock,
                          TurnDeduplicator turnDeduplicator,
                          RedisChatMemoryStore redisChatMemoryStore,
                          SessionMetaDataStore sessionMetaDataStore,
                          RecentSummaryService recentSummaryService,
                          StringRedisTemplate stringRedisTemplate,
                          StreamingChatModel streamingChatModel,
                          BusinessToolsFactory businessToolsFactory,
                          ObjectMapper objectMapper) {
        this.turnLock = turnLock;
        this.turnDeduplicator = turnDeduplicator;
        this.redisChatMemoryStore = redisChatMemoryStore;
        this.sessionMetaDataStore = sessionMetaDataStore;
        this.recentSummaryService = recentSummaryService;
        this.stringRedisTemplate = stringRedisTemplate;
        this.streamingChatModel = streamingChatModel;
        this.businessToolsFactory = businessToolsFactory;
        this.toolJsonReader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }


    @PostMapping(value = "/turns", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter turn(@RequestBody JsonNode request,
                           @RequestAttribute("session") AgentSession session) {
        JsonNode text = request.path("input").path("text");
        String inputText = text.asText();
        if (!text.isTextual() || inputText.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "input.text is required");
        }
        String clientMessageId = request.path("client_message_id").textValue();
        if (clientMessageId == null || clientMessageId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "client_message_id is required");
        }

        //初始化SSE对象
        SseEmitter emitter = new SseEmitter(110_000L);
        CountDownLatch streamClosed = new CountDownLatch(1);//监听器
        emitter.onCompletion(streamClosed::countDown);//完成，超时，报错——>0
        emitter.onTimeout(streamClosed::countDown);
        emitter.onError(error -> streamClosed.countDown());

        String sessionId = session.getSessionId();
        Long userId = session.getUserId();
        String owner;
        try {
            //获取单论会话分布式锁，防止在本轮大模型未调用完发请求
            owner = turnLock.tryAcquire(sessionId);
        } catch (DataAccessException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Turn lock unavailable", e);
        }
        if (owner == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "有其他对话正在进行");
        }

        try {
            //获取message锁，使得消息全局唯一
            turnDeduplicator.tryRegister(sessionId, clientMessageId);
            //启动虚拟线程，开始发送消息
            Thread.startVirtualThread(() ->
                    streamEcho(emitter, streamClosed, sessionId, userId, owner, clientMessageId, inputText));
        } catch (RuntimeException | Error e) {
            //释放单轮会话锁
            releaseTurn(sessionId, owner);
            if (e instanceof DataAccessException) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Turn deduplication unavailable", e);
            }
            throw e;
        }
        return emitter;
    }

    private void streamEcho(SseEmitter emitter, CountDownLatch streamClosed, String sessionId, Long userId,
                            String owner, String clientMessageId, String inputText) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(100);

        try {
            try {
                if (streamClosed.getCount() == 0) {
                    return;
                }

                String messageId = UUID.randomUUID().toString();
                emitter.send(SseEmitter.event()
                        .name("progress")
                        .data(Map.of("phase", "accepted"), MediaType.APPLICATION_JSON));

                //获取或更新metadata，获取时区
                SessionMetaData metadata = loadAndRefreshSessionMetadata(sessionId, userId);
                ZonedDateTime now = ZonedDateTime.now(resolveSessionZone(metadata.getZoneId(), sessionId));

                String memoryKey = AGENT_MEMORY_KEY +sessionId;
                String recentKey = AGENT_SUMMARY_KEY +sessionId;
                String msgs = stringRedisTemplate.opsForValue().get(memoryKey);
                String recent = stringRedisTemplate.opsForValue().get(recentKey);
                List<ChatMessage> messages = msgs == null || msgs.isBlank()
                        ? new ArrayList<>()
                        : new ArrayList<>(
                        ChatMessageDeserializer.messagesFromJson(msgs)
                );
                SystemMessage systemMessage = ChatPromptBuilder.buildPrompt(recent,metadata);
                messages.addFirst(systemMessage);
                String timestampedInput = withTimestamp(now, inputText);
                messages.add(UserMessage.from(timestampedInput));
                log.info("{}用户输入：{}", logTimestamp(now), inputText);

                //构造请求，包括工具和消息列表
                var turnTools = businessToolsFactory.executorsForTurn(null);
                ChatRequest request = ChatRequest.builder()
                        .messages(messages)
                        .toolSpecifications(turnTools.specifications())
                        .build();

                Consumer<SseMessage<?>> sendEvent = message -> {
                    if (streamClosed.getCount() == 0) {
                        throw new CancellationException("SSE stream closed");
                    }

                    try {
                        emitter.send(SseEmitter.event()
                                .name(message.category())
                                .data(message.data(), MediaType.APPLICATION_JSON));
                    } catch (IOException e) {
                        streamClosed.countDown();
                        throw new UncheckedIOException(e);
                    }
                };

                String outputText = runLoop(
                        request, deadlineNanos, turnTools, messageId, sessionId, now.getZone(), sendEvent, streamClosed);

                if (streamClosed.getCount() == 0) {
                    return;
                }

            //更新滑动窗口并返回被淘汰的信息
            String timestampedOutput = withTimestamp(ZonedDateTime.now(now.getZone()), outputText);
            List<ChatMessage> evicted = updateSlidingWindow(sessionId, clientMessageId, messageId,
                    timestampedInput, timestampedOutput);
            if (!evicted.isEmpty()) {
                log.debug("滑动窗口淘汰 {} 条消息，sessionId={}", evicted.size(), sessionId);
                recentSummaryService.update(userId, sessionId, evicted);
            }

            emitter.send(SseEmitter.event()
                    .name("done")
                    .data(Map.of(
                            "status", "completed",
                            "assistant_message_id", messageId
                    ), MediaType.APPLICATION_JSON));

            } catch (ExecutionException | TimeoutException e) {
                throw new RuntimeException(e);
            } finally {
                // 回调通知执行线程停止，单轮锁在执行收尾时释放。
                releaseTurn(sessionId, owner);
            }
            emitter.complete();
        } catch (IOException ignored) {
            // 响应写入失败时，由 Servlet 容器和 Spring MVC 收尾。
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.completeWithError(e);
        } catch (RuntimeException e) {
            emitter.completeWithError(e);
        }
    }

    private static String withTimestamp(ZonedDateTime time, String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        return "{" + MESSAGE_TIMESTAMP_FORMAT.format(time) + "}：" + text;
    }

    //日志时间的标准化
    private static String logTimestamp(ZonedDateTime time) {
        return "{" + MESSAGE_TIMESTAMP_FORMAT.format(time) + "}";
    }

    //更新滑动窗口，返回被淘汰的消息
    private List<ChatMessage> updateSlidingWindow(String sessionId, String clientMessageId,
                                                  String assistantMessageId, String inputText,
                                                  String aiResponse) {
        List<ChatMessage> messages = new ArrayList<>(redisChatMemoryStore.getMessages(sessionId));
        UserMessage userMessage = UserMessage.from(inputText);
        userMessage.attributes().put(MESSAGE_ID_ATTRIBUTE, clientMessageId);
        messages.add(userMessage);
        messages.add(AiMessage.builder()
                .text(aiResponse)
                .attributes(Map.of(MESSAGE_ID_ATTRIBUTE, assistantMessageId))
                .build());

        MessageWindowChatMemory window = MessageWindowChatMemory.withMaxMessages(MAX_MESSAGES);
        window.set(messages);
        List<ChatMessage> retained = window.messages();
        List<ChatMessage> evicted = findEvictedMessages(messages, retained);
        redisChatMemoryStore.updateMessages(sessionId, retained);
        return evicted;
    }

    //获取被淘汰的信息
    private static List<ChatMessage> findEvictedMessages(List<ChatMessage> messages, List<ChatMessage> retained) {
        // 裁剪保留原消息对象。从末尾匹配，让重复出现的对象优先匹配最近那次。
        var retainedIterator = retained.reversed().iterator();
        //反向处理是防止同一个消息对象重复出现
        ChatMessage nextRetained = retainedIterator.hasNext() ? retainedIterator.next() : null;
        List<ChatMessage> evicted = new ArrayList<>();
        for (ChatMessage message : messages.reversed()) {
            if (message == nextRetained) {
                nextRetained = retainedIterator.hasNext() ? retainedIterator.next() : null;
            } else if (!(message instanceof SystemMessage)) {
                evicted.add(message);
            }
        }
        return List.copyOf(evicted.reversed());
    }

    //加载并续期会话Metadata
    private SessionMetaData loadAndRefreshSessionMetadata(String sessionId, Long userId) {
        SessionMetaData metadata = new SessionMetaData("shenyang", "zh_CN", "unknown", DEFAULT_ZONE.getId());
        try {
            SessionMetaData stored = sessionMetaDataStore.load(sessionId);
            if (!BeanUtil.isEmpty(stored)) {
                metadata = stored;
            }
            sessionMetaDataStore.saveForRecentSession(userId, sessionId, metadata);
        } catch (DataAccessException e) {
            log.warn("本轮会话元数据读写失败，sessionId={}", sessionId, e);
        }
        return metadata;
    }

    //保存会话时区
    private ZoneId resolveSessionZone(String zoneId, String sessionId) {
        if (zoneId == null || zoneId.isBlank()) {
            return DEFAULT_ZONE;
        }
        try {
            return ZoneId.of(zoneId);
        } catch (DateTimeException e) {
            log.warn("会话时区无效，sessionId={}", sessionId);
            return DEFAULT_ZONE;
        }
    }

    //释放单轮会话锁
    private void releaseTurn(String sessionId, String owner) {
        try {
            turnLock.release(sessionId, owner);
        } catch (DataAccessException e) {
            log.warn("Turn lock release failed. Redis TTL will expire the lock.", e);
        }
    }

    //发送模型调用
    private ChatResponse requestModel(ChatRequest request, long deadlineNanos,
                                      Consumer<String> onDelta)
            throws InterruptedException, ExecutionException, TimeoutException {
        if (deadlineNanos - System.nanoTime() <= 0) {
            throw new TimeoutException("本轮对话超时");
        }

        CompletableFuture<ChatResponse> future = new CompletableFuture<>();

        streamingChatModel.chat(request, new StreamingChatResponseHandler() {
            @Override
            public void onCompleteResponse(ChatResponse response) {
                future.complete(response);
            }

            @Override
            public void onError(Throwable error) {
                future.completeExceptionally(error);
            }

            @Override
            public void onPartialResponse(String delta){
                if (future.isDone() || delta == null || delta.isEmpty()) {
                    return;
                }

                try {
                    onDelta.accept(delta);
                } catch (RuntimeException e) {
                    future.completeExceptionally(e);
                }
            }
        });

        try {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                throw new TimeoutException("本轮对话超时");
            }
            return future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException | InterruptedException e) {
            future.completeExceptionally(e);
            throw e;
        }
    }

    //执行工具请求
    private ToolExecutionResultMessage executeTool(
            ToolExecutionRequest call,
            Map<String, ToolExecutor> executors,
            String sessionId) {

        ToolExecutor executor = executors.get(call.name());
        if (executor == null) {
            return ToolExecutionResultMessage.from(call,
                    "{\"success\":false,\"error\":{\"code\":\"UNKNOWN_TOOL\"}}");
        }

        try {
            var context = InvocationContext.builder()
                    .chatMemoryId(sessionId)
                    .build();
            var result = executor.executeWithContext(call, context);

            String text = result.isError()
                    ? "{\"success\":false,\"error\":{\"code\":\"TOOL_EXECUTION_FAILED\"}}"
                    : result.resultText();

            return ToolExecutionResultMessage.from(call, text);
        } catch (ToolArgumentsException | IllegalArgumentException e) {
            return ToolExecutionResultMessage.from(call,
                    "{\"success\":false,\"error\":{\"code\":\"INVALID_ARGUMENT\"}}");
        } catch (RuntimeException e) {
            return ToolExecutionResultMessage.from(call,
                    "{\"success\":false,\"error\":{\"code\":\"TOOL_EXECUTION_FAILED\"}}");
        }
    }

    //Loop
    private String runLoop(ChatRequest request, long deadlineNanos,
                           BusinessToolsFactory.TurnTools turnTools,
                           String messageId,
                           String sessionId,
                           ZoneId sessionZone,
                           Consumer<SseMessage<?>> sendEvent,
                           CountDownLatch streamClosed) throws ExecutionException, InterruptedException, TimeoutException {
        int MAX_LOOP_TURNS=20;
        int current = 1;
        List<ChatMessage> messages = new ArrayList<>(request.messages());
        Consumer<String> onDelta = text -> sendEvent.accept(new SseMessage<>("text_delta", Map.of(
                "message_id", messageId, "delta", text)));

        while(true){
            if (streamClosed.getCount() == 0) {
                throw new CancellationException("SSE stream closed");
            }
            if(current>MAX_LOOP_TURNS){
                return "由于行动次数达到上限，强制退出";
            }

            //构建请求
            ChatRequest nextRequest = request.toBuilder().messages(messages).build();
            //获取AI回复
            AiMessage aiMessage = requestModel(nextRequest, deadlineNanos, onDelta).aiMessage();
            //AI回复的文本
            String responseText = aiMessage.text();
            String displayText = Objects.toString(responseText, "");
            //获得工具调用消息
            List<ToolExecutionRequest> requests = aiMessage.toolExecutionRequests();
            boolean finalMessage = requests.isEmpty();
            //把每个工具调用请求进行处理，并转化为列表
            var toolCalls = requests.stream()
                    .map(call -> Map.of(
                            "call_id", Objects.toString(call.id(), ""),
                            "name", Objects.toString(call.name(), ""),
                            "arguments", parseToolJson(Objects.toString(call.arguments(), "{}"))))
                    .toList();
            //SSE发送AiMessage
            sendEvent.accept(new SseMessage<>("ai_message", Map.of(
                    "message_id", messageId, "step", current, "final", finalMessage,
                    "text", displayText, "tool_calls", toolCalls)));
            log.info("{}LLM回复：{}", logTimestamp(ZonedDateTime.now(sessionZone)), displayText);

            if (finalMessage) {
                return responseText;
            }

            messages.add(aiMessage);
            //解析并进行工具调用
            for (ToolExecutionRequest call : requests) {
                if (streamClosed.getCount() == 0) {
                    throw new CancellationException("SSE stream closed");
                }
                if (deadlineNanos - System.nanoTime() <= 0) {
                    throw new TimeoutException("本轮对话超时");
                }
                //获取工具调用参数
                String arguments = Objects.toString(call.arguments(), "").strip();
                log.info("{}工具调用：{}，参数：[{}]", logTimestamp(ZonedDateTime.now(sessionZone)), call.name(),
                        "{}".equals(arguments) ? "" : arguments);
                ToolExecutionResultMessage result = executeTool(call, turnTools.executors(), sessionId);
                sendEvent.accept(new SseMessage<>("tool_result", Map.of(
                        "step", current, "call_id", Objects.toString(result.id(), ""),
                        "name", Objects.toString(result.toolName(), ""), "result", parseToolJson(result.text()))));
                messages.add(result);
            }
            current++;
        }
    }

    private Object parseToolJson(String text) {
        try {
            return toolJsonReader.readTree(text);
        } catch (JsonProcessingException e) {
            return text;
        }
    }

    //声明信息类
    public record SseMessage<T>(String category, T data) {}
}
