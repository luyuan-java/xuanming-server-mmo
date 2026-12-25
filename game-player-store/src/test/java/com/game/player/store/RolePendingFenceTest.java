package com.game.player.store;

import static org.junit.jupiter.api.Assertions.*;

import com.game.player.store.PlayerTradeStore.*;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 角色交易真实SQL入口复核三类帮会资产；默认H2，可随既有game.it.mysql切换独占TiDB库。 */
class RolePendingFenceTest {
    @Test void 收件箱pending和未知状态拒冻结_明确最终结局才放行()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.player(1,"seller");f.sql.update("INSERT INTO player_inbox_item(shard,player_id,state) VALUES(?,1,1)",com.game.common.inbox.InboxShards.rowShard(1));
            for(int state:new int[]{0,1,99}){f.sql.update("UPDATE player_inbox_item SET state=?",state);refused(f);}
            f.sql.update("UPDATE player_inbox_item SET state=5");assertEquals(Status.FREEZING,f.trade(5,true).beginFreeze(request(),BUDGET).status());
        }
    }
    @Test void 已完赛只等结算的一局_删角放行_过户照旧挡()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.player(1,"seller");
            f.sql.update("INSERT INTO match_global_ticket VALUES(1,3,70,'seller',1)");
            assertTrue(removalBlocked(f),"没有终局行：还在打");
            f.sql.update("INSERT INTO match_battle_completion VALUES(70,1,0)");
            for(Integer decision:Arrays.asList(null,0,2,99)){f.sql.update("UPDATE match_battle_completion SET terminal_decision=?",decision);assertTrue(removalBlocked(f),"终局="+decision);}
            // 打完了：票停在3，个人结算在途，收件箱里那一条还没执行
            f.sql.update("UPDATE match_battle_completion SET terminal_decision=1");
            f.sql.update("INSERT INTO match_battle_player_completion VALUES(70,1,'seller',1,0,0)");inboxItem(f,1,2,70);
            assertFalse(removalBlocked(f));refused(f);
            for(Integer state:Arrays.asList(null,0,1,2,99)){f.sql.update("UPDATE match_global_ticket SET state=?",state);assertTrue(removalBlocked(f),"票="+state);refused(f);}
        }
    }
    @Test void 收件箱只放行赠礼与Battle结算里还没执行的_别的域空值和未知照旧挡删角()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.player(1,"seller");inboxItem(f,1,2,70);
            for(int domain:new int[]{2,3}){f.sql.update("UPDATE player_inbox_item SET domain=?",domain);assertFalse(removalBlocked(f));refused(f);}
            for(Integer domain:Arrays.asList(null,0,1,99)){f.sql.update("UPDATE player_inbox_item SET domain=?",domain);assertTrue(removalBlocked(f),"域="+domain);}
            for(Integer state:Arrays.asList(null,0,99)){f.sql.update("UPDATE player_inbox_item SET domain=2,state=?",state);assertTrue(removalBlocked(f),"状态="+state);}
            f.sql.update("DELETE FROM player_inbox_item");f.sql.update("INSERT INTO player_inbox_gift_refund VALUES(?,1,900)",com.game.common.inbox.InboxShards.rowShard(1));
            assertFalse(removalBlocked(f),"欠他的赠礼退款随账号作废");refused(f);
        }
    }
    @Test void 在途的个人结算挡过户_删角放行_空值和未知两边都挡()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            // 作废局：票已放掉，只剩这一行还没投完
            f.player(1,"seller");f.sql.update("INSERT INTO match_battle_player_completion VALUES(70,1,'seller',1,0,0)");
            assertFalse(removalBlocked(f));refused(f);
            for(Integer applied:Arrays.asList(null,2)){f.sql.update("UPDATE match_battle_player_completion SET applied=?",applied);assertTrue(removalBlocked(f),"applied="+applied);refused(f);}
            // 没有原主的旧归档永远不会投，不挡
            f.sql.update("UPDATE match_battle_player_completion SET applied=0,owner_revision=0");assertFalse(removalBlocked(f));
            assertEquals(Status.FREEZING,f.trade(5,true).beginFreeze(request(),BUDGET).status());
        }
    }
    @Test void 已经执行只差后台记账的_过户时当场记账并放掉票_归属对不上的不认()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.player(1,"seller");
            f.sql.update("INSERT INTO match_global_ticket VALUES(1,3,70,'seller',1)");f.sql.update("INSERT INTO match_battle_completion VALUES(70,1,1)");
            f.sql.update("INSERT INTO match_battle_player_completion VALUES(70,1,'seller',1,0,0),(71,1,'seller',1,55,0)");
            inboxItem(f,2,2,70);inboxItem(f,2,2,71);
            f.sql.update("UPDATE player_inbox_item SET owner_revision=2 WHERE request_id=71");refused(f);
            assertEquals(2,f.sql.queryForObject("SELECT COUNT(*) FROM match_battle_player_completion WHERE applied=0",Integer.class),"没冻成的整笔回滚");
            f.sql.update("UPDATE player_inbox_item SET owner_revision=1");
            assertEquals(Status.FREEZING,f.trade(5,true).beginFreeze(request(),BUDGET).status());
            assertEquals(List.of(1070L,1071L),f.sql.queryForList("SELECT inbox_seq FROM match_battle_player_completion WHERE applied=1 ORDER BY battle_id",Long.class));
            assertEquals(4,f.sql.queryForObject("SELECT state FROM match_global_ticket",Integer.class));
        }
    }
    /** 收件箱一条match产的条目，seq = 1000 + 局号。 */
    private static void inboxItem(PlayerTradeStoreTest.Fixture f,int state,int domain,long battle){
        f.sql.update("INSERT INTO player_inbox_item(shard,player_id,state,domain,seq,producer_kind,request_id,owner_account,owner_revision) VALUES(?,1,?,?,?,2,?,'seller',1)",
                com.game.common.inbox.InboxShards.rowShard(1),state,domain,1000+battle,battle);
    }
    private static boolean removalBlocked(PlayerTradeStoreTest.Fixture f){return !removalBlockers(f).isEmpty();}
    private static List<String> removalBlockers(PlayerTradeStoreTest.Fixture f){
        return new org.springframework.transaction.support.TransactionTemplate(f.manager).execute(s->new org.springframework.jdbc.core.JdbcTemplate(f.source)
                .execute((org.springframework.jdbc.core.ConnectionCallback<List<String>>)c->{com.game.common.player.PlayerRouteAuthority.lock(c,List.of(1L),3);
                    return RolePendingFence.removalBlockers(c,1,com.game.common.deadline.Deadline.after(3000));}));
    }
    @Test void 注销预检把挡住他的原因一次说全_名字与CPP仓一致_同名只说一次()throws Exception{
        record Row(String table,String values,String reason){}
        var rows=List.of(
                new Row("trade_commerce","(commerce_id,seller_player_id,buyer_player_id,status) VALUES(91,1,0,1)","trade_commerce"),
                new Row("trade_asset_op"," VALUES(1,1,1,0,0)","trade_asset_op"),
                new Row("trade_listing"," VALUES(17,1,2)","trade_commerce"),
                new Row("player_trade_freeze","(listing_id,player_id,seller_account,owner_revision,freeze_epoch,request_digest,creation_token,status,created_ms,updated_ms) VALUES(17,1,X'01',1,1,X'01',X'01','FROZEN',1,1)","role_listed"),
                new Row("player_trade_transfer"," VALUES(5,17,1,X'01',X'02',1,2,X'01',X'01','PREPARED',1)","role_listed"),
                new Row("team_member_authority"," VALUES(1,99)","team_membership"),
                new Row("team_launch_role"," VALUES(1,99,1)","team_launch_role"),
                new Row("team_invite_authority"," VALUES(1,99,"+Long.MAX_VALUE+",8)","team_invite_index"),
                new Row("team_application_authority"," VALUES(8,99,"+Long.MAX_VALUE+",1)","team_application_index"),
                new Row("guild_trial_launch_role"," VALUES(1,99,1)","guild_trial_launch_role"),
                new Row("guild_activity_slot"," VALUES(1,99,0)","guild_trial_lobby_slot"),
                new Row("guild_activity_reward_owed"," VALUES(71,1,0)","guild_trial_reward_owed"),
                new Row("guild_asset_op"," VALUES(71,1,1)","guild_asset_op"),
                new Row("guild_war_credit_owed"," VALUES(1,71)","guild_war_credit_owed"),
                new Row("guild_emblem_refund_owed"," VALUES(1,71)","guild_emblem_refund_owed"),
                new Row("mail_asset_op"," VALUES(71,1,1)","mail_asset_op"),
                new Row("player_inbox_item","(shard,player_id,state,domain) VALUES("+com.game.common.inbox.InboxShards.rowShard(1)+",1,1,1)","player_inbox_item"),
                new Row("match_global_ticket","(player_id,state) VALUES(1,1)","match_authority_ticket"),
                new Row("match_battle_player_completion","(battle_id,player_id,applied) VALUES(70,1,2)","match_battle_settlement_source"),
                new Row("match_global_watching"," VALUES(1,1)","match_spectator"),
                new Row("match_global_challenge"," VALUES(9,1,1,"+Long.MAX_VALUE+")","match_challenge_invitation"));
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.player(1,"seller");assertEquals(List.of(),removalBlockers(f));
            for(var row:rows){
                f.sql.update("INSERT INTO "+row.table()+row.values());
                assertEquals(List.of(row.reason()),removalBlockers(f),row.table());
                f.sql.update("DELETE FROM "+row.table());
            }
            for(var row:rows)f.sql.update("INSERT INTO "+row.table()+row.values());
            assertEquals(rows.stream().map(Row::reason).distinct().toList(),removalBlockers(f));
        }
    }
    @Test void 经济回执未消费或部分到账拒原身份变化_寄售中也拒()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.player(1,"seller");f.sql.update("INSERT INTO trade_asset_op VALUES(1,1,2,0,0)");
            var tx=new org.springframework.transaction.support.TransactionTemplate(f.manager);
            java.util.function.Supplier<Boolean> blocked=()->tx.execute(s->new org.springframework.jdbc.core.JdbcTemplate(f.source).execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{com.game.common.player.PlayerRouteAuthority.lock(c,java.util.List.of(1L),3);return RolePendingFence.economicBlocked(c,1);}));
            assertTrue(blocked.get());f.sql.update("UPDATE trade_asset_op SET business_consumed=1,receipt_ack_pending=1");assertTrue(blocked.get());
            f.sql.update("UPDATE trade_asset_op SET receipt_ack_pending=0,status=5");assertTrue(blocked.get());for(int settled:List.of(2,3,4,6)){f.sql.update("UPDATE trade_asset_op SET status=?",settled);assertFalse(blocked.get(),"终态"+settled);}
            f.sql.update("INSERT INTO trade_listing VALUES(17,1,2)");assertTrue(blocked.get());
        }
    }
    @Test void 官方合同的买家已不是现主人才放行过户和删角_其余一律挡_在途资产不在例外里()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.player(1,"seller");f.sql.update("UPDATE player SET owner_revision=2 WHERE player_id=1");
            f.sql.update("INSERT INTO trade_commerce VALUES(77,0,1,10,1,?)",(Object)buyer("former",1));
            assertFalse(economicBlocked(f),"前主人的官方合同");
            for(byte[] former:List.of(buyer("former",2),buyer("seller",1))){f.sql.update("UPDATE trade_commerce SET workflow_proto=?",(Object)former);assertFalse(economicBlocked(f));}
            for(byte[] kept:List.of(buyer("seller",2),buyer("former",3),buyer("former",0),buyer("",1),new byte[0],new byte[]{(byte)0xff})){
                f.sql.update("UPDATE trade_commerce SET workflow_proto=?",(Object)kept);assertTrue(economicBlocked(f));
            }
            f.sql.update("UPDATE trade_commerce SET workflow_proto=NULL");assertTrue(economicBlocked(f));
            f.sql.update("UPDATE trade_commerce SET kind=3,workflow_proto=?",(Object)buyer("former",1));assertTrue(economicBlocked(f),"不是官方合同");
            f.sql.update("UPDATE trade_commerce SET kind=1,seller_player_id=1,buyer_player_id=2");assertTrue(economicBlocked(f),"他不是买家");
            f.sql.update("UPDATE trade_commerce SET seller_player_id=0,buyer_player_id=1");assertFalse(economicBlocked(f));
            f.sql.update("INSERT INTO trade_asset_op VALUES(51,1,1,0,0)");assertTrue(economicBlocked(f),"在途资产指令照旧挡");
            f.sql.update("DELETE FROM trade_asset_op");
            // 上限内全看完，多一张就不猜。
            for(int id=1;id<256;id++)f.sql.update("INSERT INTO trade_commerce VALUES(?,0,1,10,1,?)",1000+id,buyer("former",1));
            assertFalse(economicBlocked(f));
            f.sql.update("INSERT INTO trade_commerce VALUES(9999,0,1,10,1,?)",(Object)buyer("former",1));assertTrue(economicBlocked(f));
        }
    }
    private static byte[] buyer(String account,long revision){
        return com.game.proto.trade.TradeCommerceWorkflow.newBuilder().setBuyerIdentity(com.game.proto.trade.TradeRoleIdentity.newBuilder().setAccount(account).setOwnerRevision(revision)).build().toByteArray();
    }
    private static boolean economicBlocked(PlayerTradeStoreTest.Fixture f){
        return Boolean.TRUE.equals(new org.springframework.transaction.support.TransactionTemplate(f.manager).execute(s->RolePendingFence.economicBlocked(new org.springframework.jdbc.core.JdbcTemplate(f.source),1,0)));
    }
    @Test void 私有历练同意阻止冻结_明确终局才放行_过期未知和缺房间不猜安全()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.player(1,"seller");f.sql.update("INSERT INTO guild_activity_slot VALUES(1,99,?)",Long.MAX_VALUE);refused(f);
            f.sql.update("INSERT INTO guild_trial_lobby VALUES(99,1)");refused(f);
            for(int state:new int[]{0,2,3,99}){f.sql.update("UPDATE guild_trial_lobby SET state=?",state);refused(f);}
            f.sql.update("UPDATE guild_trial_lobby SET state=1");f.sql.update("UPDATE guild_activity_slot SET expires_ms=0");refused(f);
            f.sql.update("UPDATE guild_activity_slot SET expires_ms=1");refused(f);
            f.sql.update("UPDATE guild_trial_lobby SET state=4");assertEquals(Status.FREEZING,f.trade(5,true).beginFreeze(request(),BUDGET).status());
        }
    }
    @Test void 生产资格仅完整合同终态放行_DELIVERED和未知九均不能转卖()throws Exception{
        for(int status:new int[]{0,5,9,10,99,7,11})try(var fixture=new PlayerTradeStoreTest.Fixture()){
            fixture.player(1,"seller");
            fixture.sql.update("INSERT INTO trade_commerce(commerce_id,seller_player_id,buyer_player_id,status) VALUES(91,1,0,?)",status);
            var eligibility=new PlayerStoreAutoConfiguration().playerTradeFreezeEligibility(false);
            var trade=new PlayerTradeStore(fixture.source,fixture.manager,fixture.clock::get,5,(sql,receipt)->true,eligibility);
            if(status==7||status==11)assertEquals(Status.FREEZING,trade.beginFreeze(request(),BUDGET).status());
            else{assertEquals(Code.NOT_READY,assertThrows(Failure.class,()->trade.beginFreeze(request(),BUDGET)).code());assertEquals(0,fixture.count("player_trade_freeze"));assertEquals(0,fixture.row(1).getTradeListingId());}
        }
    }
    private static final Duration BUDGET = Duration.ofSeconds(5);
    private static FreezeRequest request() { return new FreezeRequest(101,1,"seller",1); }
    private static void refused(PlayerTradeStoreTest.Fixture fixture) {
        assertEquals(Code.NOT_READY,assertThrows(Failure.class,() -> fixture.trade(5,true).beginFreeze(request(),BUDGET)).code());
        assertEquals(0,fixture.row(1).getTradeListingId());
        assertEquals(0,fixture.count("player_trade_freeze"));
    }
    @Test void 永久在队关系阻止冻结_离队墓碑才放行()throws Exception{
        try(var fixture=new PlayerTradeStoreTest.Fixture()){
            fixture.player(1,"seller");fixture.sql.update("INSERT INTO team_member_authority VALUES(1,99)");refused(fixture);
            fixture.sql.update("UPDATE team_member_authority SET team_id=0 WHERE player_id=1");
            assertEquals(Status.FREEZING,fixture.trade(5,true).beginFreeze(request(),BUDGET).status());
        }
    }
    @Test void Team待处理同意与未知开局阻止冻结_原DB时效及已知终局才放行()throws Exception{
        try(var fixture=new PlayerTradeStoreTest.Fixture()){
            fixture.player(1,"seller");fixture.sql.update("INSERT INTO team_invite_authority VALUES(1,99,?,8)",Long.MAX_VALUE);refused(fixture);
            fixture.sql.update("UPDATE team_invite_authority SET invitee_id=8,initiator_player_id=1");refused(fixture);
            fixture.sql.update("UPDATE team_invite_authority SET expires_ms=0");fixture.sql.update("INSERT INTO team_application_authority VALUES(1,99,?,8)",Long.MAX_VALUE);refused(fixture);
            fixture.sql.update("UPDATE team_application_authority SET player_id=8,recipient_player_id=1");refused(fixture);
            fixture.sql.update("UPDATE team_application_authority SET expires_ms=0");fixture.sql.update("INSERT INTO team_launch_role VALUES(1,99,1)");
            for(int state:new int[]{0,1,3,99}){fixture.sql.update("UPDATE team_launch_role SET state=?",state);refused(fixture);}
            fixture.sql.update("UPDATE team_launch_role SET state=2");assertEquals(Status.FREEZING,fixture.trade(5,true).beginFreeze(request(),BUDGET).status());
        }
    }

    @Test void ACTIVE未知投影与未发奖均阻止冻结_只完整终态放行() throws Exception {
        try (var fixture = new PlayerTradeStoreTest.Fixture()) {
            fixture.player(1,"seller");
            fixture.sql.update("INSERT INTO guild_trial_launch_role VALUES(1,99,1)");
            refused(fixture);
            fixture.sql.update("UPDATE guild_trial_launch_role SET state=0"); refused(fixture);
            fixture.sql.update("UPDATE guild_trial_launch_role SET state=2");
            fixture.sql.update("INSERT INTO guild_activity_reward_owed VALUES(71,1,0)"); refused(fixture);
            fixture.sql.update("UPDATE guild_activity_reward_owed SET status=2"); refused(fixture);
            fixture.sql.update("UPDATE guild_activity_reward_owed SET status=1");
            assertEquals(Status.FREEZING,fixture.trade(5,true).beginFreeze(request(),BUDGET).status());
        }
    }

    @Test void 帮会欠他的入账与退款没转成指令前_过户和删角都挡_别人的不误拦() throws Exception {
        for (String owed : List.of("guild_war_credit_owed","guild_emblem_refund_owed")) try (var fixture = new PlayerTradeStoreTest.Fixture()) {
            fixture.player(1,"seller");
            fixture.sql.update("INSERT INTO "+owed+" VALUES(1,71),(9,72)"); refused(fixture); assertTrue(removalBlocked(fixture),owed);
            fixture.sql.update("DELETE FROM "+owed+" WHERE player_id=1"); assertFalse(removalBlocked(fixture),owed);
            assertEquals(Status.FREEZING,fixture.trade(5,true).beginFreeze(request(),BUDGET).status());
        }
    }

    @Test void PENDING和manual及未知资产状态拒过户_四个完整终态与他人记录不误拦() throws Exception {
        try (var fixture = new PlayerTradeStoreTest.Fixture()) {
            fixture.player(1,"seller");
            fixture.sql.update("INSERT INTO guild_asset_op VALUES(71,1,1)");
            for (int status : new int[]{0,1,5,99}) {
                fixture.sql.update("UPDATE guild_asset_op SET status=?",status); refused(fixture);
            }
            fixture.sql.update("DELETE FROM guild_asset_op");
            fixture.sql.update("INSERT INTO guild_asset_op VALUES(71,1,2),(72,1,3),(73,1,4),(76,1,6),(74,9,1)");
            fixture.sql.update("INSERT INTO guild_activity_reward_owed VALUES(75,9,0)");
            fixture.sql.update("INSERT INTO guild_trial_launch_role VALUES(9,99,1)");
            assertEquals(Status.FREEZING,fixture.trade(5,true).beginFreeze(request(),BUDGET).status());
        }
    }

    @Test void 未进入事务或表不可用均拒绝_不能把依赖缺失当作没有ACTIVE() throws Exception {
        try (var fixture = new PlayerTradeStoreTest.Fixture()) {
            fixture.player(1,"seller");
            try (var connection = fixture.source.getConnection()) {
                assertTrue(connection.getAutoCommit());
                assertThrows(SQLException.class,() -> RolePendingFence.blocked(connection,1));
            }
            fixture.sql.execute("DROP TABLE guild_trial_launch_role");
            assertThrows(RuntimeException.class,() -> fixture.trade(5,true).beginFreeze(request(),BUDGET));
            assertEquals(0,fixture.row(1).getTradeListingId()); assertEquals(0,fixture.count("player_trade_freeze"));
        }
    }

    @Test void 邮件pending及manual与排队备战建房票均阻止冻结_终态才放行() throws Exception {
        try (var fixture = new PlayerTradeStoreTest.Fixture()) {
            fixture.player(1,"seller");
            fixture.sql.update("INSERT INTO mail_asset_op VALUES(71,1,1)");
            for (int status : new int[]{0,1,4,99}) {
                fixture.sql.update("UPDATE mail_asset_op SET status=?",status); refused(fixture);
            }
            fixture.sql.update("UPDATE mail_asset_op SET status=5");
            fixture.sql.update("INSERT INTO match_global_ticket(player_id,state) VALUES(1,1)");
            for (int state : new int[]{0,1,2,3,99}) {
                fixture.sql.update("UPDATE match_global_ticket SET state=?",state); refused(fixture);
            }
            fixture.sql.update("UPDATE match_global_ticket SET state=4");
            assertEquals(Status.FREEZING,fixture.trade(5,true).beginFreeze(request(),BUDGET).status());
        }
    }

    @Test void 未消费有效邀请阻双方冻结_过期或已知终局才放行() throws Exception {
        try (var fixture = new PlayerTradeStoreTest.Fixture()) {
            fixture.player(1,"seller");
            fixture.sql.update("INSERT INTO match_global_challenge VALUES(1,9,1,?)",Long.MAX_VALUE);
            refused(fixture);
            fixture.sql.update("DELETE FROM match_global_challenge");
            fixture.sql.update("INSERT INTO match_global_challenge VALUES(9,1,1,?)",Long.MAX_VALUE);
            refused(fixture);
            for (int state : new int[]{0,99}) {
                fixture.sql.update("UPDATE match_global_challenge SET state=?,expires_ms=0",state); refused(fixture);
            }
            fixture.sql.update("UPDATE match_global_challenge SET state=1,expires_ms=0");
            fixture.sql.update("INSERT INTO match_global_challenge VALUES(1,8,2,?),(8,1,3,?)",Long.MAX_VALUE,Long.MAX_VALUE);
            fixture.sql.update("INSERT INTO match_global_challenge VALUES(2,3,1,?)",Long.MAX_VALUE);
            assertEquals(Status.FREEZING,fixture.trade(5,true).beginFreeze(request(),BUDGET).status());
        }
    }
    @Test void 观战原意图和取消未知均阻止冻结_只有closed可过户()throws Exception{
        try(var fixture=new PlayerTradeStoreTest.Fixture()){
            fixture.player(1,"seller");fixture.sql.update("INSERT INTO match_global_watching VALUES(1,1)");
            for(int state:new int[]{0,1,2,3,4,99}){fixture.sql.update("UPDATE match_global_watching SET state=?",state);refused(fixture);}
            fixture.sql.update("UPDATE match_global_watching SET state=5");assertEquals(Status.FREEZING,fixture.trade(5,true).beginFreeze(request(),BUDGET).status());
        }
    }
}
