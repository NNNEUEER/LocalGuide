package com.travelmind.agent.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.util.List;

import static com.travelmind.agent.tools.BusinessToolResult.failure;

public class ShopTools {

    private static final List<String> SHOP_TYPE_FIELDS = List.of("id", "name");
    private static final List<String> SHOP_FIELDS = List.of(
            "id", "name", "typeId", "area", "address", "x", "y",
            "avgPrice", "score", "comments", "openHours");

    private final BusinessQueryClient client;

    ShopTools(BusinessQueryClient client) {
        this.client = client;
    }

    @Tool("查询业务平台的商铺分类和分类 ID。用户按品类找店、还不知道分类 ID 时使用。")
    public BusinessToolResult listShopTypes() {
        return client.getList("/shop-type/list", SHOP_TYPE_FIELDS);
    }

    @Tool("按商铺分类 ID 分页查店，每页 5 家。结果中的 x、y 是店铺经纬度，score 是评分乘以 10 的存储值。")
    public BusinessToolResult searchShopsByType(
            @P("商铺分类的正整数 ID，由 listShopTypes 返回") Integer typeId,
            @P(value = "页码，从 1 开始，省略时查第一页", required = false) Integer current) {
        if (typeId == null || typeId < 1) {
            return failure("INVALID_ARGUMENT", "分类 ID 必须是正整数。");
        }
        int page = current == null ? 1 : current;
        if (page < 1) {
            return failure("INVALID_ARGUMENT", "页码必须从 1 开始。");
        }
        return client.getPage("/shop/of/type?typeId={typeId}&current={current}", SHOP_FIELDS, page, 5, typeId, page);
    }

    @Tool("按商铺名称关键词模糊查询，每页 10 家。用户提供店名或店名的一部分时使用。")
    public BusinessToolResult searchShopsByName(
            @P("非空的商铺名称关键词") String name,
            @P(value = "页码，从 1 开始，省略时查第一页", required = false) Integer current) {
        if (name == null || name.isBlank()) {
            return failure("INVALID_ARGUMENT", "请输入商铺名称关键词。");
        }
        int page = current == null ? 1 : current;
        if (page < 1) {
            return failure("INVALID_ARGUMENT", "页码必须从 1 开始。");
        }
        return client.getPage("/shop/of/name?name={name}&current={current}", SHOP_FIELDS, page, 10, name.strip(), page);
    }

    @Tool("按商铺 ID 查询详情，用于确认具体门店的地址、坐标、营业时间和口碑。score 是评分乘以 10 的存储值。")
    public BusinessToolResult getShop(@P("商铺查询结果中的正整数商铺 ID") Long shopId) {
        if (shopId == null || shopId < 1) {
            return failure("INVALID_ARGUMENT", "商铺 ID 必须是正整数。");
        }
        return client.getItem("/shop/{id}", SHOP_FIELDS, shopId);
    }
}
