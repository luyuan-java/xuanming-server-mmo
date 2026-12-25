package com.game.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.game.api.proto.AssetOpResponse;
import com.game.api.proto.AssetOutcome;
import com.game.common.workshard.WorkShard;
import com.game.discovery.asset.PendingClass;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.mail.MailStore.OpKey;
import com.game.mail.MailStore.PendingGroup;
import com.game.mail.MailStore.Swept;
import com.game.proto.common.base.AdminApproval;
import com.game.proto.mail.ListMailsRequest;
import com.game.proto.mail.ListMailsResponse;
import com.game.proto.mail.MailAttachments;
import com.game.proto.mail.MailCurrency;
import com.game.proto.mail.MailView;
import com.game.proto.mail.ReadMailRequest;
import com.game.proto.mail.SendMailRequest;
import com.game.table.AssetErrorTip;
import com.game.table.MailErrorTip;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 邮件权威在 H2 上跑生产那段 SQL：读信箱、发信留痕、投递与结案、两步清理、注销清理。 */
class MailStoreSqlTest {

    private static final long PLAYER = 7;
    private static final long OTHER = 8;
    private static final long GUILD = 90;
    private static final long DAY = 86_400_000L;
    private static final WorkShard.SqlFilter ALL_SHARDS = WorkShard.allShardsColumnFilter("m.work_shard");
    private static final MailAttachments NONE = MailAttachments.getDefaultInstance();
    private static final MailAttachments GOLD = MailAttachments.newBuilder()
            .addCurrencies(MailCurrency.newBuilder().setCurrencyType(0).setAmount(500)).build();

    private final MailH2 db = new MailH2();
    private long nextMail = 1_000;

    @BeforeEach
    void 建角色与帮会() throws SQLException {
        db.update("INSERT INTO player VALUES(?),(?)", PLAYER, OTHER);
        db.update("INSERT INTO guild_member VALUES(?,?)", PLAYER, GUILD);
    }

    @AfterEach
    void 关库() throws SQLException {
        db.close();
    }

    /** 每一种「收件方式 × 过没过期 × 领取状态 × 删没删」各造一封，期望值按规则另算一遍，不看生产 SQL。 */
    @Test
    void 开信箱的候选读不多不少_正好是他看得见的邮件() throws SQLException {
        long now = db.clock.get();
        Set<Long> expected = new TreeSet<>();
        int claimable = 0;
        long campaign = 500;
        for (long expire : new long[] {now, now + DAY}) {
            boolean live = expire > now;
            for (boolean deleted : new boolean[] {false, true}) {
                for (int claim = 0; claim <= 4; claim++) {
                    boolean lasting = live || claim == 2 || claim == 4; // 在途与待人工的领取不随到期消失
                    for (long owner : new long[] {PLAYER, OTHER}) {
                        long id = mail(owner, 0, 1, 0, expire);
                        state(owner, id, claim, deleted);
                        if (owner == PLAYER && lasting && !deleted) {
                            expected.add(id);
                            claimable += live && claim == 1 ? 1 : 0;
                        }
                    }
                    for (boolean sealed : new boolean[] {false, true}) {
                        for (long named : new long[] {PLAYER, OTHER}) {
                            long id = mail(0, 0, sealed ? 2 : 0, ++campaign, expire);
                            recipient(campaign, named, id, expire);
                            boolean touched = claim > 0; // 0 = 还没碰过，没有领取记录
                            if (touched) {
                                state(PLAYER, id, claim, deleted);
                            }
                            if (sealed && named == PLAYER && lasting && !(touched && deleted)) {
                                expected.add(id);
                                claimable += live && claim == 1 ? 1 : 0;
                            }
                        }
                    }
                }
                for (long guild : new long[] {0, GUILD, GUILD + 1}) {
                    long id = mail(0, guild, guild == 0 ? 2 : 3, 0, expire);
                    if (deleted) {
                        state(PLAYER, id, 0, true);
                    }
                    if (guild != GUILD + 1 && live && !deleted) {
                        expected.add(id);
                    }
                }
            }
        }

        var inbox = list(100, 0);
        assertThat(ids(inbox)).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(inbox.getUnreadCount()).isEqualTo(expected.size());
        assertThat(inbox.getClaimableCount()).isEqualTo(claimable);

        db.update("DELETE FROM guild_member WHERE player_id=?", PLAYER);
        assertThat(ids(list(100, 0))).as("退帮之后立刻看不到帮会邮件").hasSize(expected.size() - 1);
    }

