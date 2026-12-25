package com.game.scene.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.BattleCurrencyGain;
import com.game.proto.BattleSettlementData;
import com.game.proto.CosmeticGiftTargetKind;
import com.game.proto.player_inbox.CosmeticGiftCreditPayload;
import com.game.proto.player_inbox.CosmeticGiftRefundPayload;
import com.game.proto.player_inbox.CosmeticGiftRevokePayload;
import com.game.proto.player_inbox.GmCurrencyGainPayload;
import com.game.proto.player_inbox.GmItemGainPayload;
import com.game.proto.player_inbox.PlayerInboxDomain;
import com.game.proto.player_inbox.PlayerInboxMessageType;
import com.game.scene.battle.BattleFixture;
import com.game.scene.inbox.InboxConsumers.Applied;
import com.game.scene.inbox.InboxConsumers.Deferred;
import com.game.scene.inbox.InboxConsumers.ExecResult;
import com.game.scene.inbox.InboxConsumers.Rejected;
import com.game.scene.inbox.InboxConsumers.VersionSkew;
import com.game.scene.player.Wallet;
import com.game.scene.world.ScenePlayer;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 生产执行器表：消费哪些域，以及载荷解不开、带新字段、币种不认识时各怎么收。 */
class InboxConsumersTest {

    private static final int GM = PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_GM_SANCTION_VALUE;
    private static final int BATTLE = PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_BATTLE_SETTLEMENT_VALUE;
    private static final int GIFT = PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_COSMETIC_GIFT_VALUE;

    private final BattleFixture f = new BattleFixture();
    private final ScenePlayer player = f.enter(11, 7001L);
    private final InboxConsumers consumers = InboxConsumers.production(f.currency, f.bags, f.battle, f.gifts);

    @Test
    void 三个域都有执行器_没装配赠礼服务的节点不消费赠礼域() {
        assertThat(consumers.selfCheck()).isNull();
        assertThat(consumers.consumerDomains()).containsExactly(GM, BATTLE, GIFT);
        assertThat(consumers.rule(GIFT).requiresOutOfBattle()).isTrue();
        assertThat(InboxConsumers.production(f.currency, f.bags, f.battle, null).consumerDomains()).containsExactly(GM, BATTLE);
    }

    /** GM 处置与赠礼的每一种载荷各来一份合法的。 */
    private static Map<PlayerInboxMessageType, ByteString> validPayloads() {
        int showcase = CosmeticGiftTargetKind.COSMETIC_GIFT_TARGET_SHOWCASE_VALUE;
        Map<PlayerInboxMessageType, ByteString> out = new LinkedHashMap<>();
        ByteString currency = GmCurrencyGainPayload.newBuilder().setCurrencyType(Wallet.GOLD).build().toByteString();
        ByteString item = GmItemGainPayload.newBuilder().setItemConfigId(10).build().toByteString();
        out.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_BLOCK_CURRENCY_GAIN, currency);
        out.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_UNBLOCK_CURRENCY_GAIN, currency);
        out.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_BLOCK_ITEM_GAIN, item);
        out.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_UNBLOCK_ITEM_GAIN, item);
        out.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_CREDIT, CosmeticGiftCreditPayload.newBuilder()
                .setGiftId(1).setSenderPlayerId(9001L).setTargetKind(showcase).setTargetIdU32(2).setPaidDiamond(80).build().toByteString());
        out.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_REFUND, CosmeticGiftRefundPayload.newBuilder()
                .setGiftId(2).setRecipientPlayerId(9001L).setRefundDiamond(80).build().toByteString());
        out.put(PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_REVOKE, CosmeticGiftRevokePayload.newBuilder()
                .setGiftId(1).setSenderPlayerId(9001L).setTargetKind(showcase).setTargetIdU32(2).build().toByteString());
        return out;
    }

    @Test
    void 带新字段按版本错位停下_解不开的拒收_都不改玩家() {
        ByteString newerField = UnknownFieldSet.newBuilder()
                .addField(900, UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build().toByteString();
        ByteString truncated = ByteString.copyFrom(new byte[] {0x0A, 0x7F});
        var before = BattleFixture.persistentState(player);
        validPayloads().forEach((type, payload) -> {
            assertThat(execute(type, payload.concat(newerField))).as("%s 带新字段", type)
                    .isEqualTo(new VersionSkew(InboxConsumers.PAYLOAD_INVALID));
            assertThat(execute(type, truncated)).as("%s 解不开", type).isEqualTo(new Rejected(InboxConsumers.PAYLOAD_INVALID));
        });
        assertThat(BattleFixture.persistentState(player)).isEqualTo(before);

        validPayloads().forEach((type, payload) -> assertThat(execute(type, payload)).as("%s 照常执行", type).isEqualTo(new Applied()));
        assertThat(player.wallet().balance(Wallet.DIAMOND)).isEqualTo(80);
    }

    @Test
    void 币种本版本不认识_是版本错位不是拒绝_否则这条处置永远不会执行() {
        ByteString unknownCurrency = GmCurrencyGainPayload.newBuilder().setCurrencyType(Wallet.TYPE_COUNT).build().toByteString();
        assertThat(execute(PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_BLOCK_CURRENCY_GAIN, unknownCurrency))
                .isEqualTo(new VersionSkew(InboxConsumers.PAYLOAD_INVALID));
        assertThat(execute(PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_BLOCK_ITEM_GAIN, ByteString.EMPTY))
                .isEqualTo(new Rejected(InboxConsumers.PAYLOAD_INVALID));
    }

    /** 同 C++ {@code CollectSettlementCurrencyGains}：不认识的币种停用本域；重复币种在任何版本上都是坏载荷，两样都有时按坏载荷延后。 */
    @Test
    void 战斗结算带不认识的币种按版本错位停下_重复币种整笔延后_都不改玩家() {
        f.battle.withInboxFailureHandler((p, failure) -> {
            throw failure;
        });
        BattleCurrencyGain unknown = BattleCurrencyGain.newBuilder().setCurrencyType(Wallet.TYPE_COUNT).setAmount(1).build();
        BattleCurrencyGain gold = BattleCurrencyGain.newBuilder().setCurrencyType(Wallet.GOLD).setAmount(5).build();
        BattleSettlementData.Builder settlement = BattleFixture.settlement(player.playerId(), 31, 0).addCurrencyGains(unknown).addCurrencyGains(gold);
        var before = BattleFixture.persistentState(player);

        assertThat(execute(PlayerInboxMessageType.PLAYER_INBOX_MSG_BATTLE_SETTLEMENT, settlement.build().toByteString()))
                .isEqualTo(new VersionSkew(InboxConsumers.PAYLOAD_INVALID));
        assertThat(execute(PlayerInboxMessageType.PLAYER_INBOX_MSG_BATTLE_SETTLEMENT, settlement.addCurrencyGains(gold).build().toByteString()))
                .isEqualTo(new Deferred(0, "deferred_currency"));
        assertThat(BattleFixture.persistentState(player)).isEqualTo(before);
    }

    private ExecResult execute(PlayerInboxMessageType type, ByteString payload) {
        int domain = InboxConsumers.typeSpec(type).getDomainValue();
        return consumers.executor(type.getNumber(), domain).execute(player, payload);
    }
}
