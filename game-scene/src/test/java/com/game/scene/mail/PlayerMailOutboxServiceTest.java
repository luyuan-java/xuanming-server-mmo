package com.game.scene.mail;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.PlayerLeave;
import com.game.player.store.state.MailOutboxEntryState;
import com.game.player.store.state.PlayerState;
import com.game.proto.BattleItemEntry;
import com.game.proto.BattleSettlementData;
import com.game.proto.TipInfoMessage;
import com.game.proto.mail.SendMailRequest;
import com.game.proto.mail.SendMailResponse;
import com.game.scene.audit.AssetAudit;
import com.game.scene.battle.BattleFixture;
import com.game.scene.battle.BattleSettlementService.Outcome;
import com.game.scene.battle.BattleSettlementService.Result;
import com.game.scene.mail.PlayerMailOutboxService.MailSender;
import com.game.scene.mail.PlayerMailOutboxService.Verdict;
import com.game.scene.metrics.SceneBattleMetrics.SettlementResult;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerMailOutbox;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.ScenePlayer;
import com.game.table.CommonErrorTip.common_error;
import com.game.table.MailErrorTip.mail_error;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.stream.LongStream;
import org.apache.dubbo.rpc.StatusRpcException;
import org.apache.dubbo.rpc.TriRpcStatus;
import org.junit.jupiter.api.Test;

/** 待寄邮件：回包怎么归类、失败怎么退避与计数、战斗掉落改投邮件收不下时整笔延后且零副作用。 */
class PlayerMailOutboxServiceTest {

    private static final long OWNER = 1001;
    private static final int SESSION = 11;
    /** 不可叠加：一件占一格。 */
    private static final int SINGLE_SLOT_ITEM = 3;

    private final BattleFixture f = new BattleFixture();
    private final ScenePlayer player = f.enter(SESSION, OWNER);
    private final List<SendMailRequest> sent = new ArrayList<>();
    private CompletableFuture<SendMailResponse> nextReply;
    private final PlayerMailOutboxService outbox = service(request -> {
        sent.add(request);
        return nextReply;
    });

    @Test
    void 只认明确的回包_说成功却没给邮件号按结果未知() {
        assertThat(verdict(0, 9)).isEqualTo(Verdict.DELIVERED);
        assertThat(verdict(common_error.kSuccess_VALUE, 9)).isEqualTo(Verdict.DELIVERED);
        assertThat(verdict(0, 0)).isEqualTo(Verdict.UNKNOWN);
        assertThat(verdict(mail_error.kMailRecipientDeleted_VALUE, 0)).isEqualTo(Verdict.RECIPIENT_DELETED);
        assertThat(verdict(mail_error.kMailRecipientBoxFull_VALUE, 0)).isEqualTo(Verdict.BOX_FULL);
        for (int tip : new int[] {mail_error.kMailAttachmentInvalid_VALUE, mail_error.kMailRequestConflict_VALUE,
                common_error.kInvalidParameter_VALUE}) {
            assertThat(verdict(tip, 0)).as("tip %s", tip).isEqualTo(Verdict.MAIL_REJECTED);
        }
        for (int tip : new int[] {common_error.kServiceUnavailable_VALUE, common_error.kRateLimitExceeded_VALUE, 999_999}) {
            assertThat(verdict(tip, 0)).as("tip %s", tip).isEqualTo(Verdict.UNKNOWN);
        }
        assertThat(PlayerMailOutboxService.verdictOf(null, new TimeoutException())).isEqualTo(Verdict.UNKNOWN);
        assertThat(PlayerMailOutboxService.verdictOf(null, new CompletionException(notMySender()))).isEqualTo(Verdict.SIGNATURE_REJECTED);
    }

    @Test
    void 退避翻倍到封顶_明确拒收的间隔更长() {
        assertThat(delays(false, 8)).containsExactly(1_000, 2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000);
        assertThat(delays(true, 5)).containsExactly(30_000, 60_000, 120_000, 240_000, 300_000);
        assertThat(PlayerMailOutboxService.retryDelayMs(true, Integer.MAX_VALUE)).isEqualTo(300_000);
    }

