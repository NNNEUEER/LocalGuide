package com.travelmind.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.travelmind.dto.Result;
import com.travelmind.entity.Shop;
import com.travelmind.mapper.ShopMapper;
import com.travelmind.service.IShopService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.travelmind.utils.CacheClient;
import com.travelmind.utils.SystemConstants;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.Resource;

import java.util.*;
import java.util.concurrent.*;

import static com.travelmind.utils.RedisConstants.CACHE_SHOP_KEY;
import static com.travelmind.utils.RedisConstants.CACHE_SHOP_TTL;

@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private CacheClient cacheClient;

    private static final ExecutorService CACHE_REBUILD_EXECUTOR = Executors.
            newFixedThreadPool(10);// 创建线程池

    @Override
    public Result queryById(Long id) {
        //解决缓存穿透
        Shop shop1 = cacheClient.
                queryWithPassThrough(CACHE_SHOP_KEY,id,Shop.class,this::getById,CACHE_SHOP_TTL,TimeUnit.MINUTES);
        //互斥锁解决缓存击穿
        //Shop shop =queryWithMutex(id);
        //逻辑国企解决缓存击穿
        Shop shop =cacheClient.queryWithLogicalExpire(CACHE_SHOP_KEY,id,Shop.class,this::getById,20L,TimeUnit.SECONDS);

        if(shop ==null){
            return Result.fail("店铺不存在！");
        }
        return Result.ok(shop);
    }

    @Override
    @Transactional
    public Result update(Shop shop) {
        Long id =shop.getId();
        if(id ==null){
            return Result.fail("商铺不存在");
        }
        String key = CACHE_SHOP_KEY+id;
        updateById(shop);

        stringRedisTemplate.delete(key);

        return Result.ok();
    }

    @Override
    public Result queryShopByType(Integer typeId, Integer current, Double x, Double y) {
        //判断是否需要坐标查询
        if(x==null||y==null){
            Page<Shop> page = query()
                    .eq("type_id",typeId)
                    .page(new Page<>(current,SystemConstants.DEFAULT_PAGE_SIZE));
            return Result.ok(page.getRecords());
        }
        //计算分页参数
        int from = (current -1)*SystemConstants.DEFAULT_PAGE_SIZE;
        int end = current*SystemConstants.DEFAULT_PAGE_SIZE;
        //查询Redis，按举例排序,收到：shopId,distance
        String key = "shop:geo:"+typeId;

        GeoResults<RedisGeoCommands.GeoLocation<String>> results = stringRedisTemplate.opsForGeo().
                search(key,
                        GeoReference.fromCoordinate(x, y),
                        new Distance(10000),
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs().includeDistance().limit(end)
                );
        if(results == null){
            return Result.ok(Collections.emptyList());
        }
        List<GeoResult<RedisGeoCommands.GeoLocation<String>>> list = results.getContent();
        if (list.size() <= from) {
            return Result.ok(Collections.emptyList());
        }
        //解析id
        // 4.1.截取 from ~ end的部分
        List<Long> ids = new ArrayList<>(list.size());
        Map<String, Distance> distanceMap = new HashMap<>(list.size());
        list.stream().skip(from).forEach(result -> {
            // 4.2.获取店铺id
            String shopIdStr = result.getContent().getName();
            ids.add(Long.valueOf(shopIdStr));
            // 4.3.获取距离
            Distance distance = result.getDistance();
            distanceMap.put(shopIdStr, distance);
        });
        // 5.根据id查询Shop
        String idStr = StrUtil.join(",", ids);
        List<Shop> shops = query().in("id", ids).last("ORDER BY FIELD(id," + idStr + ")").list();
        for (Shop shop : shops) {
            shop.setDistance(distanceMap.get(shop.getId().toString()).getValue());
        }
        return Result.ok(shops);
    }

//    public Shop queryWithMutex(Long id){
//        String lockKey = "lock:shop:"+id;
//        boolean isLock = false;
//        try {
//            String key= CACHE_SHOP_KEY+id;
//            //尝试查缓存
//            String shopJson = stringRedisTemplate.opsForValue().get(key);
//            //缓存是否存在？
//            if(StrUtil.isNotBlank(shopJson)){
//                return JSONUtil.toBean(shopJson,Shop.class);
//            }
//            // 查询到了设置的空值
//            if(shopJson!=null){
//                return null;
//            }
//            //实现缓存重建
//            //获取互斥锁
//            isLock = tryLock(lockKey);
//            //是否获取成功
//            if(!isLock) {
//                //失败则休眠或重试
//                Thread.sleep(50);
//                return queryWithMutex(id);
//            }
//            // 获取锁成功，再次查询缓存（Double Check）
//            // 线程B执行的时候缓存没有，这时候线程A释放锁，B拿到了，但是A已经写缓存了，但B在之前的逻辑是认为没有缓存的
//            shopJson = stringRedisTemplate.opsForValue().get(key);
//
//            if (StrUtil.isNotBlank(shopJson)) {
//                return JSONUtil.toBean(shopJson, Shop.class);
//            }
//            if (shopJson != null) {
//                return null;
//            }
//            //没有就查数据库
//            Shop shop =getById(id);
//
//            if(shop==null) {
//                stringRedisTemplate.opsForValue().set(key,"",2,TimeUnit.HOURS);
//                return null;
//            }
//            //存在，写入Redis
//            stringRedisTemplate.opsForValue().set(key,JSONUtil.toJsonStr(shop),30, TimeUnit.MINUTES);
//            //释放互斥锁
//            return shop;
//        } catch (InterruptedException e) {
//            throw new RuntimeException(e);
//        } finally{
//            if(isLock){unlock(lockKey);}
//        }
//    }
}

