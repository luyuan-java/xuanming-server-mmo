package com.game.guild.activity;

import com.game.common.deadline.Deadline;
import com.game.guild.cache.GuildCache;
import com.game.guild.cache.GuildCacheInvalidator;
import com.game.guild.cache.InvalidationOp;
import com.game.guild.cache.pb.GuildMemberSnapshot;
import com.game.guild.push.GuildPushes;
import com.game.proto.SyncDomain;
import com.game.proto.guild.GuildChangeKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 活动写库之后的副作用：失效帮会快照、递增落地摘要、推 ACTIVITY_CHANGED（基线 afterActivityCommit、notifyTrialRoster、notifyTrialSettled）。
 *
 * <p>推送只给「界面变了、手上又没有回包」的人；{@code target} 只在历练邀请里填被邀请人，别处一律 0——客户端看到 target 是自己就弹邀请框。
 * 摘要给拉取结果会变的所有人，含操作者本人。
 *
 * <p>写库已经成功，这里任何一步出错都只记日志、不抛。线程安全。
 */
public final class ActivityEffects {

    private static final Logger log = LoggerFactory.getLogger(ActivityEffects.class);

    private static final long INVALIDATE_BUDGET_MS = 300L;
    private static final long MEMBERS_READ_BUDGET_MS = 500L;

    private final GuildCacheInvalidator invalidator;
    private final GuildCache cache;
    private final GuildPushes pushes;

    public ActivityEffects(GuildCacheInvalidator invalidator, GuildCache cache, GuildPushes pushes) {
        this.invalidator = Objects.requireNonNull(invalidator, "invalidator");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.pushes = Objects.requireNonNull(pushes, "pushes");
    }

    /**
     * 点灯、团圆参与成功。未达阈值的每盏灯只改帮会进度，不告诉别人：一次点击会放大成全帮的推送，打开活动页时自然拉得到。
     *
     * @param reachedNow   本档期这一次才达到阈值：全帮的活动页都变了
     * @param fundsGranted 这一次发了帮会资金：全帮的帮会页都变了
     */
    public void participated(long guildId, long player, boolean reachedNow, boolean fundsGranted) {
        invalidateGuild(guildId);
        // 帮贡在同一事务里记进了本人的成员行，帮会页也变
        pushes.bumpDigest(List.of(player), SyncDomain.SYNC_DOMAIN_GUILD_ACTIVITY, SyncDomain.SYNC_DOMAIN_GUILD);
        List<SyncDomain> changedForAll = new ArrayList<>(2);
        if (reachedNow) {
            changedForAll.add(SyncDomain.SYNC_DOMAIN_GUILD_ACTIVITY);
        }
        if (fundsGranted) {
            changedForAll.add(SyncDomain.SYNC_DOMAIN_GUILD);
        }
        if (changedForAll.isEmpty()) {
            return;
        }
        List<Long> others = except(members(guildId), player);
        pushes.bumpDigest(others, changedForAll.toArray(SyncDomain[]::new));
        if (reachedNow) {
            notifyChanged(guildId, player, 0, others);
        }
    }

    /** 历练发起成功：逐个告诉被邀请人（target 是他自己）。{@code roster} 首位是发起人。 */
    public void trialInvited(long guildId, List<Long> roster) {
        pushes.bumpDigest(roster, SyncDomain.SYNC_DOMAIN_GUILD_ACTIVITY);
        long initiator = roster.getFirst();
        for (long invitee : roster.subList(1, roster.size())) {
            notifyChanged(guildId, initiator, invitee, List.of(invitee));
        }
    }

    /** 历练房间给人看的状态变了（同意、拒绝、到期、开战、作废）。{@code actor} 手上有回包，不推；后台收尾填 0。 */
    public void trialRosterChanged(long guildId, long actor, List<Long> roster) {
        pushes.bumpDigest(roster, SyncDomain.SYNC_DOMAIN_GUILD_ACTIVITY);
        notifyChanged(guildId, actor, 0, except(roster, actor));
    }

    /**
     * 历练结算入账。结算没有操作者，参战的人都要推；发了帮会资金时资金与今日胜场全帮都看得到，推给全帮。
     *
     * @param rewarded 记了帮贡的人（参战者的子集）
     */
    public void trialSettled(long guildId, long initiator, List<Long> participants, List<Long> rewarded, boolean fundsGranted) {
        invalidateGuild(guildId);
        // 名单读不到时退回只告诉参战的人：帮会级数值打开界面时会再拉
        List<Long> members = fundsGranted ? members(guildId) : List.of();
        List<Long> recipients = new ArrayList<>(participants);
        recipients.addAll(members);
        pushes.bumpDigest(recipients, SyncDomain.SYNC_DOMAIN_GUILD_ACTIVITY);
        pushes.bumpDigest(members.isEmpty() ? rewarded : members, SyncDomain.SYNC_DOMAIN_GUILD);
        notifyChanged(guildId, initiator, 0, recipients);
    }

    private void invalidateGuild(long guildId) {
        invalidator.afterCommit(InvalidationOp.ACTIVITY, guildId, Deadline.after(INVALIDATE_BUDGET_MS));
    }

    private void notifyChanged(long guildId, long actor, long target, List<Long> recipients) {
        pushes.notify(GuildChangeKind.GUILD_CHANGE_KIND_ACTIVITY_CHANGED, guildId, actor, target, recipients);
    }

    private static List<Long> except(List<Long> players, long excluded) {
        return players.stream().filter(p -> p != excluded).toList();
    }

    private List<Long> members(long guildId) {
        try {
            return cache.guild(guildId, Deadline.after(MEMBERS_READ_BUDGET_MS))
                    .map(guild -> guild.getMembersList().stream().map(GuildMemberSnapshot::getPlayerId).toList())
                    .orElse(List.of());
        } catch (RuntimeException e) {
            log.warn("[guild-activity] activity committed but members of guild {} are unreadable, others not notified: {}",
                    Long.toUnsignedString(guildId), e.toString());
            return List.of();
        }
    }
}
