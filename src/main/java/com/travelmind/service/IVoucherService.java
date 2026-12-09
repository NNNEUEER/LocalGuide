package com.travelmind.service;

import com.travelmind.dto.Result;
import com.travelmind.entity.Voucher;
import com.baomidou.mybatisplus.spring.service.IService;

public interface IVoucherService extends IService<Voucher> {

    Result queryVoucherOfShop(Long shopId);

    void addSeckillVoucher(Voucher voucher);
}
