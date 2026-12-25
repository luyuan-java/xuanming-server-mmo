package com.game.scene.team;

import com.game.scene.world.Vec3;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalInt;

/**
 * 服务器驱动的组队跟随队形纯逻辑（对齐 C++ {@code TeamFollowFormation}，{@code team_follow_formation.{h,cpp}}；
 * 规则见 {@code docs/design/afk-follow-ws-and-clockcheck.md} §8）。只回答「队员此刻该站在哪」，不碰导航、网络与时钟。
 *
 * <p>第 k 名（从 0 起）队员的目标里程 = 队长里程 −（k + 1）× 间距（五行、雁行另有各自的落后与横向展开），按
 * {@code (joinSeq, playerId)} 排名。只进不退：队长往回走时原地站着等。跟上之后与队长同速，追赶时至多 {@value #CATCH_UP_SPEED} m/s；
 * 落后超过 {@value #MAX_LAG} m 就直接放进槽位。
 *
 * <p>侧翼（雁行、五行）的槽位在路的左右两侧，方向取前后各半米的轨迹，所以拐弯时槽位一两帧就甩到弯的另一侧。人不跟着甩：
 * 从自己站的地方朝槽位走，每帧实际挪动和沿路走同一个上限；槽位甩到了身后就原地等它过来；走不通就沿来时验过的直线退回路上，
 * 路宽了再从路上走出去。
 */
public final class TeamFollowFormation {

    /** 队伍上限 5 人，队长之外 4 人。 */
    public static final int MAX_MEMBERS = 4;
    /** 沿路槽位间距（米）。整列 4 × 3 = 12，落在 50 m 视野里，互相看得见。 */
    public static final double DEFAULT_SPACING = 3.0;
    /** 追赶速度上限（米/秒）：客户端基础移速 9 的 1.2 倍，比队长快一点才追得上。 */
    public static final double CATCH_UP_SPEED = 10.8;
    /** 落后超过这个路程（米）就不沿路追了，也不再为他保留轨迹，能动时直接放进槽位。 */
    public static final double MAX_LAG = 24.0;
    /** 20 FPS 下 5 帧 = 250ms 周期校正广播。 */
    public static final int BROADCAST_INTERVAL_FRAMES = 5;
    /** 拐弯超过约 20° 立即广播。 */
    public static final double TURN_BROADCAST_COS = 0.94;
    /** 水平速率变化超过 15% 立即广播。 */
    public static final double SPEED_CHANGE_RATIO = 0.15;

    /** 跑图跟随三阵型样式（对齐 proto TeamFollowFormationStyle 与 C++ TeamFollowStyle）。 */
    public enum Style {
        COLUMN(0),
        ECHELON(1),
        WUXING(2);

        private final int protoValue;

        Style(int protoValue) {
            this.protoValue = protoValue;
        }

        public int protoValue() {
            return protoValue;
        }

        public static Style fromProtoValue(int value) {
            return switch (value) {
                case 1 -> ECHELON;
                case 2 -> WUXING;
                default -> COLUMN;
            };
        }
    }

    public static final class Member {
        public final long playerId;
        public final int joinSeq;
        /** 自己站在轨迹上的里程；站到侧翼时是对应的路上那一点。 */
        public double cursorOdo;
        /**
         * 离开队长走过的路时人实际站的点；{@code null} = 就站在 {@link #cursorOdo} 处（长蛇、窄道里）。
         * 从 cursorOdo 处直着走到这一点走得通，所以随时能沿这条线退回路上。
         */
        public Vec3 offTrailPosition;
        public boolean suspended;
        public boolean needsPlacement;

        public Member(long playerId, int joinSeq, double cursorOdo) {
            this.playerId = playerId;
            this.joinSeq = joinSeq;
            this.cursorOdo = cursorOdo;
        }
    }

    /**
     * 一名队员这一帧的结果。
     *
     * @param position  这一帧之后应在的位置
     * @param moved     这一帧的水平移动距离；0 = 站着
     * @param placed    直接放进槽位（按瞬移处理，不当成走路）
     * @param suspended 暂停中，原地站着
     */
    public record Step(long playerId, Vec3 position, double moved, boolean placed, boolean suspended) {
    }

