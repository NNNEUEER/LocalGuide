package com.travelmind;

import com.travelmind.entity.Shop;
import com.travelmind.service.impl.ShopServiceImpl;
import com.travelmind.utils.CacheClient;
import com.travelmind.utils.RedisIDWorker;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;

import jakarta.annotation.Resource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.travelmind.utils.RedisConstants.CACHE_SHOP_KEY;

@SpringBootTest
class HmDianPingApplicationTests {

    @Resource
    private ShopServiceImpl shopService;

    @Resource
    private CacheClient cacheClient;

    @Resource
    private RedisIDWorker redisIdWorker;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    private ExecutorService es = Executors.newFixedThreadPool(500);

    @Test
    void testSavaShop() throws InterruptedException{
//        shopService.saveShop2Redis(1L,10L);

        Shop shop = shopService.getById(1L);

        cacheClient.setWithLogicalExpire(CACHE_SHOP_KEY+1L,shop,10L, TimeUnit.SECONDS);
    }
    @Test
    void testIdWorker() throws InterruptedException {
        // 1. 创建计数器，等待300个任务完成
        CountDownLatch latch = new CountDownLatch(300);

        // 2. 定义任务
        Runnable task = () -> {
            try {
                // 每个任务生成100个ID
                for (int i = 0; i < 100; i++) {
                    long id = redisIdWorker.nextId("order");
                    System.out.println("id = " + id);
                }
            } finally {
                // 当前任务执行完毕，计数器减1
                latch.countDown();
            }
        };

        // 3. 记录开始时间
        long begin = System.currentTimeMillis();

        // 4. 向线程池提交300个任务
        for (int i = 0; i < 300; i++) {
            es.submit(task);
        }

        // 5. 等待所有任务执行完毕
        latch.await();

        // 6. 记录结束时间并计算耗时
        long end = System.currentTimeMillis();

        System.out.println("time = " + (end - begin) + " ms");
    }
    @Test
    void loadShopData(){
        //查询店铺信息
        List<Shop> list = shopService.list();
        //店铺分组
        Map<Long,List<Shop>> map = list.stream().collect(Collectors.groupingBy(Shop::getTypeId));
        //分批写入
        for(Map.Entry<Long,List<Shop>> entry:map.entrySet()){
            Long typeId = entry.getKey();
            String key = "shop:geo:"+typeId;
            List<Shop> value = entry.getValue();
            //写入Redis GEO
            for(Shop shop:value){

                stringRedisTemplate.opsForGeo().add(key,new Point(shop.getX(),shop.getY()),shop.getId().toString());
            }
        }
    }
}
