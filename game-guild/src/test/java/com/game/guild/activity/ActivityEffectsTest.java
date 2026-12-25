package com.game.guild.activity;

import static com.game.proto.SyncDomain.SYNC_DOMAIN_GUILD;
import static com.game.proto.SyncDomain.SYNC_DOMAIN_GUILD_ACTIVITY;
import static com.game.proto.guild.GuildChangeKind.GUILD_CHANGE_KIND_ACTIVITY_CHANGED;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.game.common.deadline.Deadline;
import com.game.guild.cache.GuildCache;
import com.game.guild.cache.GuildCacheInvalidator;
import com.game.guild.cache.InvalidationOp;
import com.game.guild.cache.pb.GuildMemberSnapshot;
import com.game.guild.cache.pb.GuildSnapshot;
import com.game.guild.push.GuildPushes;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 活动写库之后告诉谁：未达阈值只动本人；邀请的 target 是被邀请人，别处一律 0；发了帮会资金才扇出全帮。 */
class ActivityEffectsTest {

    private static final long GUILD = 11;
    private static final long ACTOR = 7;

    private final GuildCacheInvalidator invalidator = mock(GuildCacheInvalidator.class);
    private final GuildCache cache = mock(GuildCache.class);
    private final GuildPushes pushes = mock(GuildPushes.class);
    private final ActivityEffects effects = new ActivityEffects(invalidator, cache, pushes);

    private void members(long... players) {
        GuildSnapshot.Builder guild = GuildSnapshot.newBuilder().setGuildId(GUILD);
        for (long player : players) {
            guild.addMembers(GuildMemberSnapshot.newBuilder().setPlayerId(player));
        }
        when(cache.guild(eq(GUILD), any())).thenReturn(Optional.of(guild.build()));
    }

    @Test
    void 未达阈值的一盏灯只动本人() {
        effects.participated(GUILD, ACTOR, false, false);
        verify(invalidator).afterCommit(eq(InvalidationOp.ACTIVITY), eq(GUILD), any(Deadline.class));
        verify(pushes).bumpDigest(List.of(ACTOR), SYNC_DOMAIN_GUILD_ACTIVITY, SYNC_DOMAIN_GUILD);
        verifyNoMoreInteractions(pushes);
        verifyNoInteractions(cache);
    }

    @Test
    void 首次达到阈值才告诉其他人_不带target() {
        members(ACTOR, 8, 9);
        effects.participated(GUILD, ACTOR, true, true);
        var order = inOrder(invalidator, pushes);
        order.verify(invalidator).afterCommit(eq(InvalidationOp.ACTIVITY), eq(GUILD), any(Deadline.class));
        order.verify(pushes).bumpDigest(List.of(ACTOR), SYNC_DOMAIN_GUILD_ACTIVITY, SYNC_DOMAIN_GUILD);
        order.verify(pushes).bumpDigest(List.of(8L, 9L), SYNC_DOMAIN_GUILD_ACTIVITY, SYNC_DOMAIN_GUILD);
        order.verify(pushes).notify(GUILD_CHANGE_KIND_ACTIVITY_CHANGED, GUILD, ACTOR, 0, List.of(8L, 9L));
        verifyNoMoreInteractions(pushes);
    }

    @Test
    void 历练邀请逐个推给被邀请人_target是他自己() {
        effects.trialInvited(GUILD, List.of(ACTOR, 8L, 9L));
        verify(pushes).bumpDigest(List.of(ACTOR, 8L, 9L), SYNC_DOMAIN_GUILD_ACTIVITY);
        verify(pushes).notify(GUILD_CHANGE_KIND_ACTIVITY_CHANGED, GUILD, ACTOR, 8, List.of(8L));
        verify(pushes).notify(GUILD_CHANGE_KIND_ACTIVITY_CHANGED, GUILD, ACTOR, 9, List.of(9L));
        verifyNoMoreInteractions(pushes);
    }

    @Test
    void 房间状态变了_摘要给全名单_推送除操作者() {
        effects.trialRosterChanged(GUILD, 8, List.of(ACTOR, 8L, 9L));
        verify(pushes).bumpDigest(List.of(ACTOR, 8L, 9L), SYNC_DOMAIN_GUILD_ACTIVITY);
        verify(pushes).notify(GUILD_CHANGE_KIND_ACTIVITY_CHANGED, GUILD, 8, 0, List.of(ACTOR, 9L));
        verifyNoMoreInteractions(pushes);
    }

    @Test
    void 结算没发资金只告诉参战的人_发了资金告诉全帮() {
        effects.trialSettled(GUILD, ACTOR, List.of(ACTOR, 8L), List.of(8L), false);
        verify(pushes).bumpDigest(List.of(ACTOR, 8L), SYNC_DOMAIN_GUILD_ACTIVITY);
        verify(pushes).bumpDigest(List.of(8L), SYNC_DOMAIN_GUILD);
        verify(pushes).notify(GUILD_CHANGE_KIND_ACTIVITY_CHANGED, GUILD, ACTOR, 0, List.of(ACTOR, 8L));
        verifyNoInteractions(cache);

        members(ACTOR, 8, 9);
        effects.trialSettled(GUILD, ACTOR, List.of(ACTOR, 8L), List.of(8L), true);
        verify(pushes).bumpDigest(List.of(ACTOR, 8L, ACTOR, 8L, 9L), SYNC_DOMAIN_GUILD_ACTIVITY);
        verify(pushes).bumpDigest(List.of(ACTOR, 8L, 9L), SYNC_DOMAIN_GUILD);
        verify(pushes).notify(GUILD_CHANGE_KIND_ACTIVITY_CHANGED, GUILD, ACTOR, 0, List.of(ACTOR, 8L, ACTOR, 8L, 9L));
    }

    @Test
    void 名单读不到就只告诉参战的人_不抛() {
        when(cache.guild(eq(GUILD), any())).thenThrow(new IllegalStateException("redis down"));
        effects.trialSettled(GUILD, ACTOR, List.of(ACTOR, 8L), List.of(ACTOR), true);
        verify(pushes).bumpDigest(List.of(ACTOR), SYNC_DOMAIN_GUILD);
        verify(pushes).notify(GUILD_CHANGE_KIND_ACTIVITY_CHANGED, GUILD, ACTOR, 0, List.of(ACTOR, 8L));
    }
}
