package com.game.guild.war;

import static com.game.proto.guild.GuildWarTargetKind.GUILD_WAR_TARGET_KIND_BOUNTY;
import static com.game.proto.guild.GuildWarTargetKind.GUILD_WAR_TARGET_KIND_FIELD_PLAYER;
import static com.game.proto.guild.GuildWarTargetKind.GUILD_WAR_TARGET_KIND_LIVE_PLAYER;
import static com.game.proto.guild.GuildWarTargetKind.GUILD_WAR_TARGET_KIND_QUICK_AUTO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.guild.rules.GuildTips;
import com.game.guild.war.GuildWarRoster.Fighter;
import com.game.guild.war.GuildWarRoster.Grievance;
import com.game.guild.war.GuildWarRoster.LevelCheck;
import com.game.guild.war.GuildWarRoster.LostBattle;
import com.game.guild.war.GuildWarRoster.Refused;
import com.game.guild.war.GuildWarRoster.Roster;
import com.game.guild.war.GuildWarService.SceneLocation;
import com.game.guild.war.GuildWarService.Team;
import com.game.guild.war.GuildWarStore.BattleRow;
import com.game.guild.war.GuildWarStore.PlayerGuild;
import com.game.guild.war.GuildWarStore.PlayerStance;
import com.game.proto.guild.GuildWarTargetKind;
import com.game.proto.match.ActivityBattleReject;
import com.game.proto.match.StartGuildWarBattleResponse;
import com.game.table.TeamErrorTip;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** 参战名单规则：谁能被点、双方各上哪几个人、谁能发追杀令、收益递减按谁数。对照权威仓 {@code war_roster_test.go}。 */
final class GuildWarRosterTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long OURS = 10;
    private static final long THEIRS = 20;
    private static final long THIRD = 30;

    private static final GuildWarTargetKind FIELD = GUILD_WAR_TARGET_KIND_FIELD_PLAYER;
    private static final GuildWarTargetKind LIVE = GUILD_WAR_TARGET_KIND_LIVE_PLAYER;
    private static final GuildWarTargetKind BOUNTY = GUILD_WAR_TARGET_KIND_BOUNTY;

    /** 一名够等级、带着战意、站在普通野外的玩家；用例只改他身上要测的那一项。 */
    private static final class Draft {
        private long guildId;
        private boolean sameZone = true;
        private LevelCheck level = LevelCheck.REACHED;
        private boolean peace;
        private boolean openChallenge;
        private long protectUntilMs;
        private long battleId;
        private SceneLocation scene = new SceneLocation(5, 1, 500, 1);
        private int leylineId;
    }

    private static final List<Consumer<Draft>> READY = List.of();
    private static final Consumer<Draft> PEACE = p -> p.peace = true;
    private static final Consumer<Draft> OPEN = p -> p.openChallenge = true;
    private static final Consumer<Draft> GUILDLESS = p -> p.guildId = 0;
    private static final Consumer<Draft> OF_OUR_GUILD = p -> p.guildId = OURS;
    private static final Consumer<Draft> OF_THIRD_GUILD = p -> p.guildId = THIRD;
    private static final Consumer<Draft> OTHER_ZONE = p -> p.sameZone = false;
    private static final Consumer<Draft> LOW_LEVEL = p -> p.level = LevelCheck.TOO_LOW;
    private static final Consumer<Draft> LEVEL_UNREAD = p -> p.level = LevelCheck.UNREAD;
    private static final Consumer<Draft> OFFLINE = p -> p.scene = SceneLocation.NOWHERE;
    private static final Consumer<Draft> OTHER_CHANNEL = p -> p.scene = new SceneLocation(5, 2, 501, 1);
    private static final Consumer<Draft> IN_MAIN_CITY = p -> p.scene = new SceneLocation(GuildWarRules.SAFE_ZONE_SCENE_ID, 1, 500, 1);
    private static final Consumer<Draft> ON_LEYLINE = p -> p.leylineId = 2;
    private static final Consumer<Draft> PROTECTED = p -> p.protectUntilMs = NOW + 1;
    private static final Consumer<Draft> FIGHTING = p -> p.battleId = 5001;

    private static Fighter fighter(long guildId, List<Consumer<Draft>> changes) {
        Draft draft = new Draft();
        draft.guildId = guildId;
        changes.forEach(change -> change.accept(draft));
        return new Fighter(new PlayerGuild(draft.guildId, 1, "guild-" + draft.guildId), draft.sameZone, draft.level,
                new PlayerStance(draft.peace, draft.openChallenge, draft.protectUntilMs, 0, 0, 0L, 0L), draft.battleId, draft.scene, draft.leylineId);
    }

    // ================================================================ 点谁

    private record Aim(String name, GuildWarTargetKind kind, List<Consumer<Draft>> self, List<Consumer<Draft>> target, int tip) {
    }

    @Test
    void 能不能点中他_当面点看同一条分线_隔空点看他挂没挂牌_追杀两样占一样就行() {
        for (Aim aim : List.of(
                new Aim("当面点", FIELD, READY, READY, 0),
                new Aim("当面点，不在一条分线", FIELD, READY, List.of(OTHER_CHANNEL), GuildTips.WAR_TARGET_OFFLINE),
                new Aim("当面点，在主城", FIELD, List.of(IN_MAIN_CITY), List.of(IN_MAIN_CITY), GuildTips.WAR_SAFE_ZONE),
                new Aim("面板点没挂牌的人", LIVE, READY, READY, GuildTips.WAR_TARGET_OFFLINE),
                new Aim("面板点挂牌的人", LIVE, READY, List.of(OPEN, OTHER_CHANNEL), 0),
                new Aim("面板点挂牌的人，在主城", LIVE, READY, List.of(OPEN, IN_MAIN_CITY), 0),
                new Aim("面板点灵脉图上的人", LIVE, READY, List.of(ON_LEYLINE, OTHER_CHANNEL), 0),
                new Aim("一键开战同面板点人", GUILD_WAR_TARGET_KIND_QUICK_AUTO, READY, READY, GuildTips.WAR_TARGET_OFFLINE),
                new Aim("追杀，追到身边", BOUNTY, READY, READY, 0),
                new Aim("追杀，隔着分线", BOUNTY, READY, List.of(OTHER_CHANNEL), GuildTips.WAR_TARGET_OFFLINE),
                new Aim("追杀，他挂着牌", BOUNTY, READY, List.of(OPEN, OTHER_CHANNEL), 0),
                new Aim("追杀，他躲在主城", BOUNTY, READY, List.of(OPEN, IN_MAIN_CITY), GuildTips.WAR_SAFE_ZONE),
                new Aim("同帮", FIELD, READY, List.of(OF_OUR_GUILD), GuildTips.WAR_SAME_GUILD),
                new Aim("没入帮", FIELD, READY, List.of(GUILDLESS), GuildTips.WAR_TARGET_OFFLINE),
                new Aim("别区的帮", LIVE, READY, List.of(OPEN, OTHER_ZONE), GuildTips.WAR_TARGET_OFFLINE),
                new Aim("没到门槛", FIELD, READY, List.of(LOW_LEVEL), GuildTips.WAR_TARGET_OFFLINE),
                new Aim("等级没读到", FIELD, READY, List.of(LEVEL_UNREAD), GuildTips.WAR_SERVICE_BUSY),
                new Aim("离线", LIVE, READY, List.of(OPEN, OFFLINE), GuildTips.WAR_TARGET_OFFLINE),
                new Aim("和平免战", FIELD, READY, List.of(PEACE), GuildTips.WAR_TARGET_PEACE_MODE),
                new Aim("战后保护", LIVE, READY, List.of(OPEN, PROTECTED), GuildTips.WAR_TARGET_PROTECTED),
                new Aim("正在打", FIELD, READY, List.of(FIGHTING), GuildTips.WAR_TARGET_IN_BATTLE))) {
            assertThat(GuildWarRoster.targetTip(aim.kind(), fighter(OURS, aim.self()), fighter(THEIRS, aim.target()), NOW))
                    .as(aim.name()).isEqualTo(aim.tip());
        }
    }

    @Test
    void 发起人自己_开着免战或没到门槛不行_等级没读到说稍后再试() {
        assertThat(GuildWarRoster.selfTip(fighter(OURS, READY))).isZero();
        assertThat(GuildWarRoster.selfTip(fighter(OURS, List.of(PEACE)))).isEqualTo(GuildTips.WAR_SELF_PEACE_MODE);
        assertThat(GuildWarRoster.selfTip(fighter(OURS, List.of(LOW_LEVEL)))).isEqualTo(GuildTips.WAR_LEVEL_TOO_LOW);
        assertThat(GuildWarRoster.selfTip(fighter(OURS, List.of(LEVEL_UNREAD)))).isEqualTo(GuildTips.WAR_SERVICE_BUSY);
    }

    // ================================================================ 双方名单

    /** 1、2、3 是一队（1 是队长），11、12、13 是一队（11 是队长）；1 号点 11 号。 */
    private static final Map<Long, Team> BOTH = Map.of(1L, new Team(1, List.of(1L, 2L, 3L)), 11L, new Team(11, List.of(12L, 11L, 13L)));
    private static final Map<Long, Team> SOLO = Map.of();
    private static final Map<Long, List<Consumer<Draft>>> ALL_READY = Map.of();

    private static Roster resolve(GuildWarTargetKind kind, Map<Long, Team> teams, Map<Long, List<Consumer<Draft>>> changes) {
        Map<Long, Fighter> fighters = new HashMap<>();
        for (long id : List.of(1L, 2L, 3L, 11L, 12L, 13L)) {
            fighters.put(id, fighter(id < 10 ? OURS : THEIRS, changes.getOrDefault(id, List.of())));
        }
        return GuildWarRoster.resolve(kind, 1, 11, teams, fighters, NOW);
    }

    private record Formed(String name, GuildWarTargetKind kind, Map<Long, Team> teams, Map<Long, List<Consumer<Draft>>> players,
                          List<Long> attackers, List<Long> defenders, int leylineId) {
    }

    @Test
    void 名单_当面点带上身边的队友_隔空只带同样挂牌的_第三个帮的不拉也不拦() {
        for (Formed formed : List.of(
                new Formed("单挑", FIELD, SOLO, ALL_READY, List.of(1L), List.of(11L), 0),
                new Formed("两队当面打", FIELD, BOTH, ALL_READY, List.of(1L, 2L, 3L), List.of(11L, 12L, 13L), 0),
                new Formed("灵脉图上记下灵脉", FIELD, SOLO, Map.of(11L, List.of(ON_LEYLINE)), List.of(1L), List.of(11L), 2),
                new Formed("面板点人不要求队友在身边", LIVE, BOTH, Map.of(2L, List.of(OTHER_CHANNEL), 11L, List.of(OPEN)),
                        List.of(1L, 2L, 3L), List.of(11L), 0),
                new Formed("灵脉图上不限人数差", FIELD, BOTH,
                        Map.of(11L, List.of(ON_LEYLINE), 12L, List.of(OFFLINE), 13L, List.of(OTHER_CHANNEL)),
                        List.of(1L, 2L, 3L), List.of(11L), 2),
                new Formed("第三个帮的队友不拉也不拦", FIELD, BOTH, Map.of(12L, List.of(OF_THIRD_GUILD)),
                        List.of(1L, 2L, 3L), List.of(11L, 13L), 0),
                new Formed("隔空只拉同样挂牌的队友", LIVE, BOTH, Map.of(11L, List.of(OPEN), 12L, List.of(OPEN)),
                        List.of(1L, 2L, 3L), List.of(11L, 12L), 0))) {
            assertThat(resolve(formed.kind(), formed.teams(), formed.players())).as(formed.name())
                    .isEqualTo(new Roster(formed.attackers(), formed.defenders(), THEIRS, formed.kind() == FIELD, formed.leylineId()));
        }
    }

    @Test
    void 追杀榜上点人_他隔空点不到就是追到了身边_当场的人数规矩照算() {
        assertThat(resolve(BOUNTY, SOLO, ALL_READY).onSite()).isTrue();
        assertThat(resolve(BOUNTY, SOLO, Map.of(11L, List.of(OPEN, OTHER_CHANNEL))).onSite()).isFalse();
    }

    private record Rejected(String name, GuildWarTargetKind kind, Map<Long, Team> teams, Map<Long, List<Consumer<Draft>>> players,
                            int tip, long offender, long battleId) {
    }

    @Test
    void 名单凑不成_说清是谁不行() {
        Map<Long, Team> notLeader = Map.of(1L, new Team(2, List.of(1L, 2L)));
        for (Rejected rejected : List.of(
                new Rejected("被点的人开着免战", BOUNTY, SOLO, Map.of(11L, List.of(ON_LEYLINE, PEACE)), GuildTips.WAR_TARGET_PEACE_MODE, 11, 0),
                new Rejected("被点的人正在打", FIELD, SOLO, Map.of(11L, List.of(FIGHTING)), GuildTips.WAR_TARGET_IN_BATTLE, 11, 5001),
                new Rejected("不是队长", FIELD, notLeader, ALL_READY, TeamErrorTip.team_error.kTeamNotLeader_VALUE, 0, 0),
                new Rejected("队友是别帮的", FIELD, BOTH, Map.of(3L, List.of(OF_THIRD_GUILD)), GuildTips.WAR_TEAM_INVALID, 3, 0),
                new Rejected("队友开着免战", FIELD, BOTH, Map.of(2L, List.of(PEACE)), GuildTips.WAR_TEAM_INVALID, 2, 0),
                new Rejected("队友没到门槛", FIELD, BOTH, Map.of(2L, List.of(LOW_LEVEL)), GuildTips.WAR_TEAM_INVALID, 2, 0),
                new Rejected("队友等级没读到", FIELD, BOTH, Map.of(2L, List.of(LEVEL_UNREAD)), GuildTips.WAR_SERVICE_BUSY, 0, 0),
                new Rejected("队友不在一条分线", FIELD, BOTH, Map.of(2L, List.of(OTHER_CHANNEL)), GuildTips.WAR_TEAM_INVALID, 2, 0),
                new Rejected("对方队里有没入帮的", FIELD, BOTH, Map.of(12L, List.of(GUILDLESS)), GuildTips.WAR_TEAM_INVALID, 12, 0),
                new Rejected("对方队里有我们的人", FIELD, BOTH, Map.of(13L, List.of(OF_OUR_GUILD)), GuildTips.WAR_TEAM_INVALID, 13, 0),
                new Rejected("对方队友离线或不在身边不算", FIELD, BOTH,
                        Map.of(12L, List.of(GUILDLESS, OFFLINE), 13L, List.of(PEACE, OTHER_CHANNEL)), GuildTips.WAR_TEAM_SIZE_EXCEEDS_ROAD_LIMIT, 0, 0),
                new Rejected("对方队友在保护期", FIELD, BOTH, Map.of(12L, List.of(PROTECTED)), GuildTips.WAR_TARGET_PROTECTED, 12, 0),
                new Rejected("对方队友正在打", FIELD, BOTH, Map.of(13L, List.of(FIGHTING)), GuildTips.WAR_TARGET_IN_BATTLE, 13, 5001))) {
            assertThatThrownBy(() -> resolve(rejected.kind(), rejected.teams(), rejected.players()), rejected.name())
                    .isInstanceOfSatisfying(Refused.class, refused -> assertThat(List.of((long) refused.tipId, refused.offenderId, refused.battleId))
                            .containsExactly((long) rejected.tip(), rejected.offender(), rejected.battleId()));
        }
    }

    private static List<Long> startRefusal(ActivityBattleReject reject, long offender) {
        Refused refused = GuildWarRoster.startRefusal(StartGuildWarBattleResponse.newBuilder().setReject(reject)
                .setOffenderPlayerId(offender).setOffenderBattleId(9).build(), List.of(1L, 2L));
        return List.of((long) refused.tipId, refused.offenderId, refused.battleId);
    }

    @Test
    void 撮合不开局_怪对人_自己的队友不行就说队伍里有人不行() {
        ActivityBattleReject inBattle = ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_IN_BATTLE;
        ActivityBattleReject offline = ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_OFFLINE;
        ActivityBattleReject notReady = ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_NOT_READY;
        assertThat(startRefusal(inBattle, 11)).containsExactly((long) GuildTips.WAR_TARGET_IN_BATTLE, 11L, 9L);
        assertThat(startRefusal(offline, 11)).containsExactly((long) GuildTips.WAR_TARGET_OFFLINE, 11L, 9L);
        assertThat(startRefusal(notReady, 11)).as("在排别的队").containsExactly((long) GuildTips.WAR_TARGET_OFFLINE, 11L, 9L);
        assertThat(startRefusal(inBattle, 2)).containsExactly((long) GuildTips.WAR_TEAM_INVALID, 2L, 9L);
        assertThat(startRefusal(notReady, 2)).containsExactly((long) GuildTips.WAR_TEAM_INVALID, 2L, 9L);
        assertThat(startRefusal(notReady, 1)).as("发起人自己还没进到图里").containsExactly((long) GuildTips.WAR_SERVICE_BUSY, 1L, 9L);
        assertThat(startRefusal(ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL, 0))
                .containsExactly((long) GuildTips.WAR_SERVICE_BUSY, 0L, 9L);
    }

    // ================================================================ 过节与仇敌

    private static BattleRow battle(long battleId, long attackerGuild, long defenderGuild, int outcome, byte[] summary) {
        return new BattleRow(battleId, 1, 1, 0, 0L, attackerGuild, defenderGuild, outcome, 5, 0, 0, 0, 0, 0L, 0L, 0L, 100,
                0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, summary, NOW);
    }

    private static BattleRow battle(long battleId, long attackerGuild, long defenderGuild, int outcome, List<Long> attackers, List<Long> defenders) {
        return battle(battleId, attackerGuild, defenderGuild, outcome, new GuildWarBattleSummary("", "",
                attackers.stream().map(id -> "p" + id).toList(), defenders.stream().map(id -> "p" + id).toList(), attackers, defenders,
                false, false, false, List.of()).encode());
    }

    @Test
    void 仇敌录与发追杀令看同一批败局_只认赢过本帮的那一方_受害者是输方在场的人() {
        List<BattleRow> battles = List.of(
                battle(1, THEIRS, OURS, 1, List.of(11L, 12L), List.of(1L)),
                battle(2, OURS, THEIRS, 2, List.of(2L), List.of(11L)), // 又输给 11 号：仇敌录只留最近的那一局
                battle(3, THIRD, OURS, 1, List.of(21L), List.of()), // 守旗阵被踢：没有在场的受害者
                battle(4, OURS, THEIRS, 1, List.of(1L), List.of(13L)), // 我们赢
                battle(5, THEIRS, THIRD, 1, List.of(14L), List.of(21L)), // 与本帮无关
                battle(6, OURS, 0, 2, List.of(1L), List.of())); // 输给灵脉守卫
        Map.of(11L, new Grievance(true, true), 12L, new Grievance(true, true), 21L, new Grievance(true, false),
                13L, new Grievance(false, false), 14L, new Grievance(false, false)).forEach((target, grievance) ->
                assertThat(GuildWarRoster.grievanceOf(battles, OURS, target, 1)).as("target %d", target).isEqualTo(grievance));

        List<LostBattle> enemies = GuildWarRoster.recentEnemies(battles, OURS);
        assertThat(enemies).extracting(lost -> lost.battle().battleId()).containsExactly(1L, 3L);
        assertThat(enemies).extracting(lost -> lost.winner().firstId()).containsExactly(11L, 21L);
        assertThat(enemies).extracting(lost -> lost.winner().firstName()).containsExactly("p11", "p21");
        assertThat(enemies).extracting(lost -> lost.loser().firstId()).containsExactly(1L, 0L);
        assertThat(enemies).extracting(lost -> lost.loser().firstName()).containsExactly("p1", "");
    }

    @Test
    void 能不能对他发追杀令_离线与免战都不碍事_同帮别区没入帮的不行() {
        assertThat(GuildWarRoster.bountyTargetTip(fighter(THEIRS, List.of(PEACE, OFFLINE)), OURS)).isZero();
        assertThat(GuildWarRoster.bountyTargetTip(fighter(OURS, READY), OURS)).isEqualTo(GuildTips.WAR_SAME_GUILD);
        for (Consumer<Draft> unfit : List.of(LOW_LEVEL, GUILDLESS, OTHER_ZONE)) {
            assertThat(GuildWarRoster.bountyTargetTip(fighter(THEIRS, List.of(unfit)), OURS)).isEqualTo(GuildTips.WAR_BOUNTY_INVALID_TARGET);
        }
        assertThat(GuildWarRoster.bountyTargetTip(fighter(THEIRS, List.of(LEVEL_UNREAD)), OURS)).isEqualTo(GuildTips.WAR_SERVICE_BUSY);
    }

    // ================================================================ 收益递减按人数

    @Test
    void 排回开战时冻结的次序_不在名单里的留在后面() {
        assertThat(GuildWarRoster.inFrozenOrder(List.of(3L, 5L, 7L), List.of(7L, 3L, 5L))).as("发起人角色号最大，照样排第一").containsExactly(7L, 3L, 5L);
        assertThat(GuildWarRoster.inFrozenOrder(List.of(3L, 5L, 7L), List.of(7L))).containsExactly(7L, 3L, 5L);
        assertThat(GuildWarRoster.inFrozenOrder(List.of(3L, 5L), List.of())).containsExactly(3L, 5L);
    }

    @Test
    void 递减数的是最常见的一对对手与上得最多的一名攻方_同队的人不加在一起() {
        List<BattleRow> battles = List.of(
                battle(1, OURS, THEIRS, 1, List.of(1L, 2L), List.of(3L)),
                battle(2, THEIRS, OURS, 1, List.of(3L), List.of(1L)), // 反方向也算
                battle(3, OURS, THEIRS, 1, List.of(1L), List.of(4L)),
                battle(4, OURS, THEIRS, 1, List.of(2L), List.of(3L)),
                battle(5, OURS, THEIRS, 1, List.of(1L), List.of()), // 守旗阵：守方是电脑
                battle(6, OURS, THEIRS, 1, "{bad".getBytes(StandardCharsets.UTF_8))); // 摘要解不开的不算
        assertThat(GuildWarRoster.mostRepeatedPairing(battles, List.of(1L), List.of(3L))).isEqualTo(2);
        assertThat(GuildWarRoster.mostRepeatedPairing(battles, List.of(3L), List.of(1L))).isEqualTo(2);
        assertThat(GuildWarRoster.mostRepeatedPairing(battles, List.of(1L), List.of(5L))).isZero();
        assertThat(GuildWarRoster.mostRepeatedPairing(battles, List.of(1L, 2L), List.of(3L, 4L))).as("1-3、2-3 各两场，1-4 一场，不是五场").isEqualTo(2);
        assertThat(GuildWarRoster.mostSiegesByOneAttacker(battles, List.of(1L))).isEqualTo(3);
        assertThat(GuildWarRoster.mostSiegesByOneAttacker(battles, List.of(2L, 1L))).isEqualTo(3);
        assertThat(GuildWarRoster.mostSiegesByOneAttacker(battles, List.of(4L))).as("只当过守方").isZero();
    }
}
