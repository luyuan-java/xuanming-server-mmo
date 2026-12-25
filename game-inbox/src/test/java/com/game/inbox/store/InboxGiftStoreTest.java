package com.game.inbox.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.api.inbox.InboxCallContract;
import com.game.common.deadline.Deadline;
import com.game.common.inbox.InboxShards;
import com.game.common.player.SceneAdmissionAuthority;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.inbox.gate.ConsumerGate;
import com.game.inbox.metrics.InboxMetrics;
import com.game.inbox.notify.Notifier;
import com.game.inbox.registry.InboxRegistry;
import com.game.inbox.rules.InboxTips;
import com.game.inbox.store.InboxGiftStore.Action;
import com.game.inbox.store.InboxStore.EnqueueParams;
import com.game.inbox.store.InboxStore.EnqueueResult;
import com.game.proto.BattleSettlementData;
import com.game.proto.common.base.AdminApproval;
import com.game.proto.common.base.RoleAdmissionIdentity;
import com.game.proto.player_inbox.AckPlayerInboxRequest;
import com.game.proto.player_inbox.BattleSettlementInboxRequest;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxRequest;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxResponse;
import com.game.proto.player_inbox.CosmeticGiftCreditPayload;
import com.game.proto.player_inbox.CosmeticGiftRefundPayload;
import com.game.proto.player_inbox.CosmeticGiftRevokePayload;
import com.game.proto.player_inbox.FetchPlayerInboxRequest;
import com.game.proto.player_inbox.FetchPlayerInboxResponse;
import com.game.proto.player_inbox.GmCurrencyGainPayload;
import com.game.proto.player_inbox.PlayerInboxAckResult;
import com.game.proto.player_inbox.PlayerInboxDecisionReport;
import com.game.proto.player_inbox.PlayerInboxDomain;
import com.game.proto.player_inbox.PlayerInboxFinalizer;
import com.game.proto.player_inbox.PlayerInboxGiftRevokeState;
import com.game.proto.player_inbox.PlayerInboxItemState;
import com.game.proto.player_inbox.PlayerInboxMessageType;
import com.game.proto.player_inbox.PlayerInboxOutcome;
import com.game.proto.player_inbox.PlayerInboxProducerKind;
import com.game.proto.player_inbox.PlayerInboxVoidMode;
import com.game.proto.player_inbox.PlayerInboxVoidReason;
import com.game.proto.player_inbox.RevokeCosmeticGiftsRequest;
import com.game.proto.player_inbox.RevokeCosmeticGiftsResponse;
import com.game.proto.player_inbox.player_inbox_gift_ledger_row;
import com.game.proto.player_inbox.player_inbox_gift_refund_row;
import com.game.proto.player_inbox.player_inbox_item_row;
import com.game.table.AppearanceErrorTip;
import com.google.protobuf.ByteString;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 好友赠礼在收件箱里的整条链（H2，真实 SQL 与事务）：到账 / 退款 / 台账 / 撤回 / 删角收尾。送礼方 2 号、受赠方 1 号。 */
final class InboxGiftStoreTest {

    private static final long NOW = 1_761_000_000_000L;
    private static final long RECIPIENT = 1;
    private static final long SENDER = 2;
    private static final long PAID = 300;
    private static final String SECRET = "gift-inbox-test-only-at-least-32-characters";
    private static final int ALREADY_OWNED = AppearanceErrorTip.appearance_error.kCosmeticGiftTargetAlreadyOwned_VALUE;
    private static final PlayerInboxDomain GIFTS = PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_COSMETIC_GIFT;
    private static final PlayerInboxProducerKind SCENE = PlayerInboxProducerKind.PLAYER_INBOX_PRODUCER_SCENE;
    private static final PlayerInboxProducerKind REFUND = PlayerInboxProducerKind.PLAYER_INBOX_PRODUCER_INBOX_GIFT_REFUND;
    private static final PlayerInboxProducerKind REVOKE = PlayerInboxProducerKind.PLAYER_INBOX_PRODUCER_INBOX_GIFT_REVOKE;
    private static final PlayerInboxOutcome APPLIED = PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_APPLIED;
    private static final PlayerInboxOutcome REJECTED = PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_REJECTED;

    static final class Fixture implements AutoCloseable {
        final InboxRouteFenceTest.Fixture base = new InboxRouteFenceTest.Fixture(true);
        final AtomicLong clock = new AtomicLong(NOW);
        final Set<PlayerInboxMessageType> allowed = Set.of(PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_CREDIT,
                PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_REFUND, PlayerInboxMessageType.PLAYER_INBOX_MSG_COSMETIC_GIFT_REVOKE,
                PlayerInboxMessageType.PLAYER_INBOX_MSG_BATTLE_SETTLEMENT, PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_BLOCK_CURRENCY_GAIN);
        final InboxMetrics metrics;
        final InboxStore store;
        final InboxGiftStore gifts;
        final InboxRolePurge purge;

