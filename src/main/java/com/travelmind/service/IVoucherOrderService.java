package com.travelmind.service;

import com.travelmind.dto.Result;
import com.travelmind.entity.VoucherOrder;
import com.baomidou.mybatisplus.spring.service.IService;

public interface IVoucherOrderService extends IService<VoucherOrder> {

    Result seckillVoucher(Long voucherId);

    void createVoucherOrder(VoucherOrder voucherOrder);
}
