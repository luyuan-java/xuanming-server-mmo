package com.game.scene.world;

import java.util.List;

/** 不可变的场景导航策略；无导航的旧场景仍沿用既有坐标和高度规则。 */
public interface SceneNavigation {
    SceneNavigation NONE = new SceneNavigation() {
        @Override public boolean isWalkable(Vec3 point) { return true; }
        @Override public Move trace(Vec3 from, Vec3 to) { return new Move(to, false); }
        @Override public Move traceReported(Vec3 from, Vec3 reported) { return trace(from, reported); }
        @Override public List<Vec3> findPath(Vec3 from, Vec3 to) { return List.of(from, to); }
        @Override public Vec3 velocity(Vec3 velocity) { return velocity; }
    };

    boolean isWalkable(Vec3 point);

    /** 检查整段位移，不能只检查终点；阻挡时返回阻挡前合法位置。起点本身不可走时原地不动，算作受阻。 */
    Move trace(Vec3 from, Vec3 to);

    /** 裁决客户端上报的位移：与 {@link #trace} 只差一处，起点不可走时把人送回合法位置，否则他会一直卡在原地。 */
    Move traceReported(Vec3 from, Vec3 reported);

    /** 从 {@code from} 绕开阻挡走到 {@code to} 的折线，含两端；走不到为空。 */
    List<Vec3> findPath(Vec3 from, Vec3 to);

    /** 平面地图将垂直速度归零；网格与无导航场景原样返回。 */
    Vec3 velocity(Vec3 velocity);

    record Move(Vec3 position, boolean blocked) { }
}
