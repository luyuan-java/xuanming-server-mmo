package com.game.guild.war;

import com.game.guild.rules.GuildTips;
import com.game.guild.war.GuildWarService.SceneLocation;
import com.game.guild.war.GuildWarService.Team;
import com.game.guild.war.GuildWarStore.BattleRow;
import com.game.guild.war.GuildWarStore.PlayerGuild;
import com.game.guild.war.GuildWarStore.PlayerStance;
import com.game.proto.eBattleOutcome;
import com.game.proto.guild.GuildWarTargetKind;
import com.game.proto.match.StartGuildWarBattleResponse;
import com.game.table.TeamErrorTip;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 帮战开局的参战资格与名单：谁能被点、双方各上哪几个人，以及凭近期对局认仇敌、数收益递减（对齐权威仓
 * {@code go/guild/internal/logic/war_roster.go}）。全是纯函数；要用的事实由 {@link GuildWarService} 一批读齐，候选再多、队伍再大，每样都只读一次。
 */
final class GuildWarRoster {

    /** 近多久里打赢过本帮的人可以被本帮发追杀令；仇敌录是同一个窗口。 */
    static final long GRIEVANCE_WINDOW_MS = 24 * 3600 * 1000L;

    /** 业务拒绝：提示码、因为谁、他正在打哪一局（没有就是 0）。 */
    static final class Refused extends RuntimeException {
        final int tipId;
        final long offenderId;
        final long battleId;

        Refused(int tipId) {
            this(tipId, 0L, 0L);
        }

        Refused(int tipId, long offenderId, long battleId) {
            super("tip " + tipId, null, false, false);
            this.tipId = tipId;
            this.offenderId = offenderId;
            this.battleId = battleId;
        }
    }

    /** 一名玩家的等级对照参战门槛的结论。没读到单独算一种：既不能当他够格，也不能当他不够格。 */
    enum LevelCheck { UNREAD, TOO_LOW, REACHED }

    /**
     * 判一名玩家能不能参战要用到的全部事实。
     *
     * @param sameZone  他的帮与发起人的帮同区（合服后按最终区）
     * @param battleId  正在打的那一局；0 = 没在打
     * @param scene     不在线是 {@link SceneLocation#NOWHERE}
     * @param leylineId 正站在本区哪座灵脉的图上；0 = 不在
     */
    record Fighter(PlayerGuild guild, boolean sameZone, LevelCheck level, PlayerStance stance, long battleId, SceneLocation scene,
                   int leylineId) {

        boolean online() {
            return scene.sceneId() != 0L;
        }

        boolean inSafeZone() {
            return online() && GuildWarRules.isSafeZoneScene(scene.sceneConfigId());
        }

        /** 能不能隔空点他。挂着「迎战」的，或者带着战意站在本区灵脉图上的可以；其余的人只能在身边当面点。 */
        boolean challengeableRemotely() {
            return online() && !stance.peaceMode() && (stance.openChallenge() || leylineId != 0);
        }

        /** 规则不许把他拖进帮战：没入帮、没到等级门槛，或开着和平免战。 */
        boolean exempt() {
            return guild.guildId() == 0L || level == LevelCheck.TOO_LOW || stance.peaceMode();
        }
    }

    /**
     * 一局真人帮战的名单。
     *
     * @param attackers 发起人排第一
     * @param defenders 被点的人排第一
     * @param onSite    当面点的（双方在同一条分线上）；false = 隔空点名
     * @param leylineId 当面点时双方所在的灵脉；0 = 普通野外
     */
    record Roster(List<Long> attackers, List<Long> defenders, long defenderGuildId, boolean onSite, int leylineId) {
    }

    private GuildWarRoster() {
    }

    // ================================================================ 参战资格

    /** 发起人自己能不能开战；0 = 能。 */
    static int selfTip(Fighter self) {
        if (self.stance().peaceMode()) {
            return GuildTips.WAR_SELF_PEACE_MODE;
        }
        return switch (self.level()) {
            case TOO_LOW -> GuildTips.WAR_LEVEL_TOO_LOW;
            case UNREAD -> GuildTips.WAR_SERVICE_BUSY;
            case REACHED -> 0;
        };
    }

