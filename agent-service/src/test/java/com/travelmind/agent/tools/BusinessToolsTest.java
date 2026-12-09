package com.travelmind.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriUtils;

import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class BusinessToolsTest {

    private static final String BASE = "http://upstream.test/api";
    private static final String TOKEN = "alice-private-token";
    private static final String EMPTY = "{\"success\":true,\"data\":[]}";

    private final ObjectMapper mapper = new ObjectMapper();
    private MockRestServiceServer server;
    private BusinessToolsFactory factory;

    @BeforeEach
    void setUp() {
        var builder = RestClient.builder().baseUrl(BASE);
        server = MockRestServiceServer.bindTo(builder).build();
        factory = new BusinessToolsFactory(builder.build(), mapper, Optional.empty());
    }

    @Test
    void categorySearchUsesRealPageSizeAndProjectsResponseFields() {
        server.expect(requestTo(BASE + "/shop-type/list")).andExpect(method(GET))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andRespond(withSuccess("""
                        {"success":true,"data":[{"id":3,"name":"烧烤","icon":"internal-path","raw":{}}]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/shop/of/type?typeId=3&current=2")).andExpect(method(GET))
                .andRespond(withSuccess("""
                        {"success":true,"data":[{"id":99,"typeId":3,"name":"示例店","score":46,"x":123.4,"y":41.8,
                          "comments":12,"password":"private","updateTime":"internal"}],"total":8}
                        """, MediaType.APPLICATION_JSON));

        var shops = shops(factory.forTurn(null));
        var categories = shops.listShopTypes();
        assertThat(categories.data().toString()).isEqualTo("[{\"id\":3,\"name\":\"烧烤\"}]");
        var result = shops.searchShopsByType(3, 2);
        assertThat(result.success()).isTrue();
        assertThat(result.page()).isEqualTo(new BusinessToolResult.Page(2, 5, 1, 8L));
        assertThat(result.data().get(0).path("id").longValue()).isEqualTo(99);
        assertThat(result.data().get(0).path("score").intValue()).isEqualTo(46);
        assertThat(result.data().toString()).doesNotContain("password", "updateTime");
        server.verify();
    }

    @Test
    void keywordUsesUriTemplateEncodingAndDefaultsToFirstPage() throws Exception {
        String keyword = "沈阳 烧烤/a?x=1&current=9+#%";
        String encoded = UriUtils.encode(keyword, StandardCharsets.UTF_8);
        server.expect(requestTo(BASE + "/shop/of/name?name=" + encoded + "&current=1"))
                .andExpect(method(GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, TOKEN))
                .andRespond(withSuccess(EMPTY, MediaType.APPLICATION_JSON));

        var result = shops(factory.forTurn(TOKEN)).searchShopsByName(" " + keyword + " ", null);
        assertThat(result.success()).isTrue();
        assertThat(result.data().isEmpty()).isTrue();
        assertThat(result.page()).isEqualTo(new BusinessToolResult.Page(1, 10, 0, null));
        assertThat(mapper.writeValueAsString(result)).doesNotContain("\"total\"");
        server.verify();
    }

    @Test
    void forwardsLongIdsAndReturnsVoucherDatesAndPrices() throws Exception {
        var tools = factory.forTurn(TOKEN);
        server.expect(requestTo(BASE + "/shop/9007199254740993")).andExpect(method(GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, TOKEN))
                .andRespond(withSuccess("""
                        {"success":true,"data":{"id":9007199254740993,"address":"测试路","name":"前缀 alice-private-token",
                          "openHours":{},"authorization":"alice-private-token"}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/voucher/list/9007199254740993")).andExpect(method(GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, TOKEN))
                .andRespond(withSuccess("""
                        {"success":true,"data":[{"id":8,"shopId":9007199254740993,"title":"代金券","payValue":500,
                         "actualValue":1000,"type":1,"stock":2,"beginTime":"2026-12-03T12:00:00","status":1}]}
                        """, MediaType.APPLICATION_JSON));

        var shop = shops(tools).getShop(9007199254740993L);
        assertThat(shop.data().path("id").longValue()).isEqualTo(9007199254740993L);
        assertThat(shop.data().path("address").textValue()).isEqualTo("测试路");
        assertThat(mapper.writeValueAsString(shop)).doesNotContain(TOKEN, "openHours", "authorization");

        var voucher = vouchers(tools).listShopVouchers(9007199254740993L).data().get(0);
        assertThat(voucher.path("payValue").intValue()).isEqualTo(500);
        assertThat(voucher.path("beginTime").textValue()).isEqualTo("2026-12-03T12:00:00");
        assertThat(voucher.has("status")).isFalse();
        server.verify();
    }

    @Test
    void specificationsContainOnlyBusinessArgumentsAndWorkWithDefaultToolExecutor() throws Exception {
        var tools = factory.forTurn(TOKEN);
        var specs = tools.stream().flatMap(tool -> ToolSpecifications.toolSpecificationsFrom(tool).stream()).toList();
        ToolSpecifications.validateSpecifications(specs);
        assertThat(specs).extracting(ToolSpecification::name).containsExactlyInAnyOrder(
                "listShopTypes", "searchShopsByType", "searchShopsByName", "getShop", "listShopVouchers");
        for (var spec : specs) {
            assertThat(spec.description()).isNotBlank();
            if (spec.parameters() != null) {
                assertThat(spec.parameters().properties().keySet())
                        .allMatch(name -> List.of("typeId", "name", "current", "shopId").contains(name));
            }
        }
        var search = specs.stream().filter(spec -> spec.name().equals("searchShopsByType")).findFirst().orElseThrow();
        assertThat(search.parameters().required()).containsExactly("typeId");

        server.expect(requestTo(BASE + "/shop/of/type?typeId=3&current=1")).andRespond(withSuccess(EMPTY, MediaType.APPLICATION_JSON));
        var request = ToolExecutionRequest.builder().id("call-1").name(search.name()).arguments("{\"typeId\":3}").build();
        String json = new DefaultToolExecutor(shops(tools), request).execute(request, null);
        assertThat(mapper.readTree(json).path("success").booleanValue()).isTrue();
        assertThat(json).doesNotContain(TOKEN);
        server.verify();
    }

    @Test
    void rejectsInvalidBusinessParametersAndUnsafeHeaderBeforeCallingUpstream() {
        var tools = factory.forTurn(TOKEN);
        assertThat(shops(tools).searchShopsByType(0, null).error().code()).isEqualTo("INVALID_ARGUMENT");
        assertThat(shops(tools).searchShopsByType(1, -1).error().code()).isEqualTo("INVALID_ARGUMENT");
        assertThat(shops(tools).searchShopsByName(" ", 1).error().code()).isEqualTo("INVALID_ARGUMENT");
        assertThat(shops(tools).searchShopsByName("店", 0).error().code()).isEqualTo("INVALID_ARGUMENT");
        assertThat(shops(tools).getShop(null).error().code()).isEqualTo("INVALID_ARGUMENT");
        assertThat(vouchers(tools).listShopVouchers(0L).error().code()).isEqualTo("INVALID_ARGUMENT");
        assertThatThrownBy(() -> factory.forTurn(TOKEN + "\r\n"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining(TOKEN);
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({"401,AUTH_FAILED", "403,AUTH_FAILED", "404,NOT_FOUND", "408,TIMEOUT",
            "429,UPSTREAM_BUSY", "500,UPSTREAM_HTTP_ERROR", "504,TIMEOUT"})
    void translatesHttpErrorsWithoutExposingUpstreamBody(int status, String expected) throws Exception {
        server.expect(requestTo(BASE + "/shop/1"))
                .andRespond(withStatus(HttpStatus.valueOf(status)).body(TOKEN));
        var result = shops(factory.forTurn(TOKEN)).getShop(1L);
        assertThat(result.success()).isFalse();
        assertThat(result.error().code()).isEqualTo(expected);
        assertThat(mapper.writeValueAsString(result)).doesNotContain(TOKEN);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"<html>", "{\"success\":\"true\",\"data\":[]}", "{\"success\":true}",
            "{\"success\":true,\"data\":[{\"name\":\"incomplete\"}]}", "{\"success\":true,\"data\":[]} {}"})
    void rejectsInvalidEnvelopesAndInvalidRows(String json) {
        server.expect(requestTo(BASE + "/shop-type/list")).andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
        assertThat(shops(factory.forTurn(null)).listShopTypes().error().code()).isEqualTo("INVALID_RESPONSE");
        server.verify();
    }

    @Test
    void distinguishesMissingRecordsFromBusinessErrorsWithoutExposingErrorMsg() throws Exception {
        server.expect(requestTo(BASE + "/shop/1"))
                .andRespond(withSuccess("{\"success\":false,\"errorMsg\":\"店铺不存在！\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/shop/2"))
                .andRespond(withSuccess("{\"success\":false,\"errorMsg\":\"" + TOKEN + "\"}", MediaType.APPLICATION_JSON));
        var shops = shops(factory.forTurn(TOKEN));
        assertThat(shops.getShop(1L).error().code()).isEqualTo("NOT_FOUND");
        var result = shops.getShop(2L);
        assertThat(result.error().code()).isEqualTo("BUSINESS_ERROR");
        assertThat(mapper.writeValueAsString(result)).doesNotContain(TOKEN);
        server.verify();
    }

    @Test
    void retriesOnlyConnectionFailureAndReturnsStructuredTimeout() {
        server.expect(requestTo(BASE + "/shop-type/list")).andRespond(withException(new ConnectException("connect")));
        server.expect(requestTo(BASE + "/shop-type/list")).andRespond(withSuccess(EMPTY, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/voucher/list/2")).andRespond(withException(new HttpTimeoutException("read")));
        var tools = factory.forTurn(TOKEN);
        assertThat(shops(tools).listShopTypes().success()).isTrue();
        assertThat(vouchers(tools).listShopVouchers(2L).error().code()).isEqualTo("TIMEOUT");
        server.verify();
    }

    @Test
    void limitsSharedRequestsIncludingRetriesAndResetsForNextTurn() {
        server.expect(requestTo(BASE + "/shop-type/list")).andRespond(withException(new ConnectException("connect")));
        server.expect(requestTo(BASE + "/shop-type/list")).andRespond(withException(new ConnectException("connect")));
        server.expect(times(4), requestTo(BASE + "/voucher/list/1")).andRespond(withSuccess(EMPTY, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/shop-type/list")).andRespond(withSuccess(EMPTY, MediaType.APPLICATION_JSON));
        var turn = factory.forTurn(TOKEN);
        assertThat(shops(turn).listShopTypes().error().code()).isEqualTo("UPSTREAM_UNAVAILABLE");
        for (int i = 0; i < 4; i++) {
            assertThat(vouchers(turn).listShopVouchers(1L).success()).isTrue();
        }
        assertThat(shops(turn).listShopTypes().error().code()).isEqualTo("CALL_LIMIT");
        assertThat(shops(factory.forTurn(TOKEN)).listShopTypes().success()).isTrue();
        server.verify();
    }

    private ShopTools shops(List<Object> tools) {
        return find(tools, ShopTools.class);
    }

    private VoucherTools vouchers(List<Object> tools) {
        return find(tools, VoucherTools.class);
    }

    private <T> T find(List<Object> tools, Class<T> type) {
        return tools.stream().filter(type::isInstance).map(type::cast).findFirst().orElseThrow();
    }
}
