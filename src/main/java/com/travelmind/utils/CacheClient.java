package com.travelmind.utils;

import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.travelmind.utils.RedisConstants.CACHE_SHOP_KEY;

@Slf4j
@Component
public class CacheClient {

    private StringRedisTemplate stringRedisTemplate;

    public CacheClient(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    private static final ExecutorService CACHE_REBUILD_EXECUTOR = Executors.
            newFixedThreadPool(10);// 创建线程池

    private boolean tryLock(String key){
        Boolean flag = stringRedisTemplate.opsForValue().setIfAbsent(key,"1",30,TimeUnit.SECONDS);
        return BooleanUtil.isTrue(flag);
    }

    private void unlock(String key){
        stringRedisTemplate.delete(key);
    }

    public void set(String key, Object value, Long time, TimeUnit unit){

        stringRedisTemplate.opsForValue().
                set(key, JSONUtil.toJsonStr(value), time, unit);
    }

    public void setWithLogicalExpire(String key, Object value, Long time, TimeUnit unit){
        RedisData redisData = new RedisData();
        redisData.setData(value);
        redisData.setExpireTime(LocalDateTime.now().plusSeconds(unit.toSeconds(time)));
        stringRedisTemplate.opsForValue().set(key,JSONUtil.toJsonStr(redisData));
    }

    public  <R,ID> R queryWithPassThrough(
            String ketPrefix, ID id, Class<R> type, Function<ID,R> dbFallback,
            Long time, TimeUnit unit
    ){
        String key =ketPrefix+id;
        String json = stringRedisTemplate.opsForValue().get(key);
        if(StrUtil.isNotBlank(json)){
            return JSONUtil.toBean(json,type);
        }
        if(json !=null){
            return null;
        }
        //由于查询的时候不知道类型，需要使用回调函数，因为调用者肯定知道类型
        R r=dbFallback.apply(id);
        if(r==null){
            this.setWithLogicalExpire(key,"",time,unit);
            return null;
        }
        this.setWithLogicalExpire(key,r,time,unit);
        return r;
    }

    public <R,ID> R queryWithLogicalExpire(
            String keyPrefix, ID id, Class<R> type, Function<ID,R> dbFallback,
            Long time, TimeUnit unit
    ){
        String key= CACHE_SHOP_KEY+id;
        //尝试查缓存
        String json = stringRedisTemplate.opsForValue().get(key);
        //缓存是否存在？
        if(StrUtil.isBlank(json)){
            return null;
        }
        //存在，需要json反序列化
        RedisData redisData = JSONUtil.toBean(json, RedisData.class);
        JSONObject data = (JSONObject) redisData.getData();
        R r = JSONUtil.toBean(data, type);
        LocalDateTime expireTime = redisData.getExpireTime();
        //判断是否过期
        if(expireTime.isAfter(LocalDateTime.now())){
            //未过期，直接返回
            return r;
        }
        //过期，进行缓存重建
        //获取互斥锁
        String lockKey = RedisConstants.LOCK_SHOP_KEY+id;
        boolean isLock = tryLock(lockKey);

        //是否取到锁
        if(isLock){
            // 获取锁后异步重建缓存
            // Double Check
            String json1 = stringRedisTemplate.opsForValue().get(key);

            if (StrUtil.isNotBlank(json1)) {
                RedisData redisData1 = JSONUtil.toBean(json1, RedisData.class);

                // 再次判断逻辑过期时间
                if (redisData1.getExpireTime().isAfter(LocalDateTime.now())) {
                    // 缓存已经被其他线程重建
                    unlock(lockKey);
                    return r;
                }
            }
            CACHE_REBUILD_EXECUTOR.submit(()->{
                try {
                    R r1 = dbFallback.apply(id);
                    this.setWithLogicalExpire(key,r1,time,unit);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    //释放锁
                    unlock(lockKey);
                }
            });
        }

        //返回过期信息
        return r;
    }
}
