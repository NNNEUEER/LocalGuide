package com.travelmind.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.travelmind.agent.tools.AmapMcpClient.invalidResponse;
import static com.travelmind.agent.tools.BusinessToolResult.failure;
import static com.travelmind.agent.tools.BusinessToolResult.success;

public final class AmapTools {

    private static final String CITY = "沈阳";
    private static final int MAX_REQUESTS = 15;
    private static final int MAX_RESULTS = 5;
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private final AmapMcpClient client;
    private final AtomicInteger requests = new AtomicInteger();

    AmapTools(AmapMcpClient client) {
        this.client = client;
    }

    @Tool("把沈阳市内的地址或地标解析为高德 GCJ-02 坐标，最多返回三个候选。")
    public BusinessToolResult geocode(@P("用户提供的沈阳地址或地标名称") String address) {
        if (address == null || address.isBlank()) {
            return failure("INVALID_ARGUMENT", "请输入沈阳的地址或地标。");
        }
        return query("maps_geo", Map.of("address", address.strip(), "city", CITY), AmapTools::geocodes);
    }

    @Tool("根据已知的高德 GCJ-02 坐标查询省、市、区，用来确认起点所在城市。")
    public BusinessToolResult reverseGeocode(@P("高德 GCJ-02 经度") Double lng,
                                              @P("高德 GCJ-02 纬度") Double lat) {
        if (!validCoordinate(lng, 180) || !validCoordinate(lat, 90)) {
            return failure("INVALID_ARGUMENT", "请输入有效的高德经纬度。");
        }
        return query("maps_regeocode", Map.of("location", lng + "," + lat), body -> {
            JsonNode components = body.path("addressComponent");
            ObjectNode area = selectText(components.isObject() ? components : body,
                    "province", "city", "district", "adcode");
            return area.isEmpty() ? invalidResponse() : success(area, null);
        });
    }

    @Tool("规划沈阳市内的步行或公交路线。起终点必须使用已知的高德 GCJ-02 坐标。结果含耗时和路线摘要。")
    public BusinessToolResult planRoute(
            @P("起点坐标，格式为经度,纬度") String origin,
            @P("终点坐标，格式为经度,纬度") String destination,
            @P("出行方式，walking 表示步行，transit 表示公交或地铁") String mode) {
        String start = normalizePoint(origin);
        String end = normalizePoint(destination);
        if (start == null || end == null) {
            return failure("INVALID_ARGUMENT", "起终点坐标必须为经度,纬度。");
        }
        return switch (mode == null ? "" : mode.strip().toLowerCase(Locale.ROOT)) {
            case "walking" -> query("maps_direction_walking", Map.of("origin", start, "destination", end),
                    body -> routes(body.path("route").isObject() ? body.path("route") : body, false));
            case "transit" -> query("maps_direction_transit_integrated",
                    Map.of("origin", start, "destination", end, "city", CITY, "cityd", CITY),
                    body -> routes(body.path("route").isObject() ? body.path("route") : body, true));
            default -> failure("INVALID_ARGUMENT", "出行方式只支持 walking 和 transit。");
        };
    }

    private BusinessToolResult query(String tool, Map<String, String> args, Function<JsonNode, BusinessToolResult> read) {
        if (requests.getAndIncrement() >= MAX_REQUESTS) {
            return failure("MAP_CALL_LIMIT", "本轮高德地图查询次数已达上限。");
        }
        return client.query(tool, args, read);
    }

    private static BusinessToolResult geocodes(JsonNode body) {
        JsonNode rows = body.has("results") ? body.path("results") : body.path("geocodes");
        if (!rows.isArray()) {
            return invalidResponse();
        }
        ArrayNode matches = JSON.arrayNode();
        for (JsonNode row : rows) {
            ObjectNode match = selectText(row, "location", "city", "district", "adcode", "level");
            if (normalizePoint(match.path("location").textValue()) != null) {
                matches.add(match);
            }
            if (matches.size() >= MAX_RESULTS) {
                break;
            }
        }
        return matches.isEmpty() ? failure("NOT_FOUND", "高德未找到这个地址，请提供更具体的地点。")
                : success(matches, null);
    }

