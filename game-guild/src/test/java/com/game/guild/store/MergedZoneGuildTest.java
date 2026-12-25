package com.game.guild.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.deadline.Deadline;
import com.game.common.zone.MergedZoneResolver;
import com.game.guild.asset.AppliedOpsQuery;
import com.game.guild.asset.GuildAssetStore;
import com.game.guild.asset.GuildAssetStore.AppliedOpBrief;
import com.game.guild.asset.InMemoryTerminalCleanupWatermark;
import com.game.guild.asset.JdbcGuildAssetStore;
import com.game.guild.rules.GuildReject;
import com.game.guild.rules.GuildTableRules.ApplicationRules;
import com.game.guild.store.pb.GuildAssetOpStatus;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 不停服合服的帮会读侧（docs/design/live-zone-merge.md）：帮会行一直记原始区，比较与过滤都换算到最终区；撤销映射，两区就重新分开。
 */
class MergedZoneGuildTest {

    private static final long NOW = GuildH2.NOW;
    private static final long GUILD = 700;
    private static final long LEADER = 10;
    private static final long APPLICANT = 20;
    private static final int RAW_ZONE = 1;
    private static final int FINAL_ZONE = 3;
    private static final ApplicationRules RULES = new ApplicationRules(3_600_000L, 3, 50);
    private static final MergedZoneResolver NOT_MERGED = MergedZoneResolver.of(Map.of());
    /** 1 先并进 2，2 再并进 3。 */
    private static final MergedZoneResolver MERGED = MergedZoneResolver.of(Map.of(RAW_ZONE, 2, 2, FINAL_ZONE));

    private final GuildH2 db = new GuildH2();
    private MergedZoneResolver mergedZones = MERGED;
    private final GuildStore store = new JdbcGuildStore(db.tx(), GuildTxHooks.NONE).withMergedZones(() -> mergedZones);

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    private static Deadline d() {
        return Deadline.after(5_000);
    }

    private TxOutcome<GuildStore.Applied> apply() {
        return store.applyToGuild(GUILD, APPLICANT, FINAL_ZONE, NOW, RULES, d());
    }

    private TxOutcome<GuildStore.Reviewed> approve() {
        return store.reviewApplication(GUILD, LEADER, APPLICANT, true, FINAL_ZONE, NOW, d());
    }

    @Test
    void 合服后两区的人能同帮_帮会行仍记原始区() {
        db.guild(GUILD, RAW_ZONE, LEADER);
        db.player(APPLICANT);
        assertThat(apply().isOk()).isTrue();
        assertThat(approve().isOk()).isTrue();
        assertThat(store.playerGuildId(APPLICANT, d())).isEqualTo(GUILD);
        assertThat(db.number("SELECT zone_id FROM guild WHERE guild_id = ?", GUILD)).isEqualTo(RAW_ZONE);
    }

    @Test
    void 撤销合服后_留下的申请批不进来_也不能再申请() {
        db.guild(GUILD, RAW_ZONE, LEADER);
        db.player(APPLICANT);
        assertThat(apply().isOk()).isTrue();

        mergedZones = NOT_MERGED;
        assertThat(approve().rejection()).isEqualTo(GuildReject.APPLICATION_NOT_FOUND);
        assertThat(db.count("guild_application")).as("跨区的申请顺手删掉").isZero();
        assertThat(store.playerGuildId(APPLICANT, d())).isZero();
        assertThat(apply().rejection()).isEqualTo(GuildReject.ZONE_MISMATCH);
    }

    @Test
    void 回档核对按合服组收窄_合进来的区与已解散的帮会都算() {
        db.guild(GUILD, RAW_ZONE, LEADER);
        db.guild(701, 9, 11);
        appliedOp(1, GUILD);
        appliedOp(2, 701);
        appliedOp(3, 999);
        GuildAssetStore assets = new JdbcGuildAssetStore(db.backgroundTx(), GuildAssetStore.Listener.NONE,
                new InMemoryTerminalCleanupWatermark(), false).withMergedZones(() -> mergedZones);
        AppliedOpsQuery query = new AppliedOpsQuery(FINAL_ZONE, List.of(APPLICANT), NOW - 1_000, 0, 10);
        assertThat(assets.listAppliedSince(query, d()).ops()).extracting(AppliedOpBrief::opId).containsExactly(1L, 3L);
        mergedZones = NOT_MERGED;
        assertThat(assets.listAppliedSince(query, d()).ops()).extracting(AppliedOpBrief::opId).containsExactly(3L);
    }

    private void appliedOp(long opId, long guildId) {
        db.op(EconomyFixtures.donateRecord(opId, APPLICANT, guildId, NOW, opId, EconomyFixtures.donatePayload(100))
                .setStatus(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED).setNextAttemptMs(NOW).build());
    }
}
