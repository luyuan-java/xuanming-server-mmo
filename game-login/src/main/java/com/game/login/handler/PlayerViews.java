package com.game.login.handler;

import com.game.common.zone.MergedZoneResolver;
import com.game.login.character.CharacterAppearances;
import com.game.player.store.PlayerRow;
import com.game.proto.AccountSimplePlayer;
import com.game.proto.login.AccountSimplePlayerWrapper;
import java.util.ArrayList;
import java.util.List;

/**
 * 存储行 → 客户端角色列表条目。只填契约里有的六个字段（这个消息没有 level）。
 * {@code zone_id} 给合服之后的最终区：客户端按它和选中的区过滤角色，给原始区的话合服后从目标区进来就看不到自己的角色。
 */
public final class PlayerViews {

    private PlayerViews() {
    }

    private static AccountSimplePlayerWrapper wrap(PlayerRow row, MergedZoneResolver zones) {
        return AccountSimplePlayerWrapper.newBuilder()
                .setPlayer(AccountSimplePlayer.newBuilder()
                        .setPlayerId(row.getPlayerId())
                        .setClassId(row.getClassId())
                        .setGender(row.getGender())
                        .setZoneId(zones.resolveFinalZone(row.getZoneId()))
                        .setName(row.getName() == null ? "" : row.getName())
                        .setAppearanceId(row.getAppearanceId() == null ? "" : row.getAppearanceId()))
                .build();
    }

    /** 保持入参顺序（存储按建角先后排好，{@code players[0]} 是最早的角色）。 */
    public static List<AccountSimplePlayerWrapper> wrapAll(List<PlayerRow> rows, MergedZoneResolver zones) {
        List<AccountSimplePlayerWrapper> out = new ArrayList<>(rows.size());
        for (PlayerRow row : rows) {
            if (!CharacterAppearances.isRemoved(row.getAppearanceId())) {
                out.add(wrap(row, zones));
            }
        }
        return out;
    }
}
