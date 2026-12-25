package com.game.scene.world;

import com.game.navigation.ServerNavMeshQuery;
import com.game.navigation.ServerNavMeshQuery.MoveResult;
import com.game.navigation.ServerNavMeshQuery.MoveStatus;
import com.game.navigation.ServerNavMeshQuery.Position;
import com.game.navigation.ServerNavMeshQuery.SurfacePosition;
import java.util.List;
import java.util.Optional;

/** 副本与镜像场景的 Detour 网格导航；落点取网格的真实高度，不像栅格地图那样归零。 */
final class MeshSceneNavigation implements SceneNavigation {

    private final ServerNavMeshQuery mesh;
    private final Vec3 spawn;

    /** 出生点不在网格上说明网格与地图对不上，拒绝加载。 */
    MeshSceneNavigation(ServerNavMeshQuery mesh, Vec3 tableSpawn) {
        this.mesh = mesh;
        this.spawn = snap(tableSpawn).orElseThrow(() ->
                new IllegalStateException("Scene spawn point is off the navigation mesh: " + tableSpawn));
    }

    /** 投影到网格上的出生点。 */
    Vec3 spawn() {
        return spawn;
    }

    @Override
    public boolean isWalkable(Vec3 point) {
        return snap(point).isPresent();
    }

    @Override
    public Move trace(Vec3 from, Vec3 to) {
        return toMove(from, mesh.move(toPosition(from), toPosition(to)));
    }

    /** 起点不在网格上时先吸附上报点，上报点也不在才回出生点（同 C++ 上报裁决的 guided / respawned）。 */
    @Override
    public Move traceReported(Vec3 from, Vec3 reported) {
        MoveResult result = mesh.move(toPosition(from), toPosition(reported));
        return result.status() == MoveStatus.INVALID_START
                ? new Move(snap(reported).orElse(spawn), true) : toMove(from, result);
    }

    @Override
    public List<Vec3> findPath(Vec3 from, Vec3 to) {
        return mesh.findPath(toPosition(from), toPosition(to)).points().stream().map(MeshSceneNavigation::toVec3).toList();
    }

    @Override
    public Vec3 velocity(Vec3 velocity) {
        return velocity;
    }

    private Optional<Vec3> snap(Vec3 point) {
        return mesh.place(toPosition(point)).surface().map(MeshSceneNavigation::toVec3);
    }

    private static Move toMove(Vec3 from, MoveResult result) {
        return new Move(result.position().map(MeshSceneNavigation::toVec3).orElse(from), result.status() != MoveStatus.CLEAR);
    }

    private static Position toPosition(Vec3 point) {
        return new Position(point.x(), point.y(), point.z());
    }

    private static Vec3 toVec3(SurfacePosition surface) {
        return new Vec3(surface.position().x(), surface.position().y(), surface.position().z());
    }
}
