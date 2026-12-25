package com.game.inbox.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.inbox.InboxProperties;
import com.game.proto.player_inbox.PlayerInboxMessageType;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/** 入箱白名单：写错的名字、没开放的类型、只放一半的赠礼都拒启；随仓库发布的那份白名单与 mmorpg 相同。 */
class InboxEnqueueTypesTest {

    private static final String CREDIT = "PLAYER_INBOX_MSG_COSMETIC_GIFT_CREDIT";
    private static final String REFUND = "PLAYER_INBOX_MSG_COSMETIC_GIFT_REFUND";
    private static final String REVOKE = "PLAYER_INBOX_MSG_COSMETIC_GIFT_REVOKE";

    @Test
    void 赠礼到账必须连同退款与撤回一起放() {
        assertThat(InboxRegistry.parseEnqueueTypes(List.of(REVOKE, CREDIT, REFUND))).hasSize(3);
        refused(CREDIT);
        refused(CREDIT, REFUND);
        refused(CREDIT, REVOKE);
        assertThat(InboxRegistry.parseEnqueueTypes(List.of(REFUND, REVOKE))).as("停掉送礼之后仍要退得回、收得走").hasSize(2);
    }

    @Test
    void 未知名_重复_没开放的类型都拒绝() {
        assertThat(InboxRegistry.parseEnqueueTypes(null)).isEmpty();
        refused("PLAYER_INBOX_MSG_TYPO");
        refused("PLAYER_INBOX_MSG_UNSPECIFIED");
        refused("PLAYER_INBOX_MSG_GM_BLOCK_CURRENCY_GAIN", "PLAYER_INBOX_MSG_GM_BLOCK_CURRENCY_GAIN");
        refused("PLAYER_INBOX_MSG_GM_ATTACH_CURRENCY_DEBT");
    }

    private static void refused(String... names) {
        assertThatThrownBy(() -> InboxRegistry.parseEnqueueTypes(Arrays.asList(names))).as(Arrays.toString(names))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 仓库里的application_yaml放开战斗结算与赠礼三种_载荷留十四天() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        for (PropertySource<?> source : new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"))) {
            environment.getPropertySources().addLast(source);
        }
        InboxProperties properties = Binder.get(environment).bind("game.inbox", InboxProperties.class).get();
        assertThat(InboxRegistry.parseEnqueueTypes(properties.enqueueTypes())).containsExactlyInAnyOrder(
                PlayerInboxMessageType.PLAYER_INBOX_MSG_BATTLE_SETTLEMENT, PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_CREDIT,
                PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_REFUND, PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_REVOKE);
        assertThat(properties.terminalPayloadRetention()).isEqualTo(Duration.ofDays(14));
    }

    @Test
    void 载荷保留期只收零或一到三千六百五十天() {
        assertThat(retention(Duration.ZERO).terminalPayloadRetention()).isZero();
        assertThat(retention(Duration.ofDays(3650)).terminalPayloadRetention()).isEqualTo(Duration.ofDays(3650));
        for (Duration bad : List.of(Duration.ofDays(-1), Duration.ofHours(23), Duration.ofDays(3651))) {
            assertThatThrownBy(() -> retention(bad)).as(bad.toString()).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void 补发与读数的间隔只收五秒到十分钟() {
        assertThat(intervals(Duration.ofSeconds(5), Duration.ofMinutes(10)).gaugeInterval()).isEqualTo(Duration.ofMinutes(10));
        Duration ok = Duration.ofSeconds(30);
        for (Duration bad : List.of(Duration.ZERO, Duration.ofMillis(4999), Duration.ofSeconds(601))) {
            assertThatThrownBy(() -> intervals(bad, ok)).as("补发 " + bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> intervals(ok, bad)).as("读数 " + bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static InboxProperties retention(Duration retention) {
        return properties(Duration.ofSeconds(30), Duration.ofSeconds(60), retention);
    }

    private static InboxProperties intervals(Duration notifyResend, Duration gauge) {
        return properties(notifyResend, gauge, Duration.ofDays(14));
    }

    private static InboxProperties properties(Duration notifyResend, Duration gauge, Duration retention) {
        return new InboxProperties(List.of(), Duration.ofSeconds(3), 8, 1024, notifyResend, gauge, retention, Duration.ofSeconds(30));
    }
}
