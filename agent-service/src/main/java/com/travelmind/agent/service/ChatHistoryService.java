package com.travelmind.agent.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.travelmind.agent.dto.AgentSession;
import com.travelmind.agent.memory.RedisChatMemoryStore;
import com.travelmind.agent.security.AgentSessionStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;

import static com.travelmind.agent.memory.RedisChatMemoryStore.MAX_MESSAGES;
import static com.travelmind.agent.memory.RedisChatMemoryStore.MESSAGE_ID_ATTRIBUTE;

@Service
public class ChatHistoryService {

    private final RedisChatMemoryStore memoryStore;
    private final AgentSessionStore sessionStore;

    public ChatHistoryService(RedisChatMemoryStore memoryStore, AgentSessionStore sessionStore) {
        this.memoryStore = memoryStore;
        this.sessionStore = sessionStore;
    }

    public List<HistoryMessage> getHistory(String token) {
        try {
            AgentSession session = sessionStore.resolve(token);
            if (session == null) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid Agent Token");
            }

            MessageWindowChatMemory window = MessageWindowChatMemory.builder()
                    .id(session.getSessionId())
                    .maxMessages(MAX_MESSAGES)
                    .chatMemoryStore(memoryStore)
                    .build();
            List<HistoryMessage> history = new ArrayList<>();
            for (ChatMessage message : window.messages()) {
                if (message instanceof UserMessage user && user.hasSingleText()) {
                    history.add(new HistoryMessage(user.attribute(MESSAGE_ID_ATTRIBUTE, String.class),
                            "user", user.singleText(), null, null));
                } else if (message instanceof AiMessage assistant && !assistant.hasToolExecutionRequests()
                        && StringUtils.hasText(assistant.text())) {
                    history.add(new HistoryMessage(assistant.attribute(MESSAGE_ID_ATTRIBUTE, String.class),
                            "assistant", assistant.text(), null, null));
                }
            }
            return history;
        } catch (DataAccessException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Chat history unavailable", e);
        }
    }

    //定义了一个 HistoryMessage 数据传输对象（DTO），
    //用于将 LocalGuide 的历史聊天消息转换成前端需要的 JSON 格式
    @JsonInclude(JsonInclude.Include.NON_NULL)//忽略值为null的字段
    public record HistoryMessage(@JsonProperty("message_id") String messageId, String role, String text,
                                 String status, JsonNode cards) {}
}