        Fixture() throws Exception {
            metrics = new InboxMetrics(base.metrics);
            store = store(allowed);
            gifts = new InboxGiftStore(base.jdbc, store, allowed, metrics, clock::get);
            purge = new InboxRolePurge(base.jdbc, clock::get);
            base.sql("INSERT INTO player VALUES(" + SENDER + ",7,0,'sender-owner',1,1,0)");
            for (long player : new long[] {RECIPIENT, SENDER}) {
                try (var c = base.source.getConnection(); var q = c.prepareStatement(
                        "INSERT INTO player_final_save VALUES(" + player + ",1,'gift-scene',1,1,'OPEN',?)")) {
                    q.setBytes(1, SceneAdmissionAuthority.original(identity(player)));
                    q.executeUpdate();
                }
            }
        }

        InboxStore store(Set<PlayerInboxMessageType> types) {
            return new InboxStore(base.jdbc, InboxRegistry.load(), types, new JdbcPlayerTables(base.jdbc), ConsumerGate.ALWAYS_OPEN, Notifier.NONE,
                    metrics, clock::get, new ServiceCallSignatures(Map.of(InboxCallContract.CALLER, SECRET), clock::get));
        }

        CosmeticGiftCreditInboxResponse credit(long gift) throws SQLException {
            return store.enqueueCosmeticGiftCredit(budget(), creditRequest(gift, clock.get()));
        }

        player_inbox_item_row item(long player, PlayerInboxProducerKind producer, long gift) throws SQLException {
            return base.jdbc.read(budget(), s -> InboxStore.readItemByRequest(s, InboxShards.rowShard(player), player, producer, gift));
        }

        FetchPlayerInboxResponse fetch(long player, PlayerInboxDomain domain) throws SQLException {
            var request = FetchPlayerInboxRequest.newBuilder().setPlayerId(player).setDomain(domain).setOwnerEpoch(1).setCorrelationId(1)
                    .setSceneNodeId(5).setAdmission(identity(player)).build();
            return store.fetch(budget(), sign(InboxCallContract.FETCH, request), "fixture");
        }

        /** 拉取并把这一条终结掉（scene 落盘后的确认）。 */
        void finish(long player, PlayerInboxProducerKind producer, long gift, PlayerInboxOutcome outcome, int reason) throws SQLException {
            fetch(player, GIFTS);
            var report = PlayerInboxDecisionReport.newBuilder().setSeq(item(player, producer, gift).getSeq()).setRequestId(gift).setOutcome(outcome)
                    .setReason(reason);
            var request = AckPlayerInboxRequest.newBuilder().setPlayerId(player).setDomain(GIFTS).setOwnerEpoch(1).setCorrelationId(2)
                    .setSceneNodeId(5).setAdmission(identity(player)).addDecisions(report).build();
            assertThat(store.ack(budget(), sign(InboxCallContract.ACK, request), "fixture").getResults(0).getResult())
                    .isEqualTo(PlayerInboxAckResult.PLAYER_INBOX_ACK_FINALIZED);
        }

        private <T extends com.google.protobuf.Message> T sign(String method, T request) {
            return ServiceCallSignatures.sign(method, request, InboxCallContract.CALLER, SECRET, clock.get());
        }

        List<player_inbox_gift_refund_row> dueRefunds() throws SQLException {
            return gifts.dueRefunds(InboxShards.rowShard(SENDER), clock.get());
        }

        List<player_inbox_gift_ledger_row> dueRevokes() throws SQLException {
            return gifts.dueRevokes(InboxShards.rowShard(SENDER), clock.get());
        }

        long count(String from) throws SQLException {
            return base.jdbc.read(budget(), s -> s.count("SELECT COUNT(*) FROM " + from));
        }

        double counter(String name, String... tags) {
            return base.metrics.counter(name, tags).count();
        }

        /** 演练拿摘要，再按它发起。 */
        RevokeCosmeticGiftsResponse revoke(long requestId, Long... giftIds) throws SQLException {
            String digest = gifts.revokeCosmeticGifts(budget(), RevokeCosmeticGiftsRequest.newBuilder().setSenderPlayerId(SENDER).setDryRun(true)
                    .addAllGiftIds(Arrays.asList(giftIds)).build(), "ops").getPlanDigest();
            return gifts.revokeCosmeticGifts(budget(), initiate(requestId, digest).addAllGiftIds(Arrays.asList(giftIds)).build(), "ops");
        }

