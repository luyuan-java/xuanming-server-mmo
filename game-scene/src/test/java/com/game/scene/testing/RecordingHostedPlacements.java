package com.game.scene.testing;

import com.game.api.proto.PlayerEnter;
import com.game.discovery.presence.HostedRoles;
import com.game.scene.world.HostedPlacements;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** 离线托管外部写入的测试替身：记下每次写，搬去别的节点的请求挂起、由测试给出结局。只在测试线程上用。 */
public final class RecordingHostedPlacements implements HostedPlacements {

    /** 一次挂起的落点请求。 */
    public record Placement(int targetNodeId, PlayerEnter enter, Consumer<PlaceResult> onResult) {

        public void complete(PlaceResult result) {
            onResult.accept(result);
        }
    }

    private final Map<Long, List<String>> writes = new HashMap<>();
    private final Map<Long, HostedRoles.Homing> homings = new HashMap<>();
    private final Deque<Placement> placements = new ArrayDeque<>();

    @Override
    public void renewPresence(long playerId) {
        record(playerId, "presence");
    }

    @Override
    public void writeHoming(long playerId, HostedRoles.Homing homing) {
        record(playerId, "homing");
        homings.put(playerId, homing);
    }

    @Override
    public void end(long playerId) {
        record(playerId, "end");
        homings.remove(playerId);
    }

    @Override
    public void recheckSoon(long playerId) {
        record(playerId, "recheck");
    }

    @Override
    public void place(int targetNodeId, PlayerEnter enter, Consumer<PlaceResult> onResult) {
        placements.add(new Placement(targetNodeId, enter, onResult));
    }

    private void record(long playerId, String write) {
        writes.computeIfAbsent(playerId, ignored -> new ArrayList<>()).add(write);
    }

    /** 某人的写，按先后：presence / homing / end / recheck。 */
    public List<String> writes(long playerId) {
        return List.copyOf(writes.getOrDefault(playerId, List.of()));
    }

    /** 此刻留着的归位信息；没写过或已结束时为 null。 */
    public HostedRoles.Homing homing(long playerId) {
        return homings.get(playerId);
    }

    /** 取出最早一个挂起的落点请求。 */
    public Placement takePlacement() {
        Placement placement = placements.poll();
        if (placement == null) {
            throw new IllegalStateException("没有挂起的落点请求");
        }
        return placement;
    }

    public int pendingPlacements() {
        return placements.size();
    }

    /** 清掉记过的写，留着归位信息与挂起的落点。 */
    public void clearWrites() {
        writes.clear();
    }
}