    @Test
    void 翻页按发送时刻再按邮件号_游标那封已被清理时回空页() throws SQLException {
        long first = send(1, NONE);
        long second = send(2, NONE);
        db.clock.addAndGet(1);
        long third = send(3, NONE);

        var page = list(2, 0);
        assertThat(ids(page)).containsExactly(third, second);
        assertThat(page.getNextBeforeMailId()).isEqualTo(second);
        var last = list(2, second);
        assertThat(ids(last)).containsExactly(first);
        assertThat(last.getNextBeforeMailId()).isZero();

        db.update("DELETE FROM mail_message WHERE mail_id=?", second);
        var gone = list(2, second);
        assertThat(gone.getMailsList()).isEmpty();
        assertThat(gone.getUnreadCount()).as("计数照常").isEqualTo(2);
    }

    @Test
    void 清空只删已读且附件已了结的_逐封删除同一口径() throws SQLException {
        long plain = send(1, NONE);
        long gift = send(2, GOLD);
        long unread = send(3, NONE);
        long claiming = send(4, GOLD);
        for (long id : new long[] {plain, gift, claiming}) {
            db.store.read(PLAYER, ReadMailRequest.newBuilder().setMailId(id).build(), MailH2.budget());
        }
        db.store.claim(PLAYER, claiming, MailH2.budget());

        var cleared = db.store.delete(PLAYER, List.of(), true, MailH2.budget());
        assertThat(cleared.getDeletedMailIdsList()).containsExactly(plain);
        assertThat(cleared.getProtectedMailIdsList()).containsExactlyInAnyOrder(gift, claiming);
        assertThat(ids(list(0, 0))).containsExactlyInAnyOrder(gift, unread, claiming);

        var deleted = db.store.delete(PLAYER, List.of(0L, 999_999L, unread, gift), false, MailH2.budget());
        assertThat(deleted.getDeletedMailIdsList()).containsExactly(unread);
        assertThat(deleted.getProtectedMailIdsList()).containsExactly(gift);
    }

    @Test
    void 个人邮箱满两百封拒收_删掉一封就能再收() throws SQLException {
        long now = db.clock.get();
        long one = 0;
        for (int i = 0; i < 200; i++) {
            one = mail(PLAYER, 0, 1, 0, now + DAY);
            state(PLAYER, one, 0, false);
        }
        state(PLAYER, mail(PLAYER, 0, 1, 0, now), 1, false); // 已过期没领的不占名额
        assertThatThrownBy(() -> send(1, NONE)).isInstanceOf(MailStore.Reject.class).extracting(MailProvider::error)
                .isEqualTo(MailErrorTip.mail_error.kMailRecipientBoxFull_VALUE);
        db.store.delete(PLAYER, List.of(one), false, MailH2.budget());
        assertThat(send(1, NONE)).isPositive();
    }

    @Test
    void 批准记录随邮件判重收据与活动一起落库() throws SQLException {
        var approval = AdminApproval.newBuilder().setApprovalId("11").setProposer("alice").setApprover("bob").setApprovedAtMs(1);
        long personal = db.store.send("admin", 1, personal(11, NONE).setApproval(approval).build(), MailH2.budget()).getMailId();
        long campaign = db.store.send("admin", 2, SendMailRequest.newBuilder().setSenderKind(1).setRequestId(12).setTitle("补偿")
                .setAttachments(GOLD).setCampaignId(51).setManifestGeneration(1).setExpectedRecipientCount(1).setExpectedShardCount(1)
                .setManifestHash("0".repeat(64)).setApproval(approval).build(), MailH2.budget()).getMailId();

        assertThat(approvalOf("mail_message", personal)).containsExactly("11", "alice", "bob");
        assertThat(approvalOf("mail_request_receipt", personal)).containsExactly("11", "alice", "bob");
        assertThat(approvalOf("mail_message", campaign)).containsExactly("11", "alice", "bob");
        assertThat(approvalOf("mail_campaign", campaign)).containsExactly("11", "alice", "bob");
    }