        @Override
        public void close() throws SQLException {
            base.close();
        }
    }

    private static Deadline budget() {
        return Deadline.after(3000);
    }

    private static RoleAdmissionIdentity identity(long player) {
        return RoleAdmissionIdentity.newBuilder().setPlayerId(player).setOwnerRevision(1).setOwnerEpoch(1).setGeneration(1)
                .setSceneInstanceId("gift-scene").setSceneNodeId("5").setSceneId(101).setZoneId(7).setSessionId(19).setLoginGeneration(13).build();
    }

    private static CosmeticGiftCreditPayload.Builder payload(long gift) {
        return CosmeticGiftCreditPayload.newBuilder().setGiftId(gift).setSenderPlayerId(SENDER).setSenderName("送礼人").setTargetKind(2)
                .setTargetIdU32(1001).setTargetIdStr("fox").setPaidDiamond(PAID);
    }

    private static CosmeticGiftCreditInboxRequest creditRequest(long gift, long issuedAtMs) {
        return CosmeticGiftCreditInboxRequest.newBuilder().setRecipientPlayerId(RECIPIENT).setIssuedAtMs(issuedAtMs)
                .setCreditPayload(payload(gift).build().toByteString()).build();
    }

    private static RevokeCosmeticGiftsRequest.Builder initiate(long requestId, String digest) {
        return RevokeCosmeticGiftsRequest.newBuilder().setSenderPlayerId(SENDER).setRequestId(requestId).setExpectedPlanDigest(digest)
                .setReason("工单 77：渠道拒付").setOperator("gm-a").setApproval(AdminApproval.newBuilder().setApprover("gm-b"));
    }

    // ================================================================ 到账

    @Test
    void 到账按礼单号只入箱一次_内容不同是冲突_解不开的载荷不入箱() throws Exception {
        try (var f = new Fixture()) {
            var first = f.credit(701);
            assertThat(first.getErrorMessage().getId()).isZero();
            assertThat(first.getCreated()).isTrue();
            assertThat(first.getGiftId()).isEqualTo(701);
            assertThat(first.getState()).isEqualTo(PlayerInboxItemState.PLAYER_INBOX_ITEM_PENDING);

            var again = f.credit(701);
            assertThat(again.getCreated()).isFalse();
            assertThat(again.getSeq()).isEqualTo(first.getSeq());

            var changed = f.store.enqueueCosmeticGiftCredit(budget(), creditRequest(701, NOW).toBuilder()
                    .setCreditPayload(payload(701).setPaidDiamond(PAID + 1).build().toByteString()).build());
            assertThat(changed.getErrorMessage().getId()).isEqualTo(InboxTips.IDEMPOTENCY_CONFLICT);

            for (ByteString broken : List.of(ByteString.copyFrom(new byte[] {(byte) 0xff}), ByteString.EMPTY)) {
                assertThat(f.store.enqueueCosmeticGiftCredit(budget(), creditRequest(702, NOW).toBuilder().setCreditPayload(broken).build())
                        .getErrorMessage().getId()).isEqualTo(InboxTips.PAYLOAD_INVALID);
            }
            assertThat(f.count("player_inbox_item")).isEqualTo(1);
            assertThat(f.count("player_inbox_gift_ledger WHERE sender_player_id=2 AND gift_id=701 AND recipient_player_id=1 AND paid_diamond=300"
                    + " AND revoke_state=0 AND credit_issued_at_ms=" + NOW)).isEqualTo(1);
        }
    }

    @Test
    void 赠礼类型没放进白名单时不入箱_也不记台账() throws Exception {
        try (var f = new Fixture()) {
            assertThat(f.store(Set.of()).enqueueCosmeticGiftCredit(budget(), creditRequest(701, NOW)).getErrorMessage().getId())
                    .isEqualTo(InboxTips.DISABLED);
            assertThat(f.count("player_inbox_item")).isZero();
            assertThat(f.count("player_inbox_gift_ledger")).isZero();
        }
    }

    @Test
    void 受赠方换主之后重投_照旧收据答_一行不写() throws Exception {
        try (var f = new Fixture()) {
            var first = f.credit(701);
            f.base.sql("UPDATE player SET account='next-owner',owner_revision=2,owner_epoch=2 WHERE player_id=1");
            f.clock.addAndGet(TimeUnit.DAYS.toMillis(10));
            var before = f.item(RECIPIENT, SCENE, 701);

            var again = f.store.enqueueCosmeticGiftCredit(budget(), creditRequest(701, NOW));
            assertThat(again.getCreated()).isFalse();
            assertThat(again.getSeq()).isEqualTo(first.getSeq());
            assertThat(again.getState()).isEqualTo(PlayerInboxItemState.PLAYER_INBOX_ITEM_PENDING);
            assertThat(f.store.enqueueCosmeticGiftCredit(budget(), creditRequest(701, NOW + 1)).getErrorMessage().getId())
                    .isEqualTo(InboxTips.IDEMPOTENCY_CONFLICT);
            assertThat(f.item(RECIPIENT, SCENE, 701)).isEqualTo(before);
            assertThat(f.count("player_inbox_item")).isEqualTo(1);
        }
    }