    private static BusinessToolResult routes(JsonNode body, boolean transit) {
        JsonNode options = body.path(transit ? "transits" : "paths");
        if (!options.isArray()) {
            return invalidResponse();
        }
        ArrayNode routes = JSON.arrayNode();
        for (JsonNode option : options) {
            if (!option.isObject()) {
                continue;
            }
            ObjectNode route = JSON.objectNode();
            copyMeasure(option, "duration", route, "durationSeconds");
            copyMeasure(option, "distance", route, "distanceMeters");
            if (transit) {
                copyMeasure(option, "walking_distance", route, "walkingMeters");
                route.set("segments", transitSegments(option));
            } else {
                route.set("instructions", walkingInstructions(option));
            }
            if (route.has("durationSeconds") || route.has("distanceMeters")) {
                routes.add(route);
            }
            if (routes.size() >= MAX_RESULTS) {
                break;
            }
        }
        if (routes.isEmpty()) {
            return options.isEmpty() ? failure("NOT_FOUND", "高德未找到对应的路线方案。") : invalidResponse();
        }
        ObjectNode result = JSON.objectNode().put("mode", transit ? "transit" : "walking");
        result.set("routes", routes);
        return success(result, null);
    }

    private static ArrayNode walkingInstructions(JsonNode option) {
        ArrayNode instructions = JSON.arrayNode();
        for (JsonNode step : option.path("steps")) {
            String instruction = step.path("instruction").textValue();
            if (instruction != null && !instruction.isBlank()) {
                instructions.add(instruction);
            }
            if (instructions.size() >= 8) {
                break;
            }
        }
        return instructions;
    }

    private static ArrayNode transitSegments(JsonNode option) {
        ArrayNode segments = JSON.arrayNode();
        for (JsonNode segment : option.path("segments")) {
            ObjectNode leg = JSON.objectNode();
            copyMeasure(segment.path("walking"), "distance", leg, "walkingMeters");
            copyMeasure(segment.path("walking"), "duration", leg, "walkingSeconds");
            ArrayNode lines = JSON.arrayNode();
            for (JsonNode bus : segment.path("bus").path("buslines")) {
                ObjectNode line = selectText(bus, "name");
                if (!line.isEmpty()) {
                    copyText(bus.path("departure_stop"), "name", line, "departureStop");
                    copyText(bus.path("arrival_stop"), "name", line, "arrivalStop");
                    lines.add(line);
                }
            }
            if (!lines.isEmpty()) {
                leg.set("lineOptions", lines);
            }
            copyText(segment.path("entrance"), "name", leg, "entrance");
            copyText(segment.path("exit"), "name", leg, "exit");
            ObjectNode railway = selectText(segment.path("railway"), "name", "trip");
            if (!railway.isEmpty()) {
                leg.set("railway", railway);
            }
            if (!leg.isEmpty()) {
                segments.add(leg);
            }
        }
        return segments;
    }

    private static ObjectNode selectText(JsonNode source, String... fields) {
        ObjectNode selected = JSON.objectNode();
        for (String field : fields) {
            copyText(source, field, selected, field);
        }
        return selected;
    }

    private static void copyText(JsonNode source, String field, ObjectNode target, String name) {
        String value = source.path(field).textValue();
        if (value != null && !value.isBlank()) {
            target.put(name, value);
        }
    }

    private static void copyMeasure(JsonNode source, String field, ObjectNode target, String name) {
        try {
            long value = Long.parseLong(source.path(field).asText());
            if (value >= 0) {
                target.put(name, value);
            }
        } catch (NumberFormatException ignored) {
            // 高德有时省略数值。
        }
    }

    private static String normalizePoint(String point) {
        if (point == null) {
            return null;
        }
        String[] parts = point.split(",", -1);
        if (parts.length != 2) {
            return null;
        }
        try {
            if (validCoordinate(Double.parseDouble(parts[0]), 180)
                    && validCoordinate(Double.parseDouble(parts[1]), 90)) {
                return parts[0].strip() + "," + parts[1].strip();
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return null;
    }

    private static boolean validCoordinate(Double number, int limit) {
        return number != null && Double.isFinite(number) && Math.abs(number) <= limit;
    }
}
