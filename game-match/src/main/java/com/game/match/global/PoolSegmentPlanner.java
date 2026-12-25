package com.game.match.global;

import com.game.match.ranked.PlayModeCatalog;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

/**
 * 一条撮合队列拆成哪几段、每段读哪些票、一轮从哪一段读起，规则同 Go {@code match/internal/poolowner}。段按编号分给各副本
 * （{@link com.game.common.workshard.WorkShard.Membership#owns}），成员表为空时每个副本都做全部，互斥只靠提交点。
 */
final class PoolSegmentPlanner {

    /** 段的角色，也是指标标签。 */
    enum Role {
        /** 整条队列：人数档为 1，没有陌生人要等。 */
        POOL,
        /** 首选机房是它的人；拆了子池时只管等满合并时长的。 */
        REGION,
        /** 同一机房里再按入队时刻分出来的一份，只管还没等满合并时长的。 */
        SUB,
        /** 等满跨机房阈值的人，不分机房。 */
        CROSS;

        String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** 入队时刻的范围（不含 afterMs、含 untilMs）；0 = 这一头不限。 */
    record Window(long afterMs, long untilMs) {
    }

    /**
     * @param region   只有 REGION / SUB 非 0
     * @param subPools 这条队列每个机房拆成几份（1 = 不拆）
     * @param sub      SUB 是第几份
     */
    record Segment(PlayModeCatalog.Pool pool, Role role, int region, int subPools, int sub) {

        /** 归属按它算，所有副本必须一致。 */
        String key() {
            String key = "pool:" + pool.mode() + ":" + Integer.toUnsignedString(pool.configId()) + ":" + pool.players();
            return switch (role) {
                case POOL -> key;
                case REGION -> key + ":region:" + Integer.toUnsignedString(region);
                case SUB -> key + ":region:" + Integer.toUnsignedString(region) + ":sub:" + sub;
                case CROSS -> key + ":cross";
            };
        }

        /** 这一段此刻读哪段入队时刻；时钟还没走过阈值时是 null，这一轮跳过。 */
        Window window(long now, long mergeMs, long crossMs) {
            return switch (role) {
                case POOL -> new Window(0, 0);
                case REGION -> subPools <= 1 ? new Window(0, 0) : now <= mergeMs ? null : new Window(0, now - mergeMs);
                case SUB -> new Window(Math.max(0, now - mergeMs), 0);
                case CROSS -> now <= crossMs ? null : new Window(0, now - crossMs);
            };
        }

        PoolGrouping.Passes passes() {
            return switch (role) {
                case POOL -> PoolGrouping.Passes.BOTH;
                case REGION, SUB -> PoolGrouping.Passes.LOCAL;
                case CROSS -> PoolGrouping.Passes.CROSS;
            };
        }
    }

    private PoolSegmentPlanner() {
    }

    /** @param regions 有战斗节点的机房；次序与重复都不影响结果 */
    static List<Segment> segments(List<PlayModeCatalog.Pool> pools, Collection<Integer> regions, ToIntFunction<PlayModeCatalog.Pool> subPools) {
        List<Integer> sorted = regions.stream().filter(region -> region != 0).distinct().sorted(Integer::compareUnsigned).toList();
        List<Segment> segments = new ArrayList<>();
        for (PlayModeCatalog.Pool pool : pools) {
            if (pool.players() == 1) {
                segments.add(new Segment(pool, Role.POOL, 0, 1, 0));
                continue;
            }
            int count = subPools.applyAsInt(pool);
            for (int region : sorted) {
                segments.add(new Segment(pool, Role.REGION, region, count, 0));
                for (int sub = 0; count > 1 && sub < count; sub++) {
                    segments.add(new Segment(pool, Role.SUB, region, count, sub));
                }
            }
            segments.add(new Segment(pool, Role.CROSS, 0, count, 0));
        }
        return segments;
    }

    /** 读预算不够走完全部段时，下一轮从没读到的那一段接着走，排在后面的队列不会一直挨饿。只在撮合线程上用。 */
    static final class Rotation {
        private Segment resumeAt;

        /** @return 这一轮读完了几段 */
        int each(List<Segment> segments, BooleanSupplier exhausted, Consumer<Segment> read) {
            int from = resumeAt == null ? 0 : Math.max(0, segments.indexOf(resumeAt));
            resumeAt = null;
            for (int i = 0; i < segments.size(); i++) {
                Segment segment = segments.get((from + i) % segments.size());
                boolean cut = exhausted.getAsBoolean();
                if (!cut) {
                    read.accept(segment);
                    // 预算在读这一段的途中用完，下一轮从它重读；一轮的头一段除外，否则一段总读不完会把后面的全卡住
                    cut = i > 0 && exhausted.getAsBoolean();
                }
                if (cut) {
                    resumeAt = segment;
                    return i;
                }
            }
            return segments.size();
        }
    }
}
