package com.travelmind.agent.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.travelmind.agent.tools.BusinessToolsFactory;
import com.travelmind.agent.tools.ShopTools;
import com.travelmind.agent.tools.VoucherTools;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class BusinessHttpConfigTest {

    private HttpServer upstream;
    private String baseUrl;

    @BeforeEach
    void startServer() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.start();
        baseUrl = "http://127.0.0.1:" + upstream.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        upstream.stop(0);
    }

    @Test
    void concurrentTurnsKeepAuthorizationSeparateAndNeverFollowRedirects() throws Exception {
        var observed = new ConcurrentHashMap<String, String>();
        var redirected = new AtomicInteger();
        upstream.createContext("/api/shop/1", exchange -> record(exchange, observed, "{\"success\":true,\"data\":{\"id\":1}}"));
        upstream.createContext("/api/voucher/list/2", exchange -> record(exchange, observed, "{\"success\":true,\"data\":[]}"));
        upstream.createContext("/api/shop/3", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"business\"");
                exchange.sendResponseHeaders(401, -1);
            }
        });
        upstream.createContext("/api/shop-type/list", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set(HttpHeaders.LOCATION, baseUrl + "/unexpected");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        upstream.createContext("/unexpected", exchange -> {
            redirected.incrementAndGet();
            respond(exchange, "{\"success\":true,\"data\":[]}");
        });

        try (var context = startContext("2s"); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertThat(context.getBean("businessRestClient")).isSameAs(context.getBean(RestClient.class));
            var factory = context.getBean(BusinessToolsFactory.class);
            var alice = (ShopTools) factory.forTurn("alice-turn-token").getFirst();
            var bob = (VoucherTools) factory.forTurn("bob-turn-token").getLast();
            var a = executor.submit(() -> alice.getShop(1L));
            var b = executor.submit(() -> bob.listShopVouchers(2L));
            assertThat(a.get(5, TimeUnit.SECONDS).success()).isTrue();
            assertThat(b.get(5, TimeUnit.SECONDS).success()).isTrue();
            assertThat(observed).containsEntry("/api/shop/1", "alice-turn-token")
                    .containsEntry("/api/voucher/list/2", "bob-turn-token");
            assertThat(alice.getShop(3L).error().code()).isEqualTo("AUTH_FAILED");
            assertThat(alice.listShopTypes().error().code()).isEqualTo("UPSTREAM_HTTP_ERROR");
            assertThat(redirected.get()).isZero();
        }
    }

    @Test
    void readTimeoutAppliesWhenUpstreamStallsAfterSendingHeaders() {
        upstream.createContext("/api/shop-type/list", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });

        try (var context = startContext("300ms")) {
            var shops = (ShopTools) context.getBean(BusinessToolsFactory.class).forTurn(null).getFirst();
            assertThat(shops.listShopTypes().error().code()).isEqualTo("TIMEOUT");
        }
    }

    private ConfigurableApplicationContext startContext(String readTimeout) {
        return new SpringApplicationBuilder(BusinessHttpConfig.class, BusinessToolsFactory.class, Fixtures.class)
                .web(WebApplicationType.NONE)
                .logStartupInfo(false)
                .run("--agent.business.base-url=" + baseUrl + "/api", "--agent.business.connect-timeout=2s",
                        "--agent.business.read-timeout=" + readTimeout, "--spring.main.banner-mode=off");
    }

    private static void record(HttpExchange exchange, ConcurrentHashMap<String, String> observed, String response)
            throws IOException {
        String token = exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        observed.put(exchange.getRequestURI().getPath(), token == null ? "" : token);
        respond(exchange, response);
    }

    private static void respond(HttpExchange exchange, String response) throws IOException {
        try (exchange) {
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Fixtures {

        @Bean
        RestClient.Builder restClientBuilder() {
            return RestClient.builder();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }
}
