package com.game.mall;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 官方通用灵石充值标准 7 档目录（主仓 docs/design/payment-recharge.md §4 与 docs/planning/spirit-shop-and-starter-packs-v1.md §2.1）。
 * 只提供目录定义与显式的幂等补齐入口，不在启动时自动改库（遵守 spring.sql.init.mode=never）。
 */
public final class DiamondRechargeCatalog {
    /** proto/common/base/currency_type.proto：CURRENCY_TYPE_DIAMOND = 1（真实充值灵石，不能填绑定灵石 2）。 */
    static final int CURRENCY_TYPE_DIAMOND = 1;
    /** 充值档位逻辑上无限库存（低于 Integer.MAX_VALUE，现有库存守卫照常放行）。 */
    private static final int DEFAULT_RECHARGE_STOCK = 1_000_000_000;

    record Tier(long skuId, String skuCode, long priceMinor, long diamondAmount, String title) {
        CatalogAdminApi.Create toCreateCommand() {
            var terms = new CatalogAdminApi.Terms(skuId, skuCode, priceMinor, "CNY", true, 0, 0, title, CURRENCY_TYPE_DIAMOND, diamondAmount);
            return new CatalogAdminApi.Create("seed-recharge-" + skuCode, skuId, terms, DEFAULT_RECHARGE_STOCK);
        }
    }

    /** 标准 7 档，含 ¥18 = 180 灵石（diamond_180），与百宝阁中阶提速包 / 天工秘墨 / 技能特效卷 1:1 对齐；商品号与 SKU 号相同。 */
    static final List<Tier> STANDARD_TIERS = List.of(
        new Tier(1001, "diamond_60", 600, 60, "60灵石"),
        new Tier(1002, "diamond_180", 1800, 180, "180灵石"),
        new Tier(1003, "diamond_300", 3000, 300, "300灵石"),
        new Tier(1004, "diamond_680", 6800, 680, "680灵石"),
        new Tier(1005, "diamond_1280", 12800, 1280, "1280灵石"),
        new Tier(1006, "diamond_3280", 32800, 3280, "3280灵石"),
        new Tier(1007, "diamond_6480", 64800, 6480, "6480灵石"));

    private DiamondRechargeCatalog() {}

    /** 按 skuId 补齐还没入库的标准充值档位；已有 SKU 原样保留、不覆盖。返回本次新建的 SKU。 */
    public static List<CatalogAdminApi.Sku> seedMissing(CatalogAdminStore store, String actor) {
        Set<Long> existing = new HashSet<>();
        long after = 0;
        List<CatalogAdminApi.Sku> page;
        do {
            page = store.list(new DeliveryApi.SkuPage(after, 100)).skus();
            for (var sku : page) {
                existing.add(sku.skuId());
                after = sku.skuId();
            }
        } while (page.size() == 100);
        List<CatalogAdminApi.Sku> created = new ArrayList<>();
        for (var tier : STANDARD_TIERS) {
            if (!existing.contains(tier.skuId())) {
                created.add(store.create(actor, tier.toCreateCommand()));
            }
        }
        return created;
    }
}
