package com.travelmind.service.impl;

import com.travelmind.dto.Result;
import com.travelmind.utils.SystemConstants;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ShopServiceImplTest {

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void queryShopByTypeReturnsEmptyWhenNoResultsRemainOnPage(int page) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        GeoOperations<String, String> geo = mock(GeoOperations.class);
        when(redis.opsForGeo()).thenReturn(geo);
        GeoResult<RedisGeoCommands.GeoLocation<String>> hit = new GeoResult<>(
                new RedisGeoCommands.GeoLocation<>("1", new Point(120, 30)), new Distance(10));
        int count = (page - 1) * SystemConstants.DEFAULT_PAGE_SIZE;
        when(geo.search(eq("shop:geo:10"), any(), any(Distance.class), any()))
                .thenReturn(new GeoResults<>(Collections.nCopies(count, hit)));

        ShopServiceImpl service = new ShopServiceImpl();
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);

        Result result = service.queryShopByType(10, page, 120.0, 30.0);

        assertTrue(result.getSuccess());
        assertEquals(Collections.emptyList(), result.getData());
    }
}
