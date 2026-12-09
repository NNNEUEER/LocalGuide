package com.travelmind.agent.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.util.List;

import static com.travelmind.agent.tools.BusinessToolResult.failure;

public class VoucherTools {

    private static final List<String> VOUCHER_FIELDS = List.of(
            "id", "shopId", "title", "subTitle", "rules", "payValue", "actualValue",
            "type", "stock", "beginTime", "endTime");

    private final BusinessQueryClient client;

    VoucherTools(BusinessQueryClient client) {
        this.client = client;
    }

    @Tool("查看指定商铺的上架优惠券。金额单位是分，库存是业务接口返回的数据库值。")
    public BusinessToolResult listShopVouchers(@P("商铺查询结果中的正整数商铺 ID") Long shopId) {
        if (shopId == null || shopId < 1) {
            return failure("INVALID_ARGUMENT", "商铺 ID 必须是正整数。");
        }
        return client.getList("/voucher/list/{shopId}", VOUCHER_FIELDS, shopId);
    }
}