    /**
     * self 能不能按 kind 点中 target；0 = 能。只看被点的这一个人，他的队友由 {@link #defendersOf} 判。
     * <ul>
     *   <li>当面点（FIELD_PLAYER）：两人在同一条分线上，都不在主城；</li>
     *   <li>追杀榜（BOUNTY）：目标不在主城；要么追到同一条分线上，要么他正开着能隔空点的状态；</li>
     *   <li>面板点人与一键开战：目标正开着能隔空点的状态，站在哪里都行。</li>
     * </ul>
     */
    static int targetTip(GuildWarTargetKind kind, Fighter self, Fighter target, long nowMs) {
        long targetGuild = target.guild().guildId();
        if (targetGuild != 0L && targetGuild == self.guild().guildId()) {
            return GuildTips.WAR_SAME_GUILD;
        }
        if (!target.online() || targetGuild == 0L || !target.sameZone() || target.level() == LevelCheck.TOO_LOW) {
            return GuildTips.WAR_TARGET_OFFLINE; // 这个码的意思是「已离线或不在可挑战状态」
        }
        if (target.level() == LevelCheck.UNREAD) {
            return GuildTips.WAR_SERVICE_BUSY;
        }
        if (target.stance().peaceMode()) {
            return GuildTips.WAR_TARGET_PEACE_MODE;
        }
        boolean sameChannel = self.scene().sceneId() == target.scene().sceneId();
        boolean safeZone = false;
        boolean reachable;
        switch (kind) {
            case GUILD_WAR_TARGET_KIND_FIELD_PLAYER -> {
                safeZone = self.inSafeZone() || target.inSafeZone();
                reachable = sameChannel;
            }
            case GUILD_WAR_TARGET_KIND_BOUNTY -> {
                safeZone = target.inSafeZone();
                reachable = sameChannel || target.challengeableRemotely();
            }
            default -> reachable = target.challengeableRemotely();
        }
        if (safeZone) {
            return GuildTips.WAR_SAFE_ZONE;
        }
        if (!reachable) {
            return GuildTips.WAR_TARGET_OFFLINE;
        }
        if (nowMs < target.stance().protectUntilMs()) {
            return GuildTips.WAR_TARGET_PROTECTED;
        }
        return target.battleId() != 0L ? GuildTips.WAR_TARGET_IN_BATTLE : 0;
    }

    // ================================================================ 双方名单

    /**
     * 进攻方名单：没组队（team 为 null）就是本人；组着队时只有队长能点，全队一起上。队友都要同帮、够等级、没开免战，当面点人时还要在同一条分线上。
     * 离线和正在打的队友由撮合开局前逐人核。
     */
    static List<Long> attackersOf(Map<Long, Fighter> fighters, Team team, long selfId, boolean onSite) {
        List<Long> attackers = new ArrayList<>(List.of(selfId));
        if (team == null) {
            return attackers;
        }
        if (team.leaderId() != selfId) {
            throw new Refused(TeamErrorTip.team_error.kTeamNotLeader_VALUE); // 复用组队的「只有队长可以执行此操作」
        }
        Fighter self = fighters.get(selfId);
        for (long id : team.memberIds()) {
            if (id == selfId) {
                continue;
            }
            Fighter mate = fighters.get(id);
            if (mate.guild().guildId() != self.guild().guildId() || mate.exempt()
                    || (onSite && mate.scene().sceneId() != self.scene().sceneId())) {
                throw new Refused(GuildTips.WAR_TEAM_INVALID, id, 0L);
            }
            if (mate.level() == LevelCheck.UNREAD) {
                throw new Refused(GuildTips.WAR_SERVICE_BUSY);
            }
            attackers.add(id);
        }
        return attackers;
    }

    /**
     * 防守方名单。跟着被点的人一起上的，是他此刻在一块的队友：当面点时在同一条分线上的，隔空点名时在线的。
     *
     * <p>在一块的队友里有人没入帮、没到门槛、开着免战，或是进攻方的同帮，整局不开。不在一块的队友不拉进来，也不拦着：不然队里挂一个没入帮的小号，
     * 就永远没人点得动他。隔空点名时，自己没开着能隔空点的状态的队友也不拉，他没答应过被隔空拉走。第三个帮的队友同样不拉也不拦：
     * 一局帮战的奖励、战功和榜单只记攻守两个帮，他进来了没有账可记。
     */
    static List<Long> defendersOf(Map<Long, Fighter> fighters, Team team, long targetId, long attackerGuildId, boolean onSite, long nowMs) {
        List<Long> defenders = new ArrayList<>(List.of(targetId));
        if (team == null) {
            return defenders;
        }
        Fighter target = fighters.get(targetId);
        for (long id : team.memberIds()) {
            Fighter mate = fighters.get(id);
            if (id == targetId || !mate.online() || (onSite && mate.scene().sceneId() != target.scene().sceneId())) {
                continue;
            }
            if (mate.exempt() || mate.guild().guildId() == attackerGuildId) {
                throw new Refused(GuildTips.WAR_TEAM_INVALID, id, 0L);
            }
            if (mate.level() == LevelCheck.UNREAD) {
                throw new Refused(GuildTips.WAR_SERVICE_BUSY);
            }
            if (mate.guild().guildId() != target.guild().guildId() || (!onSite && !mate.challengeableRemotely())) {
                continue;
            }
            if (nowMs < mate.stance().protectUntilMs()) {
                throw new Refused(GuildTips.WAR_TARGET_PROTECTED, id, 0L);
            }
            if (mate.battleId() != 0L) {
                throw new Refused(GuildTips.WAR_TARGET_IN_BATTLE, id, mate.battleId());
            }
            defenders.add(id);
        }
        return defenders;
    }

