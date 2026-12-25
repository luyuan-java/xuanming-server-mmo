package com.game.battle.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** 五行幻境 V2 纯规则。抽策的期望值由 Python 版（独立移植自 C++ 的实现）按同样参数算出。 */
final class WuxingRealmRulesTest {

    private static final List<Integer> ALL = List.of(
            601, 602, 603, 611, 612, 613, 621, 622, 623, 631, 632, 633, 641, 642, 643);

    private record Offer(int weekKey, long runId, int node, int kind, int reroll, List<Integer> owned, int preferred,
                         List<Integer> expected) {
    }

    static Stream<Offer> offers() {
        return Stream.of(
                new Offer(2971, 1L, 1, 1, 0, List.of(), 0, List.of(601, 602, 611)),
                new Offer(2971, 2L, 2, 2, 0, List.of(601), 0, List.of(623, 643, 603)),
                new Offer(2971, 7L, 3, 1, 0, List.of(601, 612), 0, List.of(602, 622, 603)),
                new Offer(2972, -1L, 4, 2, 1, List.of(601, 602, 611), 1, List.of(603, 633, 632)),
                new Offer(2972, -9223372036854775807L, 4, 2, 3, List.of(621, 622, 641), 3, List.of(623, 633, 642)),
                new Offer(-1, 123456789012345L, 5, 2, 0, List.of(602, 612, 622, 632, 642), 0, List.of(633, 613, 631)),
                new Offer(2973, 42L, 5, 2, 0, ALL.subList(0, 13), 0, List.of(642, 643)),
                new Offer(2973, 42L, 1, 1, 0, List.of(601, 602, 611, 612, 621, 622, 631, 632, 641), 0,
                        List.of(642, 603, 613)),
                new Offer(2973, 42L, 4, 2, 1, ALL, 5, List.of()));
    }

    @ParameterizedTest
    @MethodSource("offers")
    void 抽策与另外两版逐位一致(Offer o) {
        assertThat(WuxingRealmRules.rollBoonOffer(o.weekKey(), o.runId(), o.node(), o.kind(), o.reroll(), o.owned(),
                o.preferred())).isEqualTo(o.expected());
    }

    @Test
    void 奇遇赠策_先灵品再任意_全持有给0() {
        assertThat(WuxingRealmRules.rollEncounterBoon(2971, 1L, List.of())).isEqualTo(632);
        assertThat(WuxingRealmRules.rollEncounterBoon(2971, -1L, List.of(602, 612))).isEqualTo(622);
        assertThat(WuxingRealmRules.rollEncounterBoon(2972, 5L, List.of(602, 612, 622, 632, 642))).isEqualTo(613);
        assertThat(WuxingRealmRules.rollEncounterBoon(2972, 5L, ALL)).isZero();
    }

    @Test
    void 共鸣_主五行_升品_位图() {
        assertThat(WuxingRealmRules.activeResonanceElement(List.of(601, 602))).isZero();
        assertThat(WuxingRealmRules.activeResonanceElement(List.of(641, 642, 643, 601))).isEqualTo(5);
        assertThat(WuxingRealmRules.activeResonanceElement(ALL.subList(0, 6))).as("多个时取编号最小的").isEqualTo(1);
        assertThat(WuxingRealmRules.dominantElement(List.of())).isZero();
        assertThat(WuxingRealmRules.dominantElement(List.of(601, 602, 603, 611))).as("先凑还没集齐的").isEqualTo(2);
        assertThat(WuxingRealmRules.dominantElement(List.of(601, 602, 603))).isEqualTo(1);
        assertThat(WuxingRealmRules.nextUpgradeBoonId(601, List.of(601))).isEqualTo(602);
        assertThat(WuxingRealmRules.nextUpgradeBoonId(601, List.of(601, 602))).isEqualTo(603);
        assertThat(WuxingRealmRules.nextUpgradeBoonId(602, List.of(602, 603))).isZero();
        assertThat(WuxingRealmRules.nextUpgradeBoonId(603, List.of(603))).isZero();
        assertThat(WuxingRealmRules.boonMask(List.of(601, 643, 999))).isEqualTo(1 | 1 << 14);
    }

    @Test
    void 关卡副本与怪物倍率() {
        int[][] expected = {
                {1, 1, 101, 82, 82}, {2, 2, 103, 108, 99}, {3, 1, 105, 102, 96}, {4, 2, 105, 128, 113},
                {5, 2, 105, 138, 120}, {6, 3, 107, 148, 125}, {9, 1, 107, 82, 82}};
        for (int[] e : expected) {
            assertThat(new int[]{WuxingRealmRules.nodeDungeonId(e[0], e[1]), WuxingRealmRules.monsterHealthPct(e[0], e[1]),
                    WuxingRealmRules.monsterAttackPct(e[0], e[1])}).as("关 %d 类型 %d", e[0], e[1])
                    .containsExactly(e[2], e[3], e[4]);
        }
        assertThat(Stream.of(1, 2, 3, 4, 5, 6).map(WuxingRealmRules::defaultNodeKind)).containsExactly(1, 0, 1, 0, 2, 3);
    }
}