    @Test
    void 过期邮件满七天才删_在途待人工与活动凭据不删() throws SQLException {
        long now = db.clock.get();
        long old = now - MailStore.EXPIRED_RETENTION_MS - 1;
        long gone = mail(PLAYER, 0, 1, 0, old);
        state(PLAYER, gone, 1, false);
        long settled = mail(PLAYER, 0, 1, 0, old);
        state(PLAYER, settled, 3, false);
        op(1, settled, 2, 1, old);
        long recent = mail(PLAYER, 0, 1, 0, old + 1);
        state(PLAYER, recent, 1, false);
        long claiming = mail(PLAYER, 0, 1, 0, old);
        state(PLAYER, claiming, 2, false);
        long manual = mail(PLAYER, 0, 1, 0, old);
        state(PLAYER, manual, 4, false);
        long unsettled = mail(PLAYER, 0, 1, 0, old);
        state(PLAYER, unsettled, 3, false);
        op(2, unsettled, 1, 1, old);
        long campaign = mail(0, 0, 2, 900, old);
        long broken = mail(PLAYER, 0, 1, 0, 0);

        assertThat(db.store.cleanupExpired(MailH2.budget(), now, 100, ALL_SHARDS)).isEqualTo(new Swept(2, 2, 1));
        assertThat(column("SELECT mail_id FROM mail_message"))
                .containsExactlyInAnyOrder(recent, claiming, manual, unsettled, campaign, broken);
        assertThat(column("SELECT mail_id FROM mail_state")).containsExactlyInAnyOrder(recent, claiming, manual, unsettled);
    }

    @Test
    void 全服信先分批删完领取记录才删邮件本体_只清本副本负责的片() throws SQLException {
        long old = db.clock.get() - MailStore.EXPIRED_RETENTION_MS - 1;
        long notice = mail(0, 0, 2, 0, old);
        for (long player = 100; player < 105; player++) {
            state(player, notice, 0, false);
        }
        long elsewhere = mail(0, 0, 2, 0, old);
        var mine = new WorkShard.SqlFilter("m.work_shard IN(?)", List.of(WorkShard.shardOf(notice)));

        assertThat(db.store.cleanupExpired(MailH2.budget(), db.clock.get(), 3, mine)).isEqualTo(new Swept(0, 3, 0));
        assertThat(db.store.cleanupExpired(MailH2.budget(), db.clock.get(), 3, mine)).isEqualTo(new Swept(1, 2, 0));
        assertThat(column("SELECT mail_id FROM mail_message")).containsExactly(elsewhere);
        assertThat(db.store.cleanupExpired(MailH2.budget(), db.clock.get(), 3, WorkShard.SqlFilter.NONE)).isEqualTo(new Swept(0, 0, 0));
    }

    @Test
    void 邮件清掉之后同一请求重发仍判重_不会再发一次物() throws SQLException {
        long id = send(1, GOLD);
        db.clock.addAndGet(30 * DAY + MailStore.EXPIRED_RETENTION_MS + 1);
        assertThat(db.store.cleanupExpired(MailH2.budget(), db.clock.get(), 100, ALL_SHARDS)).isEqualTo(new Swept(1, 1, 0));

        var again = db.store.send("admin", 1, personal(1, GOLD).build(), MailH2.budget());
        assertThat(again.getDuplicated()).isTrue();
        assertThat(again.getMailId()).isEqualTo(id);
        assertThat(db.count("SELECT COUNT(*) FROM mail_message")).isZero();
    }

    @Test
    void 终态资产指令留三十天_未决与待人工的永不删() throws SQLException {
        long now = db.clock.get();
        long old = now - MailStore.TERMINAL_OP_RETENTION_MS - 1;
        for (int status = 1; status <= 5; status++) {
            op(status, 100 + status, status, 1, old);
            op(10 + status, 200 + status, status, 1, old + 1);
        }
        assertThat(db.store.cleanupTerminalOps(MailH2.budget(), now, 100, WorkShard.SqlFilter.ALL)).isEqualTo(3);
        assertThat(column("SELECT op_id FROM mail_asset_op")).containsExactlyInAnyOrder(1L, 4L, 11L, 12L, 13L, 14L, 15L);
    }

    @Test
    void 一条终态指令删不掉_不挡同一批的别人() throws SQLException {
        long now = db.clock.get();
        for (long id = 1; id <= 3; id++) {
            op(id, 100 + id, 2, 1, now - MailStore.TERMINAL_OP_RETENTION_MS - id);
        }
        // 用外键钉住中间那条，删它就报错
        db.update("CREATE TABLE pin(op_id NUMERIC(20),player_id NUMERIC(20),"
                + "FOREIGN KEY(op_id,player_id) REFERENCES mail_asset_op(op_id,player_id))");
        db.update("INSERT INTO pin VALUES(2,?)", PLAYER);
        assertThat(db.store.cleanupTerminalOps(MailH2.budget(), now, 100, WorkShard.SqlFilter.ALL)).isEqualTo(2);
        assertThat(column("SELECT op_id FROM mail_asset_op")).containsExactly(2L);
    }

