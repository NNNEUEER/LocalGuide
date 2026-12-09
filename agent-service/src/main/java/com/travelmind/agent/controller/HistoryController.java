package com.travelmind.agent.controller;

import com.travelmind.agent.service.ChatHistoryService;
import com.travelmind.agent.service.ChatHistoryService.HistoryMessage;
import jakarta.annotation.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
public class HistoryController {

    @Resource
    private ChatHistoryService chatHistoryService;

    @GetMapping("/history")
    public ResponseEntity<Map<String, List<HistoryMessage>>> getHistory(
            @RequestHeader(value = "X-Agent-Token", required = false) String token) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())//禁止缓存
                .body(Map.of("messages", chatHistoryService.getHistory(token)));//写请求体
    }
}