    @Test
    void 没接上邮件服务_条目留着_按退避再试且每次都计卡住() {
        PlayerMailOutboxService unconfigured = service(null);
        owe(1);
        tick(unconfigured);
        tick(unconfigured);
        assertThat(stuck("no_sender")).isEqualTo(1);
        f.clock.advanceMillis(1_000);
        tick(unconfigured);
        assertThat(stuck("no_sender")).isEqualTo(2);
        assertThat(player.mailOutbox().size()).isEqualTo(1);
    }

    @Test
    void 重试不会自己好的才计卡住_邮箱满与结果未知不计_条目都留着() {
        owe(1);
        // 每次换一个新的服务：退避状态从头开始
        tick(service(request -> {
            throw new IllegalArgumentException("secret too short");
        }));
        assertThat(stuck("sign_failed")).isEqualTo(1);
        tick(service(request -> CompletableFuture.failedFuture(notMySender())));
        assertThat(stuck("signature_rejected")).isEqualTo(1);
        tick(service(request -> CompletableFuture.completedFuture(reply(mail_error.kMailAttachmentInvalid_VALUE, 0))));
        assertThat(stuck("mail_rejected")).isEqualTo(1);

        tick(service(request -> CompletableFuture.completedFuture(reply(mail_error.kMailRecipientBoxFull_VALUE, 0))));
        tick(service(request -> CompletableFuture.failedFuture(new TimeoutException())));
        tick(service(request -> CompletableFuture.completedFuture(reply(0, 0))));
        assertThat(stuck("no_sender") + stuck("sign_failed") + stuck("signature_rejected") + stuck("mail_rejected")).isEqualTo(3);
        assertThat(player.mailOutbox().size()).isEqualTo(1);
    }

    @Test
    void 结果未知按同一请求重寄_送达后删条目并请求存盘() {
        owe(1);
        nextReply = CompletableFuture.failedFuture(new TimeoutException());
        tick(outbox);
        tick(outbox);
        assertThat(sent).as("退避没到不重寄").hasSize(1);
        f.clock.advanceMillis(1_000);
        nextReply = CompletableFuture.completedFuture(reply(0, 9));
        tick(outbox);
        assertThat(sent).hasSize(2);
        assertThat(sent.get(1)).as("邮件按请求号和内容判重，两次必须一样").isEqualTo(sent.get(0));
        assertThat(sent.get(0).getExpireMs()).as("有效期由邮件服务从首次落库算起，攒久了也寄得出去").isZero();
        assertThat(player.mailOutbox().isEmpty()).isTrue();
        assertThat(f.repo.pendingProgress()).isEqualTo(1);
    }

    @Test
    void 没落盘就不寄_存盘一直失败时隔五秒才再请求一次() {
        player.mailOutbox().append(entry(1));
        nextReply = CompletableFuture.completedFuture(reply(0, 9));
        tick(outbox);
        assertThat(f.completeSaves(ProgressResult.FAILED)).isEqualTo(1);
        tick(outbox);
        assertThat(f.repo.pendingProgress()).isZero();
        f.clock.advanceMillis(5_000);
        tick(outbox);
        assertThat(sent).isEmpty();
        assertThat(f.completeSaves(ProgressResult.SAVED)).isEqualTo(1);
        tick(outbox);
        assertThat(sent).hasSize(1);
    }

    @Test
    void 送达时正在交出_条目留给下一个持有者() {
        owe(1);
        nextReply = new CompletableFuture<>();
        tick(outbox);
        f.freezeForHandOff(player);
        nextReply.complete(reply(0, 9));
        f.drain();
        assertThat(player.mailOutbox().size()).isEqualTo(1);
    }

    @Test
    void 离开本节点之后迟到的拒收不计() {
        owe(1);
        nextReply = new CompletableFuture<>();
        tick(outbox);
        f.world.onPlayerLeave(BattleFixture.LINK,
                PlayerLeave.newBuilder().setSessionId(SESSION).setPlayerId(OWNER).setVoluntary(true).build());
        tick(outbox);
        nextReply.complete(reply(mail_error.kMailAttachmentInvalid_VALUE, 0));
        f.drain();
        assertThat(stuck("mail_rejected")).isZero();
    }