    /** 「卡住了」只算在线重试：离线玩家的附件放多少天都正常，说不清结局的另有告警。判断次序同 Go audit_test.go。 */
    @Test
    void 未决指令按原因归类_离线的不算卡住_说不清结局的单列() throws SQLException {
        int notHere = AssetOutcome.ASSET_OUTCOME_NOT_HERE_VALUE;
        answered(1, 0, 0, 0); // 还没投过
        answered(2, 9, AssetOutcome.ASSET_OUTCOME_RETRY_VALUE, 0);
        answered(3, 9, notHere, AssetErrorTip.asset_error.kAssetPlayerNotHere_VALUE); // scene 说人刚走
        answered(4, 40, notHere, 0);
        answered(5, 40, notHere, 0);
        answered(6, 2, AssetOutcome.ASSET_OUTCOME_UNKNOWN_VALUE, 0);
        op(7, 107, 3, 1, 1);
        assertThat(db.store.pendingByClass(MailH2.budget())).containsExactlyInAnyOrder(
                new PendingGroup(PendingClass.ONLINE_RETRY, 3, 1),
                new PendingGroup(PendingClass.OFFLINE, 2, 4),
                new PendingGroup(PendingClass.ALERT, 1, 6));
    }

    private void answered(long id, int attempts, int lastOutcome, int lastReason) throws SQLException {
        op(id, 100 + id, 1, attempts, 1);
        db.update("UPDATE mail_asset_op SET last_outcome=?,last_reason=? WHERE op_id=?", lastOutcome, lastReason, id);
    }

    @Test
    void 投递先取投过不足三次的_领取互斥且只认完整主键() throws SQLException {
        long now = db.clock.get();
        op(1, 101, 1, 9, now - 50); // 反复失败的老行，到期更早也排在后面
        op(2, 102, 1, 0, now - 10);
        op(3, 103, 1, 0, now + 1); // 没到期
        op(4, 104, 2, 0, now - 99); // 已终结
        assertThat(due(now)).containsExactly(new OpKey(2, PLAYER), new OpKey(1, PLAYER));
        assertThat(db.store.due(MailH2.budget(), now, WorkShard.SqlFilter.NONE)).isEmpty();

        assertThat(db.store.lease(MailH2.budget(), new OpKey(2, OTHER), now, 71)).isNull();
        assertThat(db.store.lease(MailH2.budget(), new OpKey(2, PLAYER), now, 71).token()).isEqualTo(71);
        assertThat(db.store.lease(MailH2.budget(), new OpKey(2, PLAYER), now, 72)).isNull();
        assertThat(due(now)).containsExactly(new OpKey(1, PLAYER));
    }

    @Test
    void 没有落库证据只重排_有证据才结案并记下终结时刻() throws Exception {
        long mail = send(1, GOLD);
        var key = new OpKey(db.store.claim(PLAYER, mail, MailH2.budget()).getAssetOpId(), PLAYER);
        db.store.settle(MailH2.budget(), db.store.lease(MailH2.budget(), key, db.clock.get(), 5), null, null);
        assertThat(opRow(key)).containsExactly(1L, 0L, 1L, db.clock.get() + 2_000, 0L);
        assertThat(pendingClasses()).as("没有答复不等于 scene 说不清结局").containsExactly(PendingClass.ONLINE_RETRY);

        db.store.settle(MailH2.budget(), db.store.lease(MailH2.budget(), key, db.clock.get(), 6), null,
                AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_NOT_HERE).build());
        assertThat(pendingClasses()).containsExactly(PendingClass.OFFLINE);
        db.store.settle(MailH2.budget(), db.store.lease(MailH2.budget(), key, db.clock.get(), 7), null, AssetOpResponse.getDefaultInstance());
        assertThat(pendingClasses()).containsExactly(PendingClass.ALERT);

