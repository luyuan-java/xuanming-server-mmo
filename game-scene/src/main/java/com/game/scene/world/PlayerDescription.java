package com.game.scene.world;

import com.game.player.store.state.PlayerState;
import com.game.scene.battle.BattleFreeze;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.TextFormat;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 排障用：一名在场玩家此刻内存里有哪些状态（同主仓 {@code describe_entity.h} 与 {@code Scene.GmDescribeEntity}）。只读，场景逻辑线程上调。
 * Java 没有组件池，对应的是存档里已有内容的各块（{@link PlayerState} 的顶层字段），前面加几项只在内存里的运行态。
 */
final class PlayerDescription {

    /** 一块的值与整份最多多长，超了截断（同主仓 4 KiB / 64 KiB）。 */
    static final int MAX_VALUE_LENGTH = 4 * 1024;
    static final int MAX_LENGTH = 64 * 1024;

    private static final TextFormat.Printer PRINTER = TextFormat.printer().emittingSingleLine(true).escapingNonAscii(false);

    private PlayerDescription() {
    }

    /** @param includeValues 每一块另起一行附上内容；false 只列名字 */
    static String of(ScenePlayer player, boolean includeValues) {
        BattleFreeze freeze = player.battle().freeze();
        Map<FieldDescriptor, Object> stored = player.persistentState().getAllFields();
        StringBuilder out = new StringBuilder(512)
                .append("player=").append(Long.toUnsignedString(player.playerId()))
                .append(" entity=").append(Long.toUnsignedString(player.entity()))
                .append(" epoch=").append(player.ownerEpoch())
                .append(" scene=").append(Long.toUnsignedString(player.scene().sceneId()))
                .append(" map=").append(player.scene().configId())
                .append(" position=").append(player.position())
                .append(" level=").append(player.level())
                .append(" session=").append(player.session())
                .append(" team=").append(Long.toUnsignedString(player.teamId()))
                .append(" battle=").append(freeze == null ? "none" : Long.toUnsignedString(freeze.battleId()))
                .append(" switch=").append(player.switchPhase())
                .append(" connection_lost=").append(player.connectionLostHold() != null)
                .append(" stored=")
                .append(stored.keySet().stream().map(FieldDescriptor::getName).collect(Collectors.joining(",", "[", "]")));
        if (includeValues) {
            for (Map.Entry<FieldDescriptor, Object> block : stored.entrySet()) {
                if (out.length() >= MAX_LENGTH) {
                    break;
                }
                String value = PRINTER.printFieldToString(block.getKey(), block.getValue());
                out.append('\n').append(value, 0, Math.min(value.length(), MAX_VALUE_LENGTH));
            }
        }
        out.setLength(Math.min(out.length(), MAX_LENGTH));
        return out.toString();
    }
}
