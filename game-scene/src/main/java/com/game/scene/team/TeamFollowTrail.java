package com.game.scene.team;

import com.game.scene.world.Vec3;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalDouble;

/**
 * 队长走过的路：按里程（沿折线累计的水平长度）寻址的折线（对齐 C++ {@code TeamFollowTrail}，{@code team_follow_formation.{h,cpp}}）。
 * 相邻两点之间是队长实际走过的直线段，移动裁决已经保证可走，所以队员沿它走不会穿墙。里程严格递增。
 *
 * <p>回收：队长回到自己刚走过、还没有队员走到的那段路附近（水平距离 ≤ {@value #REWIND_RADIUS} m），而且直接连过去比沿轨迹绕过去
 * 至少近 {@value #REWIND_MIN_GAIN} m 时，把那段回路剪掉，队员不会跟着画之字。只在头部 {@value #REWIND_SEARCH_LENGTH} m 之内找，
 * 也不越过 {@code protectOdo}（最前面那名队员的里程）：队长真掉头穿过队伍往回走时，轨迹在第一名队员处折成发夹，
 * 队员依次走到折返点再掉头，顺序不乱。
 */
public final class TeamFollowTrail {

    /** 队长移动小于这个水平距离（米）不加点：站着时的上报抖动、纯高度变化不进轨迹。 */
    public static final double MIN_STEP = 0.05;
    /** 队长的新位置离轨迹上某段路不超过它（米）才考虑回收。 */
    static final double REWIND_RADIUS = 0.6;
    /**
     * 直接连过去至少近这么多（米）才回收。直走、缓弯、不超过 90° 的拐弯两者相等或只差毫米级，不会误剪；
     * 横着来回晃时每次留下的小残段也要剪掉，否则队员每晃一次就被往前带一点。
     */
    static final double REWIND_MIN_GAIN = 0.05;
    /** 回收只在头部这么长（米）的一段轨迹里找：小范围来回都发生在队长脚下。 */
    static final double REWIND_SEARCH_LENGTH = 4.0;

    @FunctionalInterface
    public interface WalkableCheck {
        boolean walkable(Vec3 from, Vec3 to);

        WalkableCheck ALWAYS = (from, to) -> true;
    }

    private record Sample(Vec3 point, double odo) {
    }

    private final List<Sample> samples = new ArrayList<>();

    public TeamFollowTrail(Vec3 start) {
        samples.add(new Sample(start, 0.0));
    }

    public static double horizontalDistance(Vec3 a, Vec3 b) {
        return a.horizontalDistance(b);
    }

    public int pointCount() {
        return samples.size();
    }

    public Vec3 head() {
        return samples.getLast().point();
    }

    public Vec3 tail() {
        return samples.getFirst().point();
    }

    public double headOdo() {
        return samples.getLast().odo();
    }

    public double tailOdo() {
        return samples.getFirst().odo();
    }

    /**
     * 记录队长这一帧的位置，必要时先剪掉一段回路。
     *
     * @param protectOdo 回收不得越过的里程（最前面那名队员站的地方；没有队员时取极小值）
     */
    public void feed(Vec3 leader, double protectOdo, WalkableCheck walkable) {
        Sample head = samples.getLast();
        double stepFromHead = horizontalDistance(head.point(), leader);
        if (stepFromHead < MIN_STEP) {
            return;
        }
        // 每一段上取新位置的投影，留下省得最多的那一处：往回走时是正在折返的那一段，绕小圈回到原处时是圈的起点
        double floorOdo = Math.max(protectOdo, head.odo() - REWIND_SEARCH_LENGTH);
        Sample best = null;
        int bestSegmentEnd = 0;
        double bestGain = REWIND_MIN_GAIN;
        for (int end = samples.size() - 1; end >= 1; end--) {
            Sample a = samples.get(end - 1);
            Sample b = samples.get(end);
            if (b.odo() <= floorOdo) {
                break;
            }
            Sample candidate = project(a, b, leader);
            if (candidate.odo() < floorOdo) {
                candidate = atOdo(a, b, floorOdo);
            }
            double shortcut = horizontalDistance(candidate.point(), leader);
            if (shortcut > REWIND_RADIUS) {
                continue;
            }
            double gain = head.odo() - candidate.odo() + stepFromHead - shortcut;
            if (gain > bestGain) {
                bestGain = gain;
                best = candidate;
                bestSegmentEnd = end;
            }
        }
        if (best != null && walkable.walkable(best.point(), leader)) {
            samples.subList(bestSegmentEnd, samples.size()).clear();
            if (horizontalDistance(head(), best.point()) >= MIN_STEP) {
                samples.add(best);
            }
            if (horizontalDistance(head(), leader) < MIN_STEP) {
                return;
            }
        }
        samples.add(new Sample(leader, headOdo() + horizontalDistance(head(), leader)));
    }