    // ================================================================ 退款

    @Test
    void 对方已拥有_同事务记退款_只退给送礼方一次() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            f.finish(RECIPIENT, SCENE, 701, REJECTED, ALREADY_OWNED);
            var owed = f.dueRefunds();
            assertThat(owed).hasSize(1);
            assertThat(owed.getFirst().getRefundDiamond()).isEqualTo(PAID);
            assertThat(owed.getFirst().getReason()).isEqualTo("recipient_already_owned");

            assertThat(f.gifts.relayRefund(owed.getFirst())).isEqualTo("delivered");
            assertThat(f.count("player_inbox_gift_refund")).isZero();
            var refund = f.item(SENDER, REFUND, 701);
            assertThat(CosmeticGiftRefundPayload.parseFrom(refund.getPayload())).isEqualTo(CosmeticGiftRefundPayload.newBuilder().setGiftId(701)
                    .setRecipientPlayerId(RECIPIENT).setRefundDiamond(PAID).setReason("recipient_already_owned").build());

            // 落定那一步没写成（换届、断线）：行还在，重投得 DUPLICATE，送礼方仍只有一份退款
            assertThat(f.gifts.relayRefund(owed.getFirst())).isEqualTo("duplicate");
            assertThat(f.count("player_inbox_item WHERE player_id=2")).isEqualTo(1);
        }
    }

    @Test
    void 收下与结局未知都不退款_没付灵石的赠礼被拒也不退() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            f.finish(RECIPIENT, SCENE, 701, APPLIED, 0);
            f.credit(702);
            f.finish(RECIPIENT, SCENE, 702, PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_UNKNOWN, 0);
            f.store.enqueueCosmeticGiftCredit(budget(), creditRequest(703, NOW).toBuilder()
                    .setCreditPayload(payload(703).setPaidDiamond(0).build().toByteString()).build());
            f.finish(RECIPIENT, SCENE, 703, REJECTED, 33019);
            assertThat(f.count("player_inbox_gift_refund")).isZero();
            assertThat(f.count("player_inbox_gift_ledger WHERE gift_id=703")).isZero();
        }
    }

    @Test
    void 退款投不进就退避重试_送礼方封存期间保留_解封后送达() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            f.finish(RECIPIENT, SCENE, 701, REJECTED, 33019);
            f.base.sql("UPDATE player SET trade_listing_id=9 WHERE player_id=2");
            assertThat(f.gifts.relayRefund(f.dueRefunds().getFirst())).isEqualTo("role_unverified");
            assertThat(f.dueRefunds()).isEmpty();
            f.clock.addAndGet(2_000);
            var retried = f.dueRefunds().getFirst();
            assertThat(retried.getAttempts()).isEqualTo(1);
            assertThat(retried.getReason()).isEqualTo("recipient_grant_rejected");
            assertThat(retried.getIssuedAtMs()).isEqualTo(NOW);

            f.base.sql("UPDATE player SET trade_listing_id=0 WHERE player_id=2");
            assertThat(f.gifts.relayRefund(retried)).isEqualTo("delivered");
            assertThat(f.count("player_inbox_gift_refund")).isZero();
        }
    }

    @Test
    void 欠了七天以上的退款换签发时刻再投_送礼方删角则销账() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            f.finish(RECIPIENT, SCENE, 701, REJECTED, 33019);
            f.clock.addAndGet(TimeUnit.DAYS.toMillis(7) + 1);
            assertThat(f.gifts.relayRefund(f.dueRefunds().getFirst())).isEqualTo("reissued");
            assertThat(f.item(SENDER, REFUND, 701)).isNull();
            assertThat(f.dueRefunds().getFirst().getIssuedAtMs()).isEqualTo(f.clock.get());
            assertThat(f.gifts.relayRefund(f.dueRefunds().getFirst())).isEqualTo("delivered");

            f.credit(702);
            f.finish(RECIPIENT, SCENE, 702, REJECTED, 33019);
            f.base.sql("DELETE FROM player WHERE player_id=2");
            assertThat(f.gifts.relayRefund(f.dueRefunds().getFirst())).isEqualTo("sender_removed");
            assertThat(f.count("player_inbox_gift_refund")).isZero();
        }
    }

    @Test
    void scene拒收退款条目_没有下一步会补上_计数留给人工() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            f.finish(RECIPIENT, SCENE, 701, REJECTED, 33019);
            assertThat(f.counter("game.inbox.gift.item.rejected.by.scene", "type", "cosmetic_gift_refund")).isZero();
            f.gifts.relayRefund(f.dueRefunds().getFirst());
            f.finish(SENDER, REFUND, 701, REJECTED, InboxTips.PAYLOAD_INVALID);
            assertThat(f.counter("game.inbox.gift.item.rejected.by.scene", "type", "cosmetic_gift_refund")).isEqualTo(1);
            assertThat(f.count("player_inbox_gift_refund")).isZero();
        }
    }

    @Test
    void 赠礼域不能作废() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            var admin = new InboxAdminStore(f.base.jdbc, InboxRegistry.load(), new JdbcPlayerTables(f.base.jdbc), f.metrics, f.clock::get);
            for (var mode : List.of(PlayerInboxVoidMode.PLAYER_INBOX_VOID_MODE_NORMAL, PlayerInboxVoidMode.PLAYER_INBOX_VOID_MODE_FORCE_MISMATCH)) {
                assertThat(admin.voidItem(budget(), new InboxAdminStore.VoidParams(RECIPIENT, GIFTS, f.item(RECIPIENT, SCENE, 701).getSeq(),
                        PlayerInboxVoidReason.PLAYER_INBOX_VOID_CANCELLED, "gm-a", "note", "ops", mode, AdminApproval.getDefaultInstance()))
                        .getErrorMessage().getId()).isEqualTo(InboxTips.ITEM_STATE_CONFLICT);
            }
            assertThat(f.item(RECIPIENT, SCENE, 701).getState()).isEqualTo(InboxSql.PENDING);
        }
    }

    // ================================================================ 撤回

    @Test
    void 撤回等到账收下才投_投出后台账离开已发起() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            var dry = f.gifts.revokeCosmeticGifts(budget(), RevokeCosmeticGiftsRequest.newBuilder().setSenderPlayerId(SENDER).setDryRun(true).build(), "ops");
            assertThat(dry.getPlannedGiftIdsList()).containsExactly(701L);
            assertThat(dry.getGifts(0).getCreditState()).isEqualTo(PlayerInboxItemState.PLAYER_INBOX_ITEM_PENDING);
            assertThat(f.count("player_inbox_gift_ledger WHERE revoke_state<>0")).isZero();

            assertThat(f.revoke(900).getNewlyRequested()).isEqualTo(1);
            assertThat(f.gifts.relayRevoke(f.dueRevokes().getFirst())).isEqualTo("waiting_credit");
            assertThat(f.dueRevokes()).isEmpty();
            assertThat(f.item(RECIPIENT, REVOKE, 701)).isNull();

            f.finish(RECIPIENT, SCENE, 701, APPLIED, 0);
            f.clock.addAndGet(2_000);
            var row = f.dueRevokes().getFirst();
            assertThat(f.gifts.relayRevoke(row)).isEqualTo("delivered");
            var item = f.item(RECIPIENT, REVOKE, 701);
            assertThat(CosmeticGiftRevokePayload.parseFrom(item.getPayload())).isEqualTo(CosmeticGiftRevokePayload.newBuilder().setGiftId(701)
                    .setSenderPlayerId(SENDER).setTargetKind(2).setTargetIdU32(1001).setTargetIdStr("fox").setReason("payment_reversed").build());
            assertThat(item.getOperatorName()).isEqualTo("gm-a");
            assertThat(f.dueRevokes()).isEmpty();
            assertThat(f.count("player_inbox_gift_ledger WHERE gift_id=701 AND revoke_state=" + PlayerInboxGiftRevokeState.PLAYER_INBOX_GIFT_REVOKE_ISSUED_VALUE
                    + " AND revoke_approver='gm-b' AND revoke_settled_ms=" + f.clock.get())).isEqualTo(1);
            assertThat(f.gifts.relayRevoke(row)).as("换届前后重叠执行只有一份撤回").isEqualTo("duplicate");
            assertThat(f.count("player_inbox_item WHERE player_id=1")).isEqualTo(2);
        }
    }

    @Test
    void 被拒收的礼不用撤_收据缺失转人工() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            f.credit(702);
            f.finish(RECIPIENT, SCENE, 701, REJECTED, ALREADY_OWNED);
            f.revoke(900);
            f.base.sql("DELETE FROM player_inbox_item WHERE request_id=702");
            for (var row : f.dueRevokes()) {
                assertThat(f.gifts.relayRevoke(row)).isEqualTo(row.getGiftId() == 701 ? "not_needed" : "credit_missing");
            }
            assertThat(f.count("player_inbox_gift_ledger WHERE gift_id=701 AND revoke_state="
                    + PlayerInboxGiftRevokeState.PLAYER_INBOX_GIFT_REVOKE_NOT_NEEDED_VALUE)).isEqualTo(1);
            assertThat(f.count("player_inbox_gift_ledger WHERE gift_id=702 AND revoke_state="
                    + PlayerInboxGiftRevokeState.PLAYER_INBOX_GIFT_REVOKE_MANUAL_VALUE)).isEqualTo(1);
        }
    }

    @Test
    void 发起之后又送的礼进不了旧请求号_重放不改行_同号换范围是冲突() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            var first = f.revoke(900);
            f.clock.addAndGet(1_000);
            f.credit(702);

            var replay = f.gifts.revokeCosmeticGifts(budget(), initiate(900, first.getPlanDigest()).build(), "ops");
            assertThat(replay.getErrorMessage().getId()).isZero();
            assertThat(replay.getNewlyRequested()).isZero();
            assertThat(replay.getPlannedGiftIdsList()).containsExactly(701L);

            String other = InboxGiftStore.planDigest(SENDER, List.of(702L));
            var conflict = f.gifts.revokeCosmeticGifts(budget(), initiate(900, other).addGiftIds(702).build(), "ops");
            assertThat(conflict.getErrorMessage().getId()).isEqualTo(InboxTips.ITEM_STATE_CONFLICT);
            assertThat(conflict.getPlanDigest()).isEqualTo(first.getPlanDigest());
            assertThat(f.count("player_inbox_gift_ledger WHERE gift_id=702 AND revoke_state=0")).isEqualTo(1);

            // 演练之后又送了一张：摘要对不上，不发起
            assertThat(f.gifts.revokeCosmeticGifts(budget(), initiate(901, first.getPlanDigest()).build(), "ops").getErrorMessage().getId())
                    .isEqualTo(InboxTips.ITEM_STATE_CONFLICT);
            assertThat(f.revoke(902).getPlannedGiftIdsList()).containsExactly(702L);
            assertThat(f.revoke(903).getErrorMessage().getId()).as("一张可撤的都没有").isEqualTo(InboxTips.INVALID_PARAMETER);
        }
    }

    @Test
    void 同号并发发起只标一次() throws Exception {
        try (var f = new Fixture(); var threads = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            f.credit(701);
            String digest = InboxGiftStore.planDigest(SENDER, List.of(701L));
            java.util.concurrent.Callable<RevokeCosmeticGiftsResponse> call =
                    () -> f.gifts.revokeCosmeticGifts(budget(), initiate(900, digest).build(), "ops");
            int requested = 0;
            for (var done : threads.invokeAll(List.of(call, call))) {
                assertThat(done.get().getErrorMessage().getId()).isZero();
                requested += done.get().getNewlyRequested();
            }
            assertThat(requested).isEqualTo(1);
        }
    }

    @Test
    void 撤回请求的字段与开关() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            String digest = InboxGiftStore.planDigest(SENDER, List.of(701L));
            for (var bad : List.of(initiate(0, digest), initiate(900, ""), initiate(900, digest).setSenderPlayerId(0), initiate(900, digest).addGiftIds(0),
                    initiate(900, digest).setIssuedSinceMs(NOW).setIssuedUntilMs(NOW - 1))) {
                assertThat(f.gifts.revokeCosmeticGifts(budget(), bad.build(), "ops").getErrorMessage().getId()).isEqualTo(InboxTips.INVALID_PARAMETER);
            }
            assertThat(f.gifts.revokeCosmeticGifts(budget(), initiate(900, digest).setReason("").build(), "ops").getErrorMessage().getId()).isNotZero();
            assertThat(new InboxGiftStore(f.base.jdbc, f.store, Set.of(), f.metrics, f.clock::get)
                    .revokeCosmeticGifts(budget(), initiate(900, digest).build(), "ops").getErrorMessage().getId()).isEqualTo(InboxTips.DISABLED);
            var outside = f.gifts.revokeCosmeticGifts(budget(), RevokeCosmeticGiftsRequest.newBuilder().setSenderPlayerId(SENDER).setDryRun(true)
                    .setIssuedSinceMs(NOW + 1).build(), "ops");
            assertThat(outside.getGiftsCount()).isZero();
            assertThat(f.count("player_inbox_gift_ledger WHERE revoke_state<>0")).isZero();
        }
    }

    @Test
    void 计划摘要与退避() {
        // 期望值由独立脚本按「前缀 ‖ 送礼方 ‖ 各礼单号（大端 8 字节）」算出
        assertThat(InboxGiftStore.planDigest(2, List.of(701L, 702L))).isEqualTo("868f18e8a38005d13bdcb49a15bcb453a46f009b3c32d279447c348fefaf28f7");
        assertThat(InboxGiftStore.planDigest(2, List.of())).isEqualTo("a3d0cb6aad7aa15d5b07c3275d9010f4fd737cc5e7441f4c18b951182b9d3316");
        assertThat(new int[] {0, 1, 7, 8, 1000, -1}).satisfies(attempts -> assertThat(Arrays.stream(attempts).mapToLong(InboxGiftStore::backoffMs))
                .containsExactly(2_000L, 4_000L, 256_000L, 300_000L, 300_000L, 300_000L));
    }

    @Test
    void 投递结局的处置() {
        long week = TimeUnit.DAYS.toMillis(7);
        assertThat(decide(new EnqueueResult(0, 1, true, null), NOW)).isEqualTo(new InboxGiftStore.Relay(Action.SETTLE, "delivered", false));
        assertThat(decide(new EnqueueResult(0, 1, false, null), NOW)).isEqualTo(new InboxGiftStore.Relay(Action.SETTLE, "duplicate", false));
        assertThat(decide(EnqueueResult.reject(InboxTips.ROLE_REMOVED), NOW)).isEqualTo(new InboxGiftStore.Relay(Action.SETTLE, "gone", false));
        assertThat(decide(EnqueueResult.reject(InboxTips.IDEMPOTENCY_CONFLICT), NOW)).isEqualTo(new InboxGiftStore.Relay(Action.SETTLE, "conflict", true));
        assertThat(decide(EnqueueResult.reject(InboxTips.ISSUED_OUT_OF_WINDOW), NOW - week - 1))
                .isEqualTo(new InboxGiftStore.Relay(Action.REISSUE, "reissued", false));
        assertThat(decide(EnqueueResult.reject(InboxTips.ISSUED_OUT_OF_WINDOW), NOW + week)).as("签发在未来：等时钟追上，不换时刻")
                .isEqualTo(new InboxGiftStore.Relay(Action.RETRY, "rejected", true));
        assertThat(decide(EnqueueResult.reject(InboxTips.FULL), NOW)).isEqualTo(new InboxGiftStore.Relay(Action.RETRY, "full", false));
        assertThat(decide(EnqueueResult.reject(InboxTips.STORE_UNAVAILABLE), NOW)).isEqualTo(new InboxGiftStore.Relay(Action.RETRY, "error", false));
        assertThat(decide(EnqueueResult.reject(InboxTips.DISABLED), NOW)).isEqualTo(new InboxGiftStore.Relay(Action.RETRY, "rejected", true));
        assertThat(InboxGiftStore.decide(null, new SQLException("断线"), "gone", NOW, NOW)).isEqualTo(new InboxGiftStore.Relay(Action.RETRY, "error", false));
    }

    private static InboxGiftStore.Relay decide(EnqueueResult enqueued, long issuedAtMs) {
        return InboxGiftStore.decide(enqueued, null, "gone", issuedAtMs, NOW);
    }

    // ================================================================ 删角收尾

    @Test
    void 角色还在时收尾一行不动() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            assertThatThrownBy(() -> f.purge.purge(budget(), RECIPIENT)).isInstanceOf(IllegalStateException.class);
            assertThat(f.item(RECIPIENT, SCENE, 701).getState()).isEqualTo(InboxSql.PENDING);
            assertThat(f.count("player_inbox_stream WHERE player_id=1")).isEqualTo(2);
        }
    }

    @Test
    void 受赠方删角_没送到的礼退给送礼方_收据永久留着_个人内容清空() throws Exception {
        try (var f = new Fixture()) {
            f.credit(701);
            f.credit(702);
            f.credit(703);
            f.finish(RECIPIENT, SCENE, 703, APPLIED, 0);
            f.store.enqueue(budget(), new EnqueueParams(RECIPIENT, PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_BLOCK_CURRENCY_GAIN,
                    PlayerInboxProducerKind.PLAYER_INBOX_PRODUCER_GM, 55, NOW, GmCurrencyGainPayload.newBuilder().setCurrencyType(1).build().toByteArray(),
                    "gm-a", "理由", null));
            f.base.sql("DELETE FROM player WHERE player_id=1");

            assertThat(f.purge.purge(budget(), RECIPIENT, 1, 100)).as("一批作废满了，还有剩").isTrue();
            assertThat(f.purge.purge(budget(), RECIPIENT, 100, 100)).isFalse();
            assertThat(f.purge.purge(budget(), RECIPIENT)).as("重复调用幂等").isFalse();

            for (long gift : new long[] {701, 702}) {
                var row = f.item(RECIPIENT, SCENE, gift);
                assertThat(row.getState()).isEqualTo(PlayerInboxItemState.PLAYER_INBOX_ITEM_VOIDED_VALUE);
                assertThat(row.getFinalizedBy()).isEqualTo(PlayerInboxFinalizer.PLAYER_INBOX_FINALIZER_ROLE_REMOVAL_VALUE);
                assertThat(row.getPayload().isEmpty()).isTrue();
                assertThat(row.getOwnerAccount()).isEmpty();
            }
            assertThat(f.item(RECIPIENT, SCENE, 703).getState()).isEqualTo(PlayerInboxItemState.PLAYER_INBOX_ITEM_APPLIED_VALUE);
            assertThat(f.count("player_inbox_item WHERE player_id=1 AND (note<>'' OR operator_name<>'')")).isZero();
            assertThat(f.count("player_inbox_stream WHERE player_id=1")).isZero();
            assertThat(f.dueRefunds()).extracting(player_inbox_gift_refund_row::getGiftId).containsExactlyInAnyOrder(701L, 702L);
            assertThat(f.dueRefunds()).allMatch(row -> row.getReason().equals("recipient_removed") && row.getRefundDiamond() == PAID);

            // 送礼方的重投按收据答，不会再投一次、也不会让送礼方自己再退一次；没有收据的回「角色已删除」
            var again = f.credit(701);
            assertThat(again.getErrorMessage().getId()).isZero();
            assertThat(again.getState()).isEqualTo(PlayerInboxItemState.PLAYER_INBOX_ITEM_VOIDED);
            assertThat(f.credit(709).getErrorMessage().getId()).isEqualTo(InboxTips.ROLE_REMOVED);
            var gm = f.store.enqueue(budget(), new EnqueueParams(RECIPIENT, PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_BLOCK_CURRENCY_GAIN,
                    PlayerInboxProducerKind.PLAYER_INBOX_PRODUCER_GM, 56, NOW, new byte[0], "gm-a", "", null));
            assertThat(gm.tip()).isEqualTo(InboxTips.PLAYER_NOT_FOUND);

            f.revoke(900);
            for (var row : f.dueRevokes()) {
                assertThat(f.gifts.relayRevoke(row)).isEqualTo(row.getGiftId() == 703 ? "recipient_removed" : "not_needed");
            }
        }
    }

    @Test
    void 删角之后战斗原件按永久收据答() throws Exception {
        try (var f = new Fixture()) {
            var original = battle(91);
            var first = f.store.battleSettlement(budget(), original, true);
            f.base.sql("DELETE FROM player WHERE player_id=1");
            assertThat(f.store.battleSettlement(budget(), original, false).getState()).as("收尾之前").isEqualTo(PlayerInboxItemState.PLAYER_INBOX_ITEM_PENDING);
            assertThat(f.purge.purge(budget(), RECIPIENT)).isFalse();

            for (boolean enqueue : new boolean[] {true, false}) {
                var answer = f.store.battleSettlement(budget(), original, enqueue);
                assertThat(answer.getState()).isEqualTo(PlayerInboxItemState.PLAYER_INBOX_ITEM_VOIDED);
                assertThat(answer.getSeq()).isEqualTo(first.getSeq());
                assertThat(answer.getErrorMessage().getId()).isZero();
                var unknown = f.store.battleSettlement(budget(), battle(92), enqueue);
                assertThat(unknown.getErrorMessage().getId()).isEqualTo(InboxTips.ROLE_REMOVED);
                assertThat(unknown.getContentSha256().isEmpty()).isFalse();
                assertThatThrownBy(() -> f.store.battleSettlement(budget(), original.toBuilder().setExpectedOwnerRevision(2).build(), enqueue))
                        .isInstanceOf(SecurityException.class);
            }
            assertThat(f.count("player_inbox_item WHERE player_id=1")).isEqualTo(1);
        }
    }

    private static BattleSettlementInboxRequest battle(long battle) {
        return BattleSettlementInboxRequest.newBuilder().setPlayerId(RECIPIENT).setBattleId(battle).setExpectedOwnerAccount("fixture-owner")
                .setExpectedOwnerRevision(1).setIssuedAtMs(NOW).setSettlementPayload(BattleSettlementData.newBuilder().setBattleId(battle)
                        .setPlayerId(RECIPIENT).setOutcomeValue(1).build().toByteString()).build();
    }
}
