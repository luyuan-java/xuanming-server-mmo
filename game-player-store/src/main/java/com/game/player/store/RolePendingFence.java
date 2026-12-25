package com.game.player.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import com.game.common.deadline.Deadline;
import com.game.common.inbox.InboxShards;
import com.game.common.player.MatchEntryAuthority;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.proto.trade.TradeRoleIdentity;
import com.google.protobuf.InvalidProtocolBufferException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 角色冻结/归属删除/维护覆盖的跨域挂起条件。调用者必须已持同一事务的player(P)锁；
 * 新增历练、奖励、邮件领取及匹配参与者也先取P，所以普通RC读取不会漏过并发提交。
 * 仅各域明确完整终态放行，未知状态和缺表/查询失败均拒绝；不在此修复、取消或删除业务待办（唯一的写见 {@link #blockedForTransfer}）。
 */
public final class RolePendingFence {
    /**
     * 收件箱里删角放行的条目：Battle结算域(2)与好友赠礼域(3)里还在PENDING(1)的。冷静期里他进不了游戏，这两个域永远等不到消费，挡住就永远注销不掉。
     * 收件箱的删角收尾要作废的也是这一份：一处放行、另一处不收尾，条目会在角色删掉之后永远挂着。
     */
    public static final String REMOVAL_VOIDED_INBOX_ITEM_SQL = "(state=1 AND domain IN(2,3))";
    /** 过户前当场记账最多查几笔：一名玩家同时在途的个人结算很少，多出来的留给下一次。 */
    private static final int EXECUTED_SETTLEMENT_PAGE = 8;
    /** 他作为买家最多核对这么多张没结案的合同，超过就算挂起：不能只看一截就说没有（C++ 仓 maxRolePendingCommerce）。 */
    private static final int MAX_OPEN_BUYER_CONTRACTS = 256;

    private static final String TRADE_COMMERCE = "trade_commerce";

    /**
     * 一名角色的一轮检查：命中的记下原因。原因是低基数枚举串，与 C++ 仓各域的 RolePending 同名（表名不同的按那边的叫法），
     * 注销预检原样回给玩家，客户端按它给文案。{@code firstOnly}（冻结、过户、导入）只问有没有，命中一条就不再往下查。
     */
    private static final class Findings {
        private final Connection connection;
        private final Deadline budget;
        private final boolean firstOnly;
        private final Set<String> reasons = new LinkedHashSet<>();

        Findings(Connection connection, Deadline budget, boolean firstOnly) {
            this.connection = connection;
            this.budget = budget;
            this.firstOnly = firstOnly;
        }

        /** 只问有没有，而且已经有了。 */
        boolean settled() { return firstOnly && !reasons.isEmpty(); }

        Findings check(String reason, String query, long... values) throws SQLException {
            if (!settled() && !reasons.contains(reason) && exists(connection,budget,query,values)) reasons.add(reason);
            return this;
        }
    }

    private RolePendingFence() {}
    private static PreparedStatement prepare(Connection connection, Deadline budget, String query) throws SQLException {
        if (budget == null || budget.expired() || Thread.currentThread().isInterrupted()) throw new java.sql.SQLTimeoutException("跨域挂起核验已超过原请求预算");
        var statement = connection.prepareStatement(query);
        try {
            statement.setQueryTimeout(timeoutSeconds(budget));
            return statement;
        } catch (SQLException | RuntimeException failure) {
            try { statement.close(); } catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }
    private static int timeoutSeconds(Deadline budget) { return (int)Math.max(1, Math.min(3, (budget.remainingMillis()+999)/1000)); }
    private static Object unsigned(long value) { return value < 0 ? new BigInteger(Long.toUnsignedString(value)) : value; }
    private static boolean exists(Connection connection, Deadline budget, String query, long... values) throws SQLException {
        try (var statement = prepare(connection,budget,query)) {
            for (int index=0;index<values.length;index++) {
                statement.setObject(index+1,unsigned(values[index]));
            }
            try (var rows = statement.executeQuery()) { return rows.next(); }
        }
    }
    /** 同事务DB毫秒时钟：保留TiDB原精度；十进制系数避免H2整数乘法溢出，无本机时钟回退。 */
    private static long databaseNowMs(Connection connection, Deadline budget) throws SQLException {
        try (var statement=prepare(connection,budget,"SELECT UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000.000");var rows=statement.executeQuery()) {
            if (!rows.next()) throw new SQLException("跨域挂起核验缺少数据库时钟");
            var value=rows.getBigDecimal(1);
            if (value==null) throw new SQLException("跨域挂起核验数据库时钟为空");
            final long now;
            try { now=value.longValueExact(); } catch (ArithmeticException malformed) { throw new SQLException("跨域挂起核验数据库时钟不是有效毫秒",malformed); }
            if (now<=0 || rows.next()) throw new SQLException("跨域挂起核验数据库时钟原件无效");
            if (budget.expired() || Thread.currentThread().isInterrupted()) throw new java.sql.SQLTimeoutException("跨域挂起核验数据库时钟超过原请求预算");
            return now;
        }
    }
    public static boolean blocked(Connection connection, long player) throws SQLException {
        return blocked(connection,player,Deadline.after(3000));
    }
    public static boolean blocked(Connection connection, long player, Deadline budget) throws SQLException {
        var found=new Findings(connection,budget,true);
        pending(found,player,false);
        return !found.reasons.isEmpty();
    }
    /**
     * 删角（含申请注销时的试探）用：挡住他的全部原因，经济挂起也在内，没有挂起是空表。一次说全，不让玩家处理完一件再被下一件挡回来。
     * 比 {@link #blocked} 多放行「已完赛、只等结算」的一局：票state 3且这一局有COMPLETE终局（票在建房成功时就是3，
     * 两个条件都要）、他本人还没入账的结算、收件箱里 {@link #REMOVAL_VOIDED_INBOX_ITEM_SQL} 的条目，以及欠他的赠礼退款。这些只改他自己的存档，
     * 角色删掉之后由各域收尾作废。还在打的局、空值与未知状态照旧挡。
     */
    public static List<String> removalBlockers(Connection connection, long player, Deadline budget) throws SQLException {
        var found=new Findings(connection,budget,false);
        economic(found,player,0);
        pending(found,player,true);
        return List.copyOf(found.reasons);
    }
    /**
     * 过户冻结用。挡住的若只是「已经执行、匹配后台还没来得及记账」，当场按收件箱的永久收据记账再判一遍，过户不等后台；真没执行的照旧挡。
     * 只放行不记账不行：换主之后原件核不过新归属，那笔账就永远记不上了。
     */
    public static boolean blockedForTransfer(Connection connection, long player, Deadline budget) throws SQLException {
        return blocked(connection,player,budget) && (!settleExecuted(connection,player,budget) || blocked(connection,player,budget));
    }
    /** 在途的个人结算在收件箱里已是APPLIED的记成已入账，上一局的票随之放掉；回是否有变化。 */
    private static boolean settleExecuted(Connection connection, long player, Deadline budget) throws SQLException {
        record Settlement(long battle, String account, long revision) {}
        var waiting=new ArrayList<Settlement>();
        try (var statement=prepare(connection,budget,"SELECT battle_id,owner_account,owner_revision FROM match_battle_player_completion WHERE player_id=? AND applied=0 AND owner_revision>0 ORDER BY battle_id LIMIT "+EXECUTED_SETTLEMENT_PAGE)) {
            statement.setObject(1,unsigned(player));
            try (var rows=statement.executeQuery()) {
                while (rows.next()) waiting.add(new Settlement(Long.parseUnsignedLong(rows.getString(1)),rows.getString(2),Long.parseUnsignedLong(rows.getString(3))));
            }
        }
        boolean settled=false;
        for (var one : waiting) {
            Object seq=null;
            // producer_kind 2 = PLAYER_INBOX_PRODUCER_MATCH，state 2 = PLAYER_INBOX_ITEM_APPLIED
            try (var statement=prepare(connection,budget,"SELECT seq FROM player_inbox_item WHERE shard=? AND player_id=? AND producer_kind=2 AND request_id=? AND owner_account=? AND owner_revision=? AND state=2")) {
                statement.setInt(1,InboxShards.rowShard(player));statement.setObject(2,unsigned(player));statement.setObject(3,unsigned(one.battle()));
                statement.setString(4,one.account());statement.setObject(5,unsigned(one.revision()));
                try (var rows=statement.executeQuery()) { if (rows.next()) seq=unsigned(Long.parseUnsignedLong(rows.getString(1))); }
            }
            if (seq==null) continue;
            try (var statement=prepare(connection,budget,"UPDATE match_battle_player_completion SET applied=1,inbox_seq=? WHERE battle_id=? AND player_id=? AND applied=0")) {
                statement.setObject(1,seq);statement.setObject(2,unsigned(one.battle()));statement.setObject(3,unsigned(player));
                settled|=statement.executeUpdate()==1;
            }
        }
        return MatchEntryAuthority.releaseFinishedTicket(connection,player,timeoutSeconds(budget)) || settled;
    }
    private static void pending(Findings found, long player, boolean removal) throws SQLException {
        if (player == 0 || found.connection.getAutoCommit()) throw new SQLException("跨域资产围栏必须位于已锁P的事务");
        found.check("team_membership","SELECT player_id FROM team_member_authority WHERE player_id=? AND (team_id<>0 OR team_id IS NULL) LIMIT 1",player)
            .check("team_launch_role","SELECT player_id FROM team_launch_role WHERE player_id=? AND (state<>2 OR state IS NULL) LIMIT 1",player);
        if (found.settled()) return;
        long nowMs=databaseNowMs(found.connection,found.budget);
        // 他可能在两列里的任一列：每列各查一次，各走以这一列打头的索引；写成一条 OR 落不到一段连续的范围上。
        String unexpired=" AND (expires_ms>? OR expires_ms IS NULL) LIMIT 1";
        // 精确过期PENDING、ACCEPTED/DECLINED才没有独立邀请待办。
        String undecided=" AND ((state=1 AND expires_ms>?) OR state NOT IN(1,2,3) OR state IS NULL OR (state=1 AND expires_ms IS NULL)) LIMIT 1";
        found.check("team_invite_index","SELECT invitee_id FROM team_invite_authority WHERE invitee_id=?"+unexpired,player,nowMs)
            .check("team_invite_index","SELECT invitee_id FROM team_invite_authority WHERE initiator_player_id=?"+unexpired,player,nowMs)
            .check("team_application_index","SELECT player_id FROM team_application_authority WHERE player_id=?"+unexpired,player,nowMs)
            .check("team_application_index","SELECT player_id FROM team_application_authority WHERE recipient_player_id=?"+unexpired,player,nowMs)
            .check("guild_trial_launch_role","SELECT request_id FROM guild_trial_launch_role WHERE player_id=? AND (state<>2 OR state IS NULL) LIMIT 1",player)
            // 私有同意直到大厅明确终局才释放；本域旧lobby时钟不充当角色过户的安全证明。
            .check("guild_trial_lobby_slot","SELECT s.player_id FROM guild_activity_slot s LEFT JOIN guild_trial_lobby l ON l.lobby_id=s.lobby_id WHERE s.player_id=? AND (s.lobby_id IS NULL OR s.lobby_id<>0) AND "
                    + "(l.lobby_id IS NULL OR l.state IS NULL OR l.state<>4) LIMIT 1",player)
            .check("guild_trial_reward_owed","SELECT reward_id FROM guild_activity_reward_owed WHERE player_id=? AND (status<>1 OR status IS NULL) LIMIT 1",player)
            // APPLIED_PARTIAL/manual也未安全结清；只放行到账2、拒绝3、中止4、放弃6（已确认scene没见过这个序号）。
            .check("guild_asset_op","SELECT op_id FROM guild_asset_op WHERE player_id=? AND (status NOT IN(2,3,4,6) OR status IS NULL) LIMIT 1",player)
            // 帮战待入账与帮徽待退款：转换后就是他的一条发放指令。必须排在上一条之后：买断指令离开未决与记欠款是同一次提交，先查指令再查欠款，两者之间漏不过去。
            .check("guild_war_credit_owed","SELECT op_id FROM guild_war_credit_owed WHERE player_id=? LIMIT 1",player)
            .check("guild_emblem_refund_owed","SELECT purchase_op_id FROM guild_emblem_refund_owed WHERE player_id=? LIMIT 1",player)
            .check("mail_asset_op","SELECT op_id FROM mail_asset_op WHERE player_id=? AND (status NOT IN(2,3,5) OR status IS NULL) LIMIT 1",player)
            .check("player_inbox_item","SELECT player_id FROM player_inbox_item WHERE shard=? AND player_id=? AND (state IS NULL OR state NOT IN(2,3,4,5))"
                    + (removal?" AND (state IS NULL OR domain IS NULL OR NOT "+REMOVAL_VOIDED_INBOX_ITEM_SQL+")":"")+" LIMIT 1",InboxShards.rowShard(player),player);
        // 欠他的赠礼退款也属于原主：补投可能已入箱、只是行还没删，换主之后收据核不过，这一行就永远删不掉。
        if (!removal) found.check("player_inbox_gift_refund","SELECT gift_id FROM player_inbox_gift_refund WHERE shard=? AND sender_player_id=? LIMIT 1",InboxShards.rowShard(player),player);
        found.check("match_authority_ticket",removal
                    ? "SELECT t.player_id FROM match_global_ticket t LEFT JOIN match_battle_completion c ON c.battle_id=t.formation_id WHERE t.player_id=? AND "
                        + "(t.state IS NULL OR t.state<>4 AND (t.state<>3 OR c.terminal_decision IS NULL OR c.terminal_decision<>1)) LIMIT 1"
                    : "SELECT player_id FROM match_global_ticket WHERE player_id=? AND (state<>4 OR state IS NULL) LIMIT 1",player)
            // 在途的个人结算带着原主的账号与修订号，换主就永远投不出去；作废局的票当场放掉，票挡不住这一段。owner_revision=0是没有原主的旧归档。
            .check("match_battle_settlement_source","SELECT battle_id FROM match_battle_player_completion WHERE player_id=? AND (applied IS NULL OR "
                    + (removal?"applied NOT IN(0,1)":"applied<>1 AND (owner_revision IS NULL OR owner_revision<>0)")+") LIMIT 1",player)
            .check("match_spectator","SELECT player_id FROM match_global_watching WHERE player_id=? AND (state<>5 OR state IS NULL) LIMIT 1",player)
            // 邀请接受与global票在同一P事务交接。
            .check("match_challenge_invitation","SELECT challenger_id FROM match_global_challenge WHERE challenger_id=?"+undecided,player,nowMs)
            .check("match_challenge_invitation","SELECT challenger_id FROM match_global_challenge WHERE target_id=?"+undecided,player,nowMs);
    }
    public static boolean blocked(JdbcTemplate sql, long player) {
        return Boolean.TRUE.equals(sql.execute((ConnectionCallback<Boolean>)connection -> blocked(connection,player)));
    }
    /** @see #blockedForTransfer(Connection, long, Deadline) */
    public static boolean blockedForTransfer(JdbcTemplate sql, long player) {
        return Boolean.TRUE.equals(sql.execute((ConnectionCallback<Boolean>)connection -> blockedForTransfer(connection,player,Deadline.after(3000))));
    }
    /** 身份修订/归属覆盖前的经济挂起条件；角色离帮政策由调用域独立处理。 */
    public static boolean economicBlocked(Connection connection,long player)throws SQLException{return economicBlocked(connection,player,0);}
    /** Native已核原请求并在同P内写入的本次listing可排除；不得排除其它合同或任何资产腿。 */
    public static boolean economicBlocked(JdbcTemplate sql,long player,long ownListing){return Boolean.TRUE.equals(sql.execute((ConnectionCallback<Boolean>)c->economicBlocked(c,player,ownListing)));}
    private static boolean economicBlocked(Connection connection,long player,long ownListing)throws SQLException{
        var found=new Findings(connection,Deadline.after(3000),true);
        economic(found,player,ownListing);
        return !found.reasons.isEmpty();
    }
    private static String exact(String value){var result=new StringBuilder("(OCTET_LENGTH(status)="+value.length());for(int i=0;i<value.length();i++)result.append(" AND ASCII(SUBSTRING(status,").append(i+1).append(",1))=").append((int)value.charAt(i));return result.append(')').toString();}
    /**
     * 有没有挡住他的未结案合同。买、卖两侧各查一次，各走自己的 (当事人, status) 索引；写成一条 OR 就用不上 status 那一列，要读完他的全部历史合同。
     * 官方合同（kind 1）的买家身份已经不可逆地不是现在的主人时放行：引擎每一步先核合同里的原身份，对不上一条腿都不发；在途的指令另由资产指令那一条挡住。
     * 不放行的话，前主人的订单被渠道拒付之后合同停在人工，现主人的角色从此卖不掉也删不掉（C++ 仓 officialContractOfFormerOwner）。
     */
    private static boolean openContract(Connection c,long p,long own,Deadline budget)throws SQLException{
        String open=" AND (t.status IS NULL OR t.status NOT IN(7,11)) AND (?=0 OR t.commerce_id<>?) LIMIT ";
        if(exists(c,budget,"SELECT t.commerce_id FROM trade_commerce t WHERE t.seller_player_id=?"+open+"1",p,own,own))return true;
        try(var statement=prepare(c,budget,"SELECT t.kind,t.workflow_proto,p.account,p.owner_revision FROM trade_commerce t LEFT JOIN player p ON p.player_id=t.buyer_player_id WHERE t.buyer_player_id=?"
                +open+(MAX_OPEN_BUYER_CONTRACTS+1))){
            statement.setObject(1,unsigned(p));statement.setObject(2,unsigned(own));statement.setObject(3,unsigned(own));
            try(var rows=statement.executeQuery()){
                for(int seen=1;rows.next();seen++)
                    if(seen>MAX_OPEN_BUYER_CONTRACTS||rows.getInt(1)!=1||!buyerIsFormerOwner(rows.getBytes(2),rows.getString(3),rows.getString(4)))return true;
            }
        }
        return false;
    }
    /** 修订号只增不减：现在的更大，或相同而账号不同，就再也对不上了。合同缺原身份或解不开、角色行缺失、库里的修订号反而更小，都不算。 */
    static boolean buyerIsFormerOwner(byte[] workflow,String account,String ownerRevision){
        if(workflow==null||account==null||ownerRevision==null)return false;
        TradeRoleIdentity buyer;
        try{buyer=TradeCommerceWorkflow.parseFrom(workflow).getBuyerIdentity();}catch(InvalidProtocolBufferException corrupt){return false;}
        if(buyer.getOwnerRevision()==0||buyer.getAccount().isEmpty())return false;
        int newer=Long.compareUnsigned(Long.parseUnsignedLong(ownerRevision),buyer.getOwnerRevision());
        return newer>0||newer==0&&!account.equals(buyer.getAccount());
    }
    private static void economic(Findings found,long p,long own)throws SQLException{
        if(p==0||found.connection.getAutoCommit())throw new SQLException("经济挂起核验必须持同P事务");
        if(openContract(found.connection,p,own,found.budget))found.reasons.add(TRADE_COMMERCE);
        found.check("trade_asset_op","SELECT op_id FROM trade_asset_op WHERE player_id=? AND (status IS NULL OR status NOT IN(2,3,4,6) OR receipt_ack_pending IS NULL OR receipt_ack_pending<>0 OR business_consumed IS NULL OR business_consumed<>1) LIMIT 1",p)
            .check(TRADE_COMMERCE,"SELECT listing_id FROM trade_listing WHERE seller_player_id=? AND (status IS NULL OR status NOT IN(4,6,7)) AND (?=0 OR listing_id<>?) LIMIT 1",p,own,own)
            // 角色本身的寄售：还没解冻，或换主写到一半。
            .check(RoleDeletionPrecheck.BLOCKER_ROLE_LISTED,"SELECT listing_id FROM player_trade_freeze WHERE player_id=? AND (status IS NULL OR NOT("+exact("UNLOCKED")+" OR "+exact("TRANSFERRED")+")) AND (?=0 OR listing_id<>?) LIMIT 1",p,own,own)
            .check(RoleDeletionPrecheck.BLOCKER_ROLE_LISTED,"SELECT tx_id FROM player_trade_transfer WHERE player_id=? AND (status IS NULL OR NOT "+exact("APPLIED")+") LIMIT 1",p);
    }
}
