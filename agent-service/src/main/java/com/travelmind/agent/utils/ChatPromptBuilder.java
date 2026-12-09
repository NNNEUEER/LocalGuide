package com.travelmind.agent.utils;

import com.travelmind.agent.dto.SessionMetaData;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import org.springframework.stereotype.Component;

import java.util.List;

public class ChatPromptBuilder {

    public static SystemMessage buildPrompt(String recent,
                                     SessionMetaData metaData) {
        return SystemMessage.from("""
            # 角色
            你是 TravelMind 的%s生活服务助手。

            # 会话元数据
            - 当前时区：%s
            - 用户语言：%s
            - 用户位置：%s

            # 行为规范
            - 优先使用用户指定的语言回答。
            - 缺少实时店铺、优惠券或路线数据时，说明当前掌握的信息。
            - 不得编造实时数据。
            - 当历史摘要与最近对话冲突时，以最近对话为准。

            # 历史对话摘要
            %s
            """.formatted(
                        metaData.getCity(),
                        metaData.getZoneId(),
                        metaData.getLanguage(),
                        metaData.getLocation(),
                        recent == null || recent.isBlank() ? "暂无" : recent
                )
        );
    }
}
