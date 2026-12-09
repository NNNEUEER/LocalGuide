package com.travelmind.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.travelmind.dto.Result;
import com.travelmind.entity.VoucherOrder;
import com.travelmind.mapper.VoucherOrderMapper;
import com.travelmind.service.ISeckillVoucherService;
import com.travelmind.service.IVoucherOrderService;
import com.travelmind.utils.RedisIDWorker;
import com.travelmind.utils.UserHolder;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static com.travelmind.utils.RedisConstants.SECKILL_ORDER_KEY;
import static com.travelmind.utils.RedisConstants.SECKILL_ORDER_OUTBOX_KEY;
import static com.travelmind.utils.RedisConstants.SECKILL_STOCK_KEY;

@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {

    @Resource
    private ISeckillVoucherService seckillVoucherService;

    @Resource
    private RedisIDWorker redisIDWorker;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;
    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    @Override
    public Result seckillVoucher(Long voucherId) {
        long orderId = redisIDWorker.nextId("order");
        Long userId = UserHolder.getUser().getId();
        // 预扣库存、标记用户和写入待投递订单在同一个 Lua 脚本中完成。
        Long result = stringRedisTemplate.execute(SECKILL_SCRIPT,
                List.of(SECKILL_STOCK_KEY + voucherId, SECKILL_ORDER_KEY + voucherId, SECKILL_ORDER_OUTBOX_KEY),
                voucherId.toString(), userId.toString(), String.valueOf(orderId));
        int r = result.intValue();
        if (r != 0) {
            return Result.fail(r == 1 ? "库存不足" : "不可重复下单");
        }
        return Result.ok(orderId);
    }

    @Override
    @Transactional
    public void createVoucherOrder(VoucherOrder voucherOrder) {
        // 一人一单，也是 RabbitMQ 重投递时的幂等检查。
        Long userId = voucherOrder.getUserId();
        long count = query().eq("user_id", userId).eq("voucher_id", voucherOrder.getVoucherId()).count();
        if (count > 0) {
            return;
        }
        // 扣减库存。
        boolean success = seckillVoucherService.update().setSql("stock = stock - 1")
                .eq("voucher_id", voucherOrder.getVoucherId()).gt("stock", 0)
                .update();
        if (!success) {
            log.error("秒杀订单无法落库，数据库库存不足，orderId={}, voucherId={}",
                    voucherOrder.getId(), voucherOrder.getVoucherId());
            return;
        }
        if (!save(voucherOrder)) {
            throw new IllegalStateException("秒杀订单保存失败，orderId=" + voucherOrder.getId());
        }
    }
}
