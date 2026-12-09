package com.travelmind.service;

import com.travelmind.dto.Result;
import com.travelmind.entity.Shop;
import com.baomidou.mybatisplus.spring.service.IService;

public interface IShopService extends IService<Shop> {

    Result queryById(Long id);

    Result update(Shop shop);

    Result queryShopByType(Integer typeId, Integer current, Double x, Double y);
}