    @Test
    void 待寄放不下整批掉落就一封都不收_备好了也还没写进玩家() {
        Map<Integer, Long> twoMails = Map.of(15, 5_000L);
        for (int i = 1; i < PlayerMailOutbox.MAX_ENTRIES; i++) {
            player.mailOutbox().append(entry(i));
        }
        assertThat(outbox.prepareBattleOverflow(player, 77, twoMails)).isNull();
        player.mailOutbox().remove(1);
        assertThat(outbox.prepareBattleOverflow(player, 77, twoMails)).hasSize(2);
        assertThat(player.mailOutbox().size()).isEqualTo(PlayerMailOutbox.MAX_ENTRIES - 2);
    }

    @Test
    void 两个包都满时邮件收不下就整笔延后零副作用_收得下才发银两并改投() {
        for (BagType type : List.of(BagType.INVENTORY, BagType.TEMPORARY)) {
            long cells = player.bags().bag(type).freeCells();
            assertThat(f.bags.addItems(player, type, Map.of(SINGLE_SLOT_ITEM, cells), AssetAudit.Reason.GM_GRANT, 0, "").ok()).isTrue();
        }
        BattleSettlementData settlement = BattleFixture.settlement(OWNER, 77, 10)
                .addItemsGained(BattleItemEntry.newBuilder().setItemTableId(SINGLE_SLOT_ITEM).setCount(1)).build();
        PlayerState before = BattleFixture.persistentState(player);
        Result bagFull = new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_BAG_FULL);

        f.settlements.withMailOutboxService(service(null));
        assertThat(f.settlements.apply(f.world, player, settlement)).as("发件没接上").isEqualTo(bagFull);
        f.settlements.withMailOutboxService(f.mailOutbox);
        f.outboxReqIdSeq.set(-1);
        assertThat(f.settlements.apply(f.world, player, settlement)).as("取不到请求号").isEqualTo(bagFull);
        assertThat(BattleFixture.persistentState(player)).isEqualTo(before);

        assertThat(f.settlements.apply(f.world, player, settlement).outcome()).isEqualTo(Outcome.APPLIED);
        assertThat(f.gold(player)).isEqualTo(10);
        assertThat(player.mailOutbox().entries()).singleElement()
                .satisfies(mail -> assertThat(mail.getItems(0).getConfigId()).isEqualTo(SINGLE_SLOT_ITEM));
    }

    private PlayerMailOutboxService service(MailSender sender) {
        return new PlayerMailOutboxService(sender, f.outboxReqIdSeq::incrementAndGet, f.clock, f.logic, f.sceneMetrics);
    }

    private static MailOutboxEntryState entry(long requestId) {
        return MailOutboxEntryState.newBuilder().setRequestId(requestId).setSource(PlayerMailOutbox.SOURCE_CRAFT_PROXY_FEE)
                .setRecipientPlayerId(2002).setTitle("t").setBody("b").build();
    }

    /** 欠一封已经落盘的信。 */
    private void owe(long requestId) {
        player.mailOutbox().append(entry(requestId));
        f.world.requestSave(player);
        f.completeSaves(ProgressResult.SAVED);
    }

    private void tick(PlayerMailOutboxService service) {
        service.tick(f.world);
        f.drain();
    }

    private double stuck(String reason) {
        return f.count("game.scene.mail.outbox.stuck", "reason", reason);
    }

    private static SendMailResponse reply(int tip, long mailId) {
        return SendMailResponse.newBuilder().setErrorMessage(TipInfoMessage.newBuilder().setId(tip)).setMailId(mailId).build();
    }

    private static Verdict verdict(int tip, long mailId) {
        return PlayerMailOutboxService.verdictOf(reply(tip, mailId), null);
    }

    /** 邮件服务不认这个发件方时，调用方收到的样子。 */
    private static StatusRpcException notMySender() {
        return TriRpcStatus.fromCode(TriRpcStatus.Code.UNAUTHENTICATED).asException();
    }

    private static long[] delays(boolean rejected, int count) {
        return LongStream.rangeClosed(1, count).map(n -> PlayerMailOutboxService.retryDelayMs(rejected, (int) n)).toArray();
    }
}
