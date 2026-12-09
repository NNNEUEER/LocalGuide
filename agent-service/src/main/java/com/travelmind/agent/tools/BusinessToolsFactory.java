package com.travelmind.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecutor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class BusinessToolsFactory {

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final Optional<AmapMcpClient> amapMcpClient;

    public BusinessToolsFactory(@Qualifier("businessRestClient") RestClient restClient, ObjectMapper objectMapper,
                                Optional<AmapMcpClient> amapMcpClient) {
        //Qualifier是分辨注入哪个RedisClient
        this.restClient = restClient;
        //负责Java 对象和JSON的转换
        this.objectMapper = objectMapper;
        this.amapMcpClient = amapMcpClient;
    }

    /** businessToken 由可信调用方提供。公开查询可以传 null。 */
    public List<Object> forTurn(String businessToken) {
        if (businessToken != null && businessToken.chars().anyMatch(c -> c < 32 || c > 126)) {
            throw new IllegalArgumentException("业务 Token 含有无效字符");
        }
        String token = businessToken == null || businessToken.isBlank() ? null : businessToken;
        var client = new BusinessQueryClient(restClient, objectMapper, token);
        var shops = new ShopTools(client);
        var vouchers = new VoucherTools(client);
        if (amapMcpClient.isPresent()) {
            return List.of(shops, vouchers, new AmapTools(amapMcpClient.get()));
        }
        return List.of(shops, vouchers);
    }

    public TurnTools executorsForTurn(String businessToken){
        List<Object> list = forTurn(businessToken);

        List<ToolSpecification> specifications = new ArrayList<>();
        Map<String, ToolExecutor> map = new HashMap<>();

        for(Object obj:list){
            for(var method:obj.getClass().getDeclaredMethods()){
                if(method.isAnnotationPresent(Tool.class)){
                    var spec = ToolSpecifications.toolSpecificationFrom(method);
                    specifications.add(spec);

                    map.put(
                        spec.name(),
                        new DefaultToolExecutor(obj,method)
                    );
                }
            }
        }
        return new TurnTools(specifications,map);
    }

    public record TurnTools(
            List<ToolSpecification> specifications,
            Map<String, ToolExecutor> executors
    ) {}
}