    /** selfId 按 kind 点 targetId 开一局的双方名单；开不了抛 {@link Refused}。发起人自己的资格由 {@link #selfTip} 判。 */
    static Roster resolve(GuildWarTargetKind kind, long selfId, long targetId, Map<Long, Team> teams, Map<Long, Fighter> fighters, long nowMs) {
        Fighter self = fighters.get(selfId);
        Fighter target = fighters.get(targetId);
        int refusal = targetTip(kind, self, target, nowMs);
        if (refusal != 0) {
            throw new Refused(refusal, targetId, target.battleId());
        }
        // 从追杀榜点一个不能隔空点的人，就是追到了他身边。
        boolean onSite = kind == GuildWarTargetKind.GUILD_WAR_TARGET_KIND_FIELD_PLAYER
                || (kind == GuildWarTargetKind.GUILD_WAR_TARGET_KIND_BOUNTY && !target.challengeableRemotely());
        List<Long> attackers = attackersOf(fighters, teams.get(selfId), selfId, onSite);
        List<Long> defenders = defendersOf(fighters, teams.get(targetId), targetId, self.guild().guildId(), onSite, nowMs);
        int leylineId = onSite ? target.leylineId() : 0;
        // 普通野外路上最多比对方多一个人；灵脉图上不限。
        if (onSite && leylineId == 0 && attackers.size() > defenders.size() + 1) {
            throw new Refused(GuildTips.WAR_TEAM_SIZE_EXCEEDS_ROAD_LIMIT);
        }
        return new Roster(attackers, defenders, target.guild().guildId(), onSite, leylineId);
    }

    /** 撮合不开局的原因换成给发起人的答复。出问题的是自己队友时说「队伍里有人不行」，不说成目标不行。 */
    static Refused startRefusal(StartGuildWarBattleResponse reply, List<Long> attackers) {
        long offender = reply.getOffenderPlayerId();
        boolean ownMate = attackers.indexOf(offender) > 0;
        int tip = switch (reply.getReject()) {
            case ACTIVITY_BATTLE_REJECT_MEMBER_IN_BATTLE -> ownMate ? GuildTips.WAR_TEAM_INVALID : GuildTips.WAR_TARGET_IN_BATTLE;
            case ACTIVITY_BATTLE_REJECT_MEMBER_OFFLINE -> ownMate ? GuildTips.WAR_TEAM_INVALID : GuildTips.WAR_TARGET_OFFLINE;
            // 在排别的队，或还没进到地图里；是发起人自己的话请他稍后再试
            case ACTIVITY_BATTLE_REJECT_MEMBER_NOT_READY -> ownMate ? GuildTips.WAR_TEAM_INVALID
                    : offender == attackers.get(0) ? GuildTips.WAR_SERVICE_BUSY : GuildTips.WAR_TARGET_OFFLINE;
            default -> GuildTips.WAR_SERVICE_BUSY;
        };
        return new Refused(tip, offender, reply.getOffenderBattleId());
    }

    // ================================================================ 过节与仇敌

    /** 一局帮战里的一方。昵称是结算时的快照，与 ids 按下标对应，查不到的是空串。 */
    record Side(long guildId, List<Long> ids, List<String> names) {
        /** 这一方的首人：发起人，或被点的那个人。没有真人的一方（守旗阵、灵脉守卫）是 0。 */
        long firstId() {
            return ids.isEmpty() ? 0L : ids.get(0);
        }

        String firstName() {
            return ids.isEmpty() || names.isEmpty() ? "" : names.get(0);
        }
    }

    /** 某帮打输的一局：赢的一方与输的一方（本帮）。 */
    record LostBattle(BattleRow battle, Side winner, Side loser) {
    }