    public record BroadcastState(boolean moving, double vx, double vy) {
    }

    private final TeamFollowTrail trail;
    private final double spacing;
    private Style style;
    private final List<Member> members = new ArrayList<>();

    public TeamFollowFormation(Vec3 leaderStart) {
        this(leaderStart, DEFAULT_SPACING, Style.COLUMN);
    }

    public TeamFollowFormation(Vec3 leaderStart, double spacing) {
        this(leaderStart, spacing, Style.COLUMN);
    }

    public TeamFollowFormation(Vec3 leaderStart, double spacing, Style style) {
        this.trail = new TeamFollowTrail(leaderStart);
        this.spacing = spacing;
        this.style = style == null ? Style.COLUMN : style;
    }

    public Style style() {
        return style;
    }

    public void setStyle(Style style) {
        this.style = style == null ? Style.COLUMN : style;
    }

    public TeamFollowTrail trail() {
        return trail;
    }

    public double spacing() {
        return spacing;
    }

    public List<Member> members() {
        return Collections.unmodifiableList(members);
    }

    public boolean isEmpty() {
        return members.isEmpty();
    }

    public Member find(long playerId) {
        for (Member m : members) {
            if (m.playerId == playerId) {
                return m;
            }
        }
        return null;
    }

    public OptionalInt rankOf(long playerId) {
        for (int i = 0; i < members.size(); i++) {
            if (members.get(i).playerId == playerId) {
                return OptionalInt.of(i);
            }
        }
        return OptionalInt.empty();
    }

    public int rankFor(int joinSeq, long playerId) {
        int rank = 0;
        for (Member m : members) {
            if (m.playerId != playerId && ranksBefore(m.joinSeq, m.playerId, joinSeq, playerId)) {
                rank++;
            }
        }
        return rank;
    }

    public boolean add(Member member) {
        if (member.playerId == 0 || find(member.playerId) != null || members.size() >= MAX_MEMBERS) {
            return false;
        }
        int pos = 0;
        while (pos < members.size()
                && ranksBefore(members.get(pos).joinSeq, members.get(pos).playerId, member.joinSeq, member.playerId)) {
            pos++;
        }
        members.add(pos, member);
        return true;
    }

    public boolean remove(long playerId) {
        return members.removeIf(m -> m.playerId == playerId);
    }

    public double slotLag(int rank) {
        return switch (style) {
            case ECHELON -> (rank / 2 + 1) * spacing;
            case WUXING -> switch (rank) {
                case 0, 1 -> 0.85 * spacing;
                case 2 -> 1.7 * spacing;
                default -> 2.55 * spacing;
            };
            case COLUMN -> (rank + 1) * spacing;
        };
    }

    public double targetLateral(int rank) {
        return switch (style) {
            case ECHELON -> switch (rank) {
                case 0 -> -2.0;
                case 1 -> 2.0;
                case 2 -> -3.6;
                case 3 -> 3.6;
                default -> 0.0;
            };
            case WUXING -> switch (rank) {
                case 0 -> -2.4;
                case 1 -> 2.4;
                default -> 0.0;
            };
            case COLUMN -> 0.0;
        };
    }

    public double slotOdo(int rank) {
        return Math.max(trail.tailOdo(), trail.headOdo() - slotLag(rank));
    }

