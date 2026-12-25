package com.game.guild.war;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 一局帮战的名单与增益快照（{@code guild_war_battle.summary_payload}，JSON；键名同权威仓 {@code warBattleSummary}）。
 * 大事记、结算页、仇敌录、收益递减都从它读参战者。名字与号按下标一一对应；查不到的名字存空串而不是兜底文字，
 * 客户端按帮会号 / 玩家号补本地化占位。
 *
 * @param noBaseReward 这一局没拿到基础奖励的参战者（逃跑，或负 / 平没过防挂机门槛）：结算页给他本人显示 0
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@JsonIgnoreProperties(ignoreUnknown = true)
record GuildWarBattleSummary(
        @JsonProperty("ag") String attackerGuildName,
        @JsonProperty("dg") String defenderGuildName,
        @JsonProperty("an") List<String> attackerNames,
        @JsonProperty("dn") List<String> defenderNames,
        @JsonProperty("ai") List<Long> attackerIds,
        @JsonProperty("di") List<Long> defenderIds,
        @JsonProperty("gl") boolean goldLeyline,
        @JsonProperty("rb") boolean rivalryBonus,
        @JsonProperty("fb") boolean feudBonus,
        @JsonProperty("nr") List<Long> noBaseReward) {

    private static final Logger log = LoggerFactory.getLogger(GuildWarBattleSummary.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final GuildWarBattleSummary EMPTY =
            new GuildWarBattleSummary("", "", null, null, null, null, false, false, false, null);

    GuildWarBattleSummary {
        attackerGuildName = attackerGuildName == null ? "" : attackerGuildName;
        defenderGuildName = defenderGuildName == null ? "" : defenderGuildName;
        attackerNames = attackerNames == null ? List.of() : List.copyOf(attackerNames);
        defenderNames = defenderNames == null ? List.of() : List.copyOf(defenderNames);
        attackerIds = attackerIds == null ? List.of() : List.copyOf(attackerIds);
        defenderIds = defenderIds == null ? List.of() : List.copyOf(defenderIds);
        noBaseReward = noBaseReward == null ? List.of() : List.copyOf(noBaseReward);
    }

    byte[] encode() {
        try {
            return JSON.writeValueAsBytes(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("guild war battle summary cannot be encoded", e);
        }
    }

    /** 解不开的旧行按空名单处理：展示少几个名字，不让整页打不开。 */
    static GuildWarBattleSummary decode(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return EMPTY;
        }
        try {
            return JSON.readValue(payload, GuildWarBattleSummary.class);
        } catch (IOException e) {
            log.error("[guild-war] battle summary is unreadable, treated as empty: {}", e.toString());
            return EMPTY;
        }
    }

    /** 两人是否分处两方交过手（谁攻谁守都算）。 */
    boolean facedEachOther(long a, long b) {
        return (attackerIds.contains(a) && defenderIds.contains(b)) || (attackerIds.contains(b) && defenderIds.contains(a));
    }
}