        db.clock.addAndGet(2_000);
        var op = db.store.lease(MailH2.budget(), key, db.clock.get(), 8);
        db.store.settle(MailH2.budget(), op, MailDeliveryWorkerTest.committedLedger(op, true), null);
        assertThat(opRow(key)).containsExactly(2L, 1L, 3L, db.clock.get(), 0L);
        assertThat(column("SELECT claim_state FROM mail_state")).containsExactly(3L);
        assertThat(pendingClasses()).isEmpty();
    }

    private List<PendingClass> pendingClasses() throws SQLException {
        return db.store.pendingByClass(MailH2.budget()).stream().map(PendingGroup::pendingClass).toList();
    }

    @Test
    void 注销清理分批删干净_还在导入的名单与审计不动() throws SQLException {
        long now = db.clock.get();
        for (int i = 0; i <= MailStore.PURGE_ROWS; i++) {
            state(PLAYER, mail(PLAYER, 0, 1, 0, now + DAY), 0, false);
        }
        long theirs = mail(OTHER, 0, 1, 0, now + DAY);
        state(OTHER, theirs, 0, false);
        db.update("INSERT INTO mail_box(player_id,created_ms) VALUES(?,1),(?,1)", PLAYER, OTHER);
        db.update("INSERT INTO mail_player_op_seq(player_id,stream,next_seq,updated_ms,epoch) VALUES(?,5,3,1,1)", PLAYER);
        op(1, 101, 2, 1, now);
        for (int state = 1; state <= 2; state++) { // 1 导入中、2 已封存
            campaign(700 + state, state);
            recipient(700 + state, PLAYER, 1, now + DAY);
            recipient(700 + state, OTHER, 1, now + DAY);
        }

        assertThatThrownBy(() -> db.store.purgeRemovedRole(MailH2.budget(), PLAYER)).as("角色还在").isInstanceOf(IllegalStateException.class);
        assertThat(db.count("SELECT COUNT(*) FROM mail_message WHERE owner_player_id=?", PLAYER)).isEqualTo(MailStore.PURGE_ROWS + 1);

        db.update("DELETE FROM player WHERE player_id=?", PLAYER);
        assertThat(db.store.purgeRemovedRole(MailH2.budget(), PLAYER)).as("邮件删满一批，还有剩").isFalse();
        assertThat(db.store.purgeRemovedRole(MailH2.budget(), PLAYER)).as("领取记录删满一批，还有剩").isFalse();
        assertThat(db.store.purgeRemovedRole(MailH2.budget(), PLAYER)).isTrue();
        assertThat(db.store.purgeRemovedRole(MailH2.budget(), PLAYER)).as("重复调用幂等").isTrue();

        assertThat(column("SELECT mail_id FROM mail_message")).containsExactly(theirs);
        assertThat(column("SELECT mail_id FROM mail_state")).containsExactly(theirs);
        assertThat(column("SELECT player_id FROM mail_box")).containsExactly(OTHER);
        assertThat(db.count("SELECT COUNT(*) FROM mail_player_op_seq")).isZero();
        assertThat(column("SELECT campaign_id FROM mail_campaign_recipient WHERE player_id=" + PLAYER)).containsExactly(701L);
        assertThat(db.count("SELECT COUNT(*) FROM mail_campaign_recipient WHERE player_id=?", OTHER)).isEqualTo(2);
        assertThat(db.count("SELECT COUNT(*) FROM mail_asset_op")).as("终态资产指令按保留期清，不在这里删").isEqualTo(1);
    }

    @Test
    void 注销清理清不下去就以异常完成_不回还有剩() {
        Duration wait = Duration.ofSeconds(20);
        var signatures = new ServiceCallSignatures(Map.of("admin", "0123456789abcdef0123456789abcdef"), db.clock::get);
        var provider = new MailProvider(db.store, signatures, mock(MailNotifications.class), new SimpleMeterRegistry(), false, "prod");
        try (provider) {
            assertThat(provider.purgeRemovedRole(PLAYER)).as("角色还在").failsWithin(wait)
                    .withThrowableOfType(ExecutionException.class).withCauseInstanceOf(IllegalStateException.class);
        }
        assertThat(provider.purgeRemovedRole(PLAYER)).as("线程池不收").failsWithin(wait)
                .withThrowableOfType(ExecutionException.class).withCauseInstanceOf(RejectedExecutionException.class);
    }

    private static SendMailRequest.Builder personal(long requestId, MailAttachments attachments) {
        return SendMailRequest.newBuilder().setSenderKind(1).setRequestId(requestId).setRecipientPlayerId(PLAYER).setTitle("标题")
                .setBody("正文").setAttachments(attachments);
    }

    private long send(long requestId, MailAttachments attachments) throws SQLException {
        return db.store.send("admin", 1, personal(requestId, attachments).build(), MailH2.budget()).getMailId();
    }

    private ListMailsResponse list(int limit, long beforeMailId) throws SQLException {
        return db.store.list(PLAYER, ListMailsRequest.newBuilder().setLimit(limit).setBeforeMailId(beforeMailId).build(), MailH2.budget());
    }

    private static List<Long> ids(ListMailsResponse page) {
        return page.getMailsList().stream().map(MailView::getMailId).toList();
    }

    private List<OpKey> due(long now) throws SQLException {
        return db.store.due(MailH2.budget(), now, WorkShard.SqlFilter.ALL);
    }

    private List<Long> column(String sql) throws SQLException {
        return db.jdbc.read(MailH2.budget(), s -> s.list(sql, r -> r.getLong(1)));
    }

    private List<String> approvalOf(String table, long mail) throws SQLException {
        return db.jdbc.read(MailH2.budget(), s -> s.one("SELECT approval_id,proposer,approver FROM " + table + " WHERE mail_id=?",
                r -> List.of(r.getString(1), r.getString(2), r.getString(3)), mail));
    }

    /** 状态、是否落库、投过几次、下次投递（终态后是终结时刻）、租约到期。 */
    private List<Long> opRow(OpKey key) throws SQLException {
        return db.jdbc.read(MailH2.budget(), s -> s.one(
                "SELECT status,durable,attempts,next_attempt_ms,lease_until_ms FROM mail_asset_op WHERE op_id=? AND player_id=?",
                r -> List.of(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5)), key.id(), key.player()));
    }

    /** 直接造一行邮件：到期时间在过去的发不出来。 */
    private long mail(long owner, long guild, int kind, long campaign, long expire) throws SQLException {
        long id = nextMail++;
        db.update("INSERT INTO mail_message(mail_id,owner_player_id,guild_id,kind,sender_kind,request_id,request_hash,title,body,attachments,"
                        + "sent_ms,expire_ms,campaign_id,manifest_generation,approval_id,proposer,approver,work_shard) "
                        + "VALUES(?,?,?,?,1,?,'','标题','',?,?,?,?,?,'','','',?)",
                id, owner, guild, kind, id, new byte[0], db.clock.get(), expire, campaign, campaign == 0 ? 0 : 1, WorkShard.shardOf(id));
        return id;
    }

    private void state(long player, long mail, int claim, boolean deleted) throws SQLException {
        db.update("INSERT INTO mail_state(player_id,mail_id,read_ms,deleted_ms,claim_state,current_op_id,claim_version,reason_tip_id,"
                + "updated_ms) VALUES(?,?,0,?,?,0,0,0,0)", player, mail, deleted ? 1 : 0, claim);
    }

    private void campaign(long id, int state) throws SQLException {
        db.update("INSERT INTO mail_campaign(sender_kind,campaign_id,manifest_generation,mail_id,request_id,producer,request_hash,title,body,"
                + "attachments,expire_ms,expected_recipient_count,expected_shard_count,manifest_hash,state,created_ms,sealed_ms,kind,guild_id,"
                + "approval_id,proposer,approver) VALUES(1,?,1,1,?,'admin','','标题','',?,1,2,1,'',?,1,0,2,0,'','','')",
                id, id, new byte[0], state);
    }

    private void recipient(long campaign, long player, long mail, long expire) throws SQLException {
        db.update("INSERT INTO mail_campaign_recipient(sender_kind,campaign_id,manifest_generation,player_id,shard_index,mail_id,expire_ms) "
                + "VALUES(1,?,1,?,0,?,?)", campaign, player, mail, expire);
    }

    /** 一条玩家 {@link #PLAYER} 的资产指令；创建时刻取指令号，好认出最老的一条。 */
    private void op(long id, long mail, int status, int attempts, long nextAttemptMs) throws SQLException {
        db.update("INSERT INTO mail_asset_op(op_id,player_id,stream,seq,stream_epoch,mail_id,claim_version,status,payload,tx_type,attempts,"
                + "next_attempt_ms,lease_until_ms,lease_token,last_outcome,last_reason,durable,reason_tip_id,created_ms,updated_ms,"
                + "last_send_ms,resolved_by,resolve_reason) VALUES(?,?,5,?,1,?,1,?,?,2,?,?,0,0,0,0,0,0,?,0,0,'','')",
                id, PLAYER, id, mail, status, new byte[0], attempts, nextAttemptMs, id);
    }
}
