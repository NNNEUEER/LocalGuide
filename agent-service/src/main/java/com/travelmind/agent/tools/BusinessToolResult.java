package com.travelmind.agent.tools;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record BusinessToolResult(boolean success, JsonNode data, Page page, Error error) {

    static BusinessToolResult success(JsonNode data, Page page) {
        return new BusinessToolResult(true, data, page, null);
    }

    static BusinessToolResult failure(String code, String message) {
        return new BusinessToolResult(false, null, null, new Error(code, message));
    }

    //这一次查询的分页说明
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Page(int current, int pageSize, int returned, Long total) {}

    public record Error(String code, String message) {}
}
