package com.travelmind.service.impl;

import com.travelmind.entity.SeckillVoucher;
import com.travelmind.mapper.SeckillVoucherMapper;
import com.travelmind.service.ISeckillVoucherService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;

/**
 * 秒杀优惠券表，与优惠券是一对一关系
 */
@Service
public class SeckillVoucherServiceImpl extends ServiceImpl<SeckillVoucherMapper, SeckillVoucher> implements ISeckillVoucherService {

}
