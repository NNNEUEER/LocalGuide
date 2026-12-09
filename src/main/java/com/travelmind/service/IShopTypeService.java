package com.travelmind.service;

import com.travelmind.dto.Result;
import com.travelmind.entity.ShopType;
import com.baomidou.mybatisplus.spring.service.IService;

public interface IShopTypeService extends IService<ShopType> {

    Result queryTypeList();
}