    /** 里程 {@code odo} 处的点（夹到头尾之间，段内线性插值，含高度）。 */
    public Vec3 pointAt(double odo) {
        if (odo <= tailOdo()) {
            return tail();
        }
        if (odo >= headOdo()) {
            return head();
        }
        int found = Collections.binarySearch(samples, new Sample(Vec3.ORIGIN, odo), Comparator.comparingDouble(Sample::odo));
        int end = found >= 0 ? found : -found - 1;
        return atOdo(samples.get(end - 1), samples.get(end), odo).point();
    }

    /** 轨迹上离 {@code position} 最近的那一处的里程；水平距离超过 {@code maxDistance} 就没有。 */
    public OptionalDouble nearestOdo(Vec3 position, double maxDistance) {
        double bestDistance = horizontalDistance(tail(), position);
        double bestOdo = tailOdo();
        for (int end = 1; end < samples.size(); end++) {
            Sample projected = project(samples.get(end - 1), samples.get(end), position);
            double distance = horizontalDistance(projected.point(), position);
            // 等距时取里程更大的（离队长更近的那一趟）：发夹处不必把折返的路再走一遍
            if (distance <= bestDistance) {
                bestDistance = distance;
                bestOdo = projected.odo();
            }
        }
        return bestDistance <= maxDistance ? OptionalDouble.of(bestOdo) : OptionalDouble.empty();
    }

    /** 在尾部之前接一段路：{@code path} 从远到近，首点成为新的尾部，末点就是（或紧挨着）现在的尾部。相邻点之间由调用方保证可走。 */
    public void prependPath(List<Vec3> path) {
        for (int i = path.size() - 1; i >= 0; i--) {
            double distance = horizontalDistance(path.get(i), tail());
            if (distance >= MIN_STEP) {
                samples.addFirst(new Sample(path.get(i), tailOdo() - distance));
            }
        }
    }

    /** 把尾部剪到里程 {@code odo}（段内插值出新的尾点）；不大于尾部时不动，不小于头部时只留头部。 */
    public void trimTailTo(double odo) {
        if (odo <= tailOdo()) {
            return;
        }
        if (odo >= headOdo()) {
            samples.subList(0, samples.size() - 1).clear();
            return;
        }
        Sample cut = new Sample(pointAt(odo), odo);
        pruneBefore(odo);
        samples.set(0, cut);
    }

    /** 删掉不再需要的旧点：留着覆盖 {@code odo} 的那一段的起点，此后 {@code pointAt(≥ odo)} 不受影响。 */
    public void pruneBefore(double odo) {
        int keepFrom = 0;
        while (keepFrom + 1 < samples.size() && samples.get(keepFrom + 1).odo() <= odo) {
            keepFrom++;
        }
        samples.subList(0, keepFrom).clear();
    }

    /** {@code point} 在线段 a→b 上的水平投影（夹在线段内），高度与里程按比例。 */
    private static Sample project(Sample a, Sample b, Vec3 point) {
        double dx = b.point().x() - a.point().x();
        double dy = b.point().y() - a.point().y();
        double lengthSquared = dx * dx + dy * dy;
        double t = lengthSquared > 0
                ? ((point.x() - a.point().x()) * dx + (point.y() - a.point().y()) * dy) / lengthSquared : 0;
        return lerp(a, b, Math.clamp(t, 0.0, 1.0));
    }

    /** 线段 a→b 上里程为 {@code odo} 的点（夹在线段内）。 */
    private static Sample atOdo(Sample a, Sample b, double odo) {
        double span = b.odo() - a.odo();
        return lerp(a, b, span > 0 ? Math.clamp((odo - a.odo()) / span, 0.0, 1.0) : 0);
    }

    private static Sample lerp(Sample a, Sample b, double t) {
        Vec3 from = a.point();
        Vec3 to = b.point();
        return new Sample(new Vec3(from.x() + (to.x() - from.x()) * t, from.y() + (to.y() - from.y()) * t,
                from.z() + (to.z() - from.z()) * t), a.odo() + (b.odo() - a.odo()) * t);
    }
}
