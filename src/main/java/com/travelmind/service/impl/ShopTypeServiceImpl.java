package com.travelmind.service.impl;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.json.JSONUtil;
import com.travelmind.dto.Result;
import com.travelmind.entity.ShopType;
import com.travelmind.mapper.ShopTypeMapper;
import com.travelmind.service.IShopTypeService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Service
public class ShopTypeServiceImpl extends ServiceImpl<ShopTypeMapper, ShopType> implements IShopTypeService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public Result queryTypeList() {
        String key = "shopList";

        List<String> shopTypeList = stringRedisTemplate.opsForList().range(key,0,-1);

        if(CollUtil.isNotEmpty(shopTypeList)){
            List<ShopType> shopTypeList1 = shopTypeList.stream().
                    map(json-> JSONUtil.toBean(json,ShopType.class)).
                    collect(Collectors.toList());
            return Result.ok(shopTypeList1);
        }
        // 2. 未命中，查数据库（MP 链式查询，按 sort 升序）
        List<ShopType> typeList = query().orderByAsc("sort").list();
        if (CollUtil.isEmpty(typeList)) {
            return Result.fail("店铺类型不存在");
        }
        stringRedisTemplate.delete(key);
        List<String> jsonList = typeList.stream().
                map(JSONUtil::toJsonStr).collect(Collectors.toList());
        stringRedisTemplate.opsForList().rightPushAll(key,jsonList);

        // 4. 设置过期时间
        stringRedisTemplate.expire(key, 30, TimeUnit.MINUTES);

        return Result.ok(typeList);
    }
}