    /** guildId 打输的一局；赢、平、没参战都为空。 */
    static Optional<LostBattle> lostBattle(BattleRow battle, long guildId) {
        GuildWarBattleSummary sum = GuildWarBattleSummary.decode(battle.summaryPayload());
        Side attacker = new Side(battle.attackerGuildId(), sum.attackerIds(), sum.attackerNames());
        Side defender = new Side(battle.defenderGuildId(), sum.defenderIds(), sum.defenderNames());
        if (battle.outcome() == eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN_VALUE && defender.guildId() == guildId) {
            return Optional.of(new LostBattle(battle, attacker, defender));
        }
        if (battle.outcome() == eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN_VALUE && attacker.guildId() == guildId) {
            return Optional.of(new LostBattle(battle, defender, attacker));
        }
        return Optional.empty();
    }

    /** 能不能对 target 发追杀令；0 = 能。只看他此刻的身份，过节见 {@link #grievanceOf}。 */
    static int bountyTargetTip(Fighter target, long guildId) {
        long targetGuild = target.guild().guildId();
        if (targetGuild != 0L && targetGuild == guildId) {
            return GuildTips.WAR_SAME_GUILD;
        }
        if (targetGuild == 0L || !target.sameZone() || target.level() == LevelCheck.TOO_LOW) {
            return GuildTips.WAR_BOUNTY_INVALID_TARGET;
        }
        return target.level() == LevelCheck.UNREAD ? GuildTips.WAR_SERVICE_BUSY : 0;
    }

    /** 本帮与某人的过节：beatGuild = 他赢过本帮；beatViewer = 那几局里查看者也在场（受害者本人）。 */
    record Grievance(boolean beatGuild, boolean beatViewer) {
    }

    static Grievance grievanceOf(List<BattleRow> battles, long guildId, long targetId, long viewerId) {
        List<LostBattle> beaten = battles.stream().flatMap(battle -> lostBattle(battle, guildId).stream())
                .filter(lost -> lost.winner().ids().contains(targetId)).toList();
        return new Grievance(!beaten.isEmpty(), beaten.stream().anyMatch(lost -> lost.loser().ids().contains(viewerId)));
    }

    /** 仇敌录：本帮打输的对局（新的在前）里赢方的首人，每名敌人只留最近的一局。 */
    static List<LostBattle> recentEnemies(List<BattleRow> battles, long guildId) {
        Map<Long, LostBattle> byEnemy = new LinkedHashMap<>();
        for (BattleRow battle : battles) {
            lostBattle(battle, guildId).filter(lost -> lost.winner().firstId() != 0L && lost.winner().guildId() != 0L)
                    .ifPresent(lost -> byEnemy.putIfAbsent(lost.winner().firstId(), lost));
        }
        return List.copyOf(byEnemy.values());
    }

    // ================================================================ 收益递减按人数

    /**
     * 把 players 排成开战时冻结的次序，发起人 / 被点的人在前；不在冻结名单里的留在后面。结果事件里的名单按角色号升序，直接取第一个会认错首人：
     * 连胜悬赏、破旗首功和追杀令都只看首人。
     */
    static List<Long> inFrozenOrder(List<Long> players, List<Long> frozen) {
        return players.stream().sorted(Comparator.comparingInt((Long id) -> frozen.contains(id) ? frozen.indexOf(id) : frozen.size())).toList();
    }

    /**
     * 在近期对局里数这一局每一对对手交过几次手（谁攻谁守都算），取最多的那一对。不是「有任意两人打过就算一场」：那样五人队每一局都会撞上
     * 别人打过的，一起玩的人越多越拿不到收益。
     */
    static int mostRepeatedPairing(List<BattleRow> battles, List<Long> attackers, List<Long> defenders) {
        List<GuildWarBattleSummary> fought = summariesOf(battles);
        int most = 0;
        for (long attacker : attackers) {
            for (long defender : defenders) {
                most = Math.max(most, (int) fought.stream().filter(sum -> sum.facedEachOther(attacker, defender)).count());
            }
        }
        return most;
    }

    /** 在近期打同一座守旗阵的对局里数这一局每名攻方上过几场，取最多的那个人。 */
    static int mostSiegesByOneAttacker(List<BattleRow> sieges, List<Long> attackers) {
        List<GuildWarBattleSummary> fought = summariesOf(sieges);
        int most = 0;
        for (long attacker : attackers) {
            most = Math.max(most, (int) fought.stream().filter(sum -> sum.attackerIds().contains(attacker)).count());
        }
        return most;
    }

    private static List<GuildWarBattleSummary> summariesOf(List<BattleRow> battles) {
        return battles.stream().map(battle -> GuildWarBattleSummary.decode(battle.summaryPayload())).toList();
    }
}