    /** 按 1.0x -> 0.5x -> 0.0x 导航校验安全横向展开，贴墙/窄道自动收拢回队长安全轨迹点。 */
    public Vec3 resolveSlotPoint(double odo, double desiredLateral, TeamFollowTrail.WalkableCheck walkable) {
        Vec3 base = trail.pointAt(odo);
        if (Math.abs(desiredLateral) < 1e-4 || (trail.headOdo() - trail.tailOdo()) < TeamFollowTrail.MIN_STEP) {
            return base;
        }
        double halfWindow = 0.5;
        Vec3 back = trail.pointAt(Math.max(trail.tailOdo(), odo - halfWindow));
        Vec3 front = trail.pointAt(Math.min(trail.headOdo(), odo + halfWindow));
        double dx = front.x() - back.x();
        double dy = front.y() - back.y();
        double len = Math.hypot(dx, dy);
        if (len < 1e-3) {
            return base;
        }
        double rx = dy / len;
        double ry = -dx / len;
        for (double scale : new double[]{1.0, 0.5}) {
            double offset = desiredLateral * scale;
            Vec3 candidate = new Vec3(base.x() + rx * offset, base.y() + ry * offset, base.z());
            if (walkable == null || walkable.walkable(base, candidate)) {
                return candidate;
            }
        }
        return base;
    }

    public Vec3 slotPosition(int rank, TeamFollowTrail.WalkableCheck walkable) {
        return resolveSlotPoint(slotOdo(rank), targetLateral(rank), walkable);
    }

    /** 把 {@code member} 直接放进第 {@code rank} 名的槽位，返回槽位点；调用方按瞬移处理。 */
    public Vec3 placeInSlot(Member member, int rank, TeamFollowTrail.WalkableCheck walkable) {
        Vec3 position = slotPosition(rank, walkable);
        standAt(member, slotOdo(rank), position);
        member.needsPlacement = false;
        return position;
    }

    /** 记下队员对应的里程和实际站的点；就站在路上时 {@link Member#offTrailPosition} 留空。 */
    private void standAt(Member member, double odo, Vec3 position) {
        member.cursorOdo = odo;
        member.offTrailPosition = position.equals(trail.pointAt(odo)) ? null : position;
    }

    public double protectOdo() {
        double protect = -Double.MAX_VALUE;
        for (Member m : members) {
            if (!m.needsPlacement) {
                protect = Math.max(protect, m.cursorOdo);
            }
        }
        return protect;
    }

    public double keepOdo() {
        double keep = trail.headOdo() - (MAX_MEMBERS + 1) * spacing;
        for (Member m : members) {
            if (!m.needsPlacement) {
                keep = Math.min(keep, m.cursorOdo);
            }
        }
        return keep;
    }

    public void trimTailForNewcomer(int rank) {
        double trimTo = trail.headOdo() - slotLag(rank);
        for (Member m : members) {
            if (!m.needsPlacement) {
                trimTo = Math.min(trimTo, m.cursorOdo);
            }
        }
        trail.trimTailTo(trimTo);
    }

    /** 推进一帧：喂入队长位置、为每名随从计算步进 / 横向展开 / 瞬移放槽 / 暂停，并修剪不再需要的旧轨迹。 */
    public List<Step> tick(Vec3 leader, double deltaSeconds, TeamFollowTrail.WalkableCheck walkable) {
        double headBefore = trail.headOdo();
        trail.feed(leader, protectOdo(), walkable);
        double headAdvance = Math.max(0.0, trail.headOdo() - headBefore);
        double maxStep = Math.max(headAdvance, CATCH_UP_SPEED * Math.max(0.0, deltaSeconds));

        List<Step> out = new ArrayList<>(members.size());
        for (int rank = 0; rank < members.size(); rank++) {
            Member m = members.get(rank);
            double slot = slotOdo(rank);
            if (m.suspended) {
                if (!m.needsPlacement && slot - m.cursorOdo > MAX_LAG) {
                    m.needsPlacement = true;
                }
                out.add(new Step(m.playerId, trail.pointAt(m.cursorOdo), 0.0, false, true));
                continue;
            }
            if (m.needsPlacement || slot - m.cursorOdo > MAX_LAG) {
                out.add(new Step(m.playerId, placeInSlot(m, rank, walkable), 0.0, true, false));
                continue;
            }
            out.add(walkMember(m, rank, maxStep, walkable));
        }
        trail.pruneBefore(keepOdo());
        return out;
    }

