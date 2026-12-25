package com.game.mall;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** 官方灵石充值标准 7 档的建档、幂等补齐、对客户端可见与下单冻结。 */
class DiamondRechargeCatalogTest {
    private static final String ACTOR = "mall-admin";

    private static CatalogAdminStore admin(MallTestDatabase db) {
        return new CatalogAdminStore(db.jdbc, new DataSourceTransactionManager(db.source), new ObjectMapper(),
                Clock.fixed(Instant.ofEpochMilli(1_760_000_000_000L), ZoneOffset.UTC));
    }

    @Test
    void 标准七档含十八元档_幂等补齐_列表带货币_下单冻结货币条款() {
        try (var db = new MallTestDatabase()) {
            var catalog = admin(db);
            assertThat(DiamondRechargeCatalog.seedMissing(catalog, ACTOR)).hasSize(7);
            assertThat(DiamondRechargeCatalog.seedMissing(catalog, ACTOR)).as("重复补齐不改已有 SKU").isEmpty();

            var visible = new DeliveryStore(db.jdbc, new DataSourceTransactionManager(db.source), MallTestDatabase.properties(),
                    com.game.common.RunMode.TEST).skus().skus();
            assertThat(visible).hasSize(7).anySatisfy(sku -> {
                assertThat(sku.skuId()).isEqualTo(1002);
                assertThat(sku.priceMinor()).isEqualTo(1800);
                assertThat(sku.title()).isEqualTo("180灵石");
                assertThat(sku.itemConfigId()).isZero();
                assertThat(sku.countPerUnit()).isZero();
                assertThat(sku.currencyType()).isEqualTo(DiamondRechargeCatalog.CURRENCY_TYPE_DIAMOND);
                assertThat(sku.currencyAmount()).isEqualTo(180);
            });

            var order = db.store.create("10001", new MallApi.CreateOrder("buy-diamond-180-001", 1002, 1, "fixture-account", "1"));
            assertThat(order.amountMinor()).isEqualTo(1800);
            assertThat(order.currency()).isEqualTo("CNY");
            // 下单后改目录不影响已冻结的条款。
            db.jdbc.update("UPDATE commerce_sku_grant SET currency_amount=1 WHERE sku_id=1002");
            var grant = db.jdbc.queryForMap(
                    "SELECT item_config_id,count_per_unit,currency_type,currency_amount,title FROM commerce_order_grant WHERE order_sn=?", order.orderId());
            assertThat(((Number) grant.get("item_config_id")).intValue()).isZero();
            assertThat(((Number) grant.get("count_per_unit")).intValue()).isZero();
            assertThat(((Number) grant.get("currency_type")).intValue()).isEqualTo(1);
            assertThat(((Number) grant.get("currency_amount")).longValue()).isEqualTo(180);
            assertThat(grant.get("title")).isEqualTo("180灵石");
        }
    }

    @Test
    void 已有其他档位时只补缺的那一档_不覆写已有() {
        try (var db = new MallTestDatabase()) {
            var catalog = admin(db);
            for (var tier : DiamondRechargeCatalog.STANDARD_TIERS) {
                if (tier.skuId() != 1002) { catalog.create(ACTOR, tier.toCreateCommand()); }
            }
            assertThat(DiamondRechargeCatalog.seedMissing(catalog, ACTOR)).singleElement().satisfies(added -> {
                assertThat(added.skuId()).isEqualTo(1002);
                assertThat(added.skuCode()).isEqualTo("diamond_180");
                assertThat(added.priceMinor()).isEqualTo(1800);
                assertThat(added.currencyAmount()).isEqualTo(180);
            });
        }
    }
}