    /** 一名能动的队员走一步，水平挪动不超过 {@code maxStep}。 */
    private Step walkMember(Member m, int rank, double maxStep, TeamFollowTrail.WalkableCheck walkable) {
        // 只进不退：在槽位上或比槽位靠前（队长往回走了）时原地等
        double slot = slotOdo(rank);
        double next = m.cursorOdo < slot ? Math.min(slot, m.cursorOdo + maxStep) : m.cursorOdo;
        Vec3 trailNow = trail.pointAt(m.cursorOdo);
        Vec3 trailNext = trail.pointAt(next);
        Vec3 slotPoint = resolveSlotPoint(next, targetLateral(rank), walkable);
        if (m.offTrailPosition == null && slotPoint.equals(trailNext)) {
            // 人在路上，槽位也在路上（长蛇、窄道里）：沿路走，移动距离按里程算
            double advanced = next - m.cursorOdo;
            m.cursorOdo = next;
            return new Step(m.playerId, trailNext, advanced, false, false);
        }

        Vec3 from = m.offTrailPosition != null ? m.offTrailPosition : trailNow;
        // 队长拐弯会把弯内侧的槽位甩到队员身后：原地等它过来，不倒着走。里程没推进时（队长停了）不等，直接走到位
        boolean slotBehind = (slotPoint.x() - from.x()) * (trailNext.x() - trailNow.x())
                + (slotPoint.y() - from.y()) * (trailNext.y() - trailNow.y()) < 0.0;
        Vec3 to = slotBehind ? from : stepToward(from, slotPoint, maxStep);

        // 两条线都要走得通：这一步本身，以及从路上到新位置那条线（下一步退回路上要靠它；到槽位点的已经验过）
        if ((to.equals(from) || walkable.walkable(from, to))
                && (to.equals(slotPoint) || walkable.walkable(trailNext, to))) {
            standAt(m, next, to);
        } else if (m.offTrailPosition == null) {
            to = trailNext; // 本来就在路上：继续沿路走
            m.cursorOdo = next;
        } else {
            to = stepToward(from, trailNow, maxStep); // 沿验过的那条线退回路上，里程先不动
            standAt(m, m.cursorOdo, to);
        }
        double moved = from.horizontalDistance(to);
        return new Step(m.playerId, to, moved > 1e-4 ? moved : 0.0, false, false);
    }

    /** 从 {@code from} 朝 {@code to} 走一步，水平距离不超过 {@code maxStep}；够得着就到 {@code to}。 */
    private static Vec3 stepToward(Vec3 from, Vec3 to, double maxStep) {
        double distance = from.horizontalDistance(to);
        return distance <= maxStep ? to
                : from.plusScaled(new Vec3(to.x() - from.x(), to.y() - from.y(), to.z() - from.z()), maxStep / distance);
    }

    /** 广播节流判定（起步 / 停步、250ms 周期、拐弯、速率变化）：旁人按最后一条广播外推，只在外推会出错时才发。 */
    public static boolean shouldBroadcast(BroadcastState last, BroadcastState now, long framesSinceLast) {
        if (last.moving() != now.moving()) {
            return true;
        }
        if (!now.moving()) {
            return false;
        }
        if (framesSinceLast >= BROADCAST_INTERVAL_FRAMES) {
            return true;
        }
        double lastSpeed = Math.hypot(last.vx(), last.vy());
        double speed = Math.hypot(now.vx(), now.vy());
        if (lastSpeed <= 0.0 || speed <= 0.0) {
            return true;
        }
        double cosTurn = (last.vx() * now.vx() + last.vy() * now.vy()) / (lastSpeed * speed);
        if (cosTurn < TURN_BROADCAST_COS) {
            return true;
        }
        return Math.abs(speed - lastSpeed) > SPEED_CHANGE_RATIO * lastSpeed;
    }

    private static boolean ranksBefore(int seqA, long idA, int seqB, long idB) {
        if (seqA != seqB) {
            return Integer.compareUnsigned(seqA, seqB) < 0;
        }
        return Long.compareUnsigned(idA, idB) < 0;
    }
}
