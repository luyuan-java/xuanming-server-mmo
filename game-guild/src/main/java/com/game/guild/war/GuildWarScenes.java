package com.game.guild.war;

import com.game.api.SceneBattleService;
import com.game.api.asset.SceneAssetEndpoint;
import com.game.api.proto.SceneBattleCall;
import com.game.api.proto.SceneBattleReply;
import com.game.api.proto.SceneNodeInfo;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.deadline.Deadline;
import com.game.discovery.NodeDirectory;
import com.game.discovery.NodeTypes;
import com.game.discovery.RedisKeys;
import com.game.discovery.battle.BattleLockReader;
import com.game.discovery.location.PlayerLocationDirectory;
import com.game.discovery.location.PlayerLocationDirectory.HolderRead;
import com.game.discovery.location.PlayerLocationDirectory.LocationStatus;
import com.game.discovery.location.SceneAssetLocator;
import com.game.discovery.location.SceneAssetLocator.Failure;
import com.game.discovery.location.SceneAssetLocator.Found;
import com.game.discovery.location.SceneAssetLocator.NoHolder;
import com.game.discovery.location.SceneAssetLocator.Resolution;
import com.game.discovery.proto.PlayerLocation;
import com.game.discovery.world.RedissonWorldChannelDirectoryStore;
import com.game.guild.war.GuildWarService.BattleLockLookup;
import com.game.guild.war.GuildWarService.GarrisonSnapshots;
import com.game.guild.war.GuildWarService.RecommendedChannel;
import com.game.guild.war.GuildWarService.SceneLocation;
import com.game.guild.war.GuildWarService.SceneLocator;
import com.game.proto.CaptureGarrisonSnapshotRequest;
import com.game.proto.CaptureGarrisonSnapshotResponse;
import com.game.proto.SceneChannelDirectory;
import com.game.proto.SceneChannelInfo;
import com.game.proto.SceneChannelState;
import com.google.protobuf.InvalidProtocolBufferException;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongFunction;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 帮战要问场景侧的几件事：一批玩家此刻在哪张图的哪条分线、在哪一局战斗里，一张图推荐去哪条分线，登记守旗阵时抓拍本人此刻的养成
 * （权威仓 {@code war_logic.go} 的 playerScenesOf / battleLocksOf / recommendedChannel 与 {@code svc/garrison_snapshot.go}）。
 *
 * <p>前几件读 Redis，读失败一律抛出：「不在线」「没在打」「没有推荐线」都是确定的结论，拿它们顶替「读不到」，
 * 玩家会照着缺了一半的面板去开战、悬赏。分线目录是全区共用的，解不开也抛；某个人的位置记录坏了只影响他自己，按不在线并记日志。
 * 抓拍直连持有该玩家的 scene 节点，没拍成要报错，由服务层请玩家稍后再试。
 *
 * <p>方法都阻塞，只在帮会工作线程上调；线程安全。
 */
public final class GuildWarScenes implements SceneLocator, BattleLockLookup, GarrisonSnapshots {

    private static final Logger log = LoggerFactory.getLogger(GuildWarScenes.class);

    private static final long LOOKUP_TIMEOUT_MS = 500;
    /** 抓拍一跳的上限：scene 组一份快照很快，放宽到 2 秒是因为第一次调某个节点还要现建连接。 */
    private static final long CAPTURE_TIMEOUT_MS = 2_000;
    /** 抓拍之后还要开事务入库，从请求预算里留出来的时间。 */
    private static final long STORE_RESERVE_MS = 700;
    /** 出站口超时后自己会失败，多等这一会儿只防 future 永不完成。 */
    private static final long CAPTURE_REPLY_GRACE_MS = 250;

    /** 已发布的分线目录原文；没发布为 null。 */
    @FunctionalInterface
    interface ChannelDirectoryReader {
        byte[] read(int zoneId, int sceneConfigId);
    }

    @FunctionalInterface
    interface CaptureCall {
        CompletableFuture<SceneBattleReply> send(SceneAssetEndpoint endpoint, SceneBattleCall call, Duration timeout);
    }

    private record MapKey(int zoneId, int sceneConfigId) {
    }

    private final LongFunction<CompletableFuture<HolderRead>> holders;
    private final LongFunction<CompletableFuture<Long>> battleLocks;
    private final LongFunction<CompletableFuture<Resolution>> locator;
    private final ChannelDirectoryReader directories;
    private final CaptureCall capture;

    public GuildWarScenes(RedissonClient redis, RedisKeys keys, NodeRpcClients<SceneBattleService> clients) {
        PlayerLocationDirectory locations = new PlayerLocationDirectory(redis, keys);
        NodeDirectory<SceneNodeInfo> scenes = new NodeDirectory<>(redis, keys, NodeTypes.SCENE, SceneNodeInfo.parser());
        this.holders = locations::readHolderAsync;
        this.battleLocks = new BattleLockReader(redis, keys)::battleId;
        this.locator = new SceneAssetLocator(locations, scenes, null)::resolveAsync;
        this.directories = new RedissonWorldChannelDirectoryStore(redis, keys)::read;
        this.capture = (at, call, timeout) -> clients.call(new NodeRpcClients.Target(at.host(), at.port(), at.instanceId()), timeout,
                scene -> scene.captureGarrisonSnapshot(call));
    }

    GuildWarScenes(LongFunction<CompletableFuture<HolderRead>> holders, LongFunction<CompletableFuture<Long>> battleLocks,
                   LongFunction<CompletableFuture<Resolution>> locator, ChannelDirectoryReader directories, CaptureCall capture) {
        this.holders = holders;
        this.battleLocks = battleLocks;
        this.locator = locator;
        this.directories = directories;
        this.capture = capture;
    }

    @Override
    public Map<Long, SceneLocation> locate(int zoneId, Collection<Long> playerIds, Deadline d) {
        Map<Long, SceneLocation> located = new HashMap<>();
        Map<MapKey, List<SceneChannelInfo>> channelsOfMap = new HashMap<>();
        readEach(playerIds, holders, d, "player locations").forEach((playerId, read) -> {
            if (read.status() == LocationStatus.ERROR) {
                log.warn("[guild-war] location record of player {} is corrupt, treated as offline: {}", Long.toUnsignedString(playerId), read.detail());
            }
            PlayerLocation at = read.location();
            if (read.status() != LocationStatus.ONLINE || at.getSceneId() == 0) {
                return;
            }
            int sceneZone = at.getZoneId() != 0 ? at.getZoneId() : zoneId;
            // 同一张图的目录只读一次
            int channelNo = channelsOfMap.computeIfAbsent(new MapKey(sceneZone, at.getSceneConfigId()),
                            map -> channels(map.zoneId(), map.sceneConfigId())).stream()
                    .filter(channel -> channel.getSceneId() == at.getSceneId())
                    .map(SceneChannelInfo::getChannelNo).findFirst().orElse(0);
            located.put(playerId, new SceneLocation(at.getSceneConfigId(), channelNo, at.getSceneId(), sceneZone));
        });
        return located;
    }

    @Override
    public Map<Long, Long> battlesOf(Collection<Long> playerIds, Deadline d) {
        Map<Long, Long> battles = readEach(playerIds, battleLocks, d, "battle locks");
        battles.values().removeIf(battleId -> battleId == 0L);
        return battles;
    }

    /** 每人各发一次读、一起等（键各在各的槽，不能合成一条命令）；任何一个失败就整体抛出。 */
    private static <T> Map<Long, T> readEach(Collection<Long> playerIds, LongFunction<CompletableFuture<T>> read, Deadline d, String what) {
        Map<Long, CompletableFuture<T>> reads = new LinkedHashMap<>();
        for (long playerId : playerIds) {
            if (playerId != 0L && !reads.containsKey(playerId)) {
                reads.put(playerId, read.apply(playerId));
            }
        }
        Deadline.after(LOOKUP_TIMEOUT_MS).earlierOf(d).await(CompletableFuture.allOf(reads.values().toArray(CompletableFuture[]::new)), what);
        Map<Long, T> results = new LinkedHashMap<>();
        reads.forEach((playerId, done) -> results.put(playerId, done.join()));
        return results;
    }

    /** 先挑畅通或繁忙的第一条；都不是（全满、回收中）就给第一条。 */
    @Override
    public RecommendedChannel recommendedChannel(int zoneId, int sceneConfigId) {
        List<SceneChannelInfo> channels = channels(zoneId, sceneConfigId);
        return channels.stream()
                .filter(channel -> channel.getState() == SceneChannelState.SCENE_CHANNEL_STATE_SMOOTH
                        || channel.getState() == SceneChannelState.SCENE_CHANNEL_STATE_BUSY)
                .findFirst().or(() -> channels.stream().findFirst())
                .map(channel -> new RecommendedChannel(channel.getSceneId(), channel.getChannelNo()))
                .orElse(RecommendedChannel.NONE);
    }

    /** 一张图已发布的分线；没发布（或不是大世界图）为空。 */
    private List<SceneChannelInfo> channels(int zoneId, int sceneConfigId) {
        if (zoneId == 0 || sceneConfigId == 0) {
            return List.of();
        }
        byte[] raw = directories.read(zoneId, sceneConfigId);
        if (raw == null) {
            return List.of();
        }
        try {
            return SceneChannelDirectory.parseFrom(raw).getChannelsList();
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("channel directory is unreadable zone=" + Integer.toUnsignedString(zoneId) + " scene_config="
                    + Integer.toUnsignedString(sceneConfigId), e);
        }
    }

    @Override
    public Optional<CaptureGarrisonSnapshotResponse> captureGarrisonSnapshot(long playerId, Deadline d) {
        Deadline budget = d.minusMillis(STORE_RESERVE_MS);
        Resolution holder = Deadline.after(CAPTURE_TIMEOUT_MS).earlierOf(budget).await(locator.apply(playerId), "scene node of the player");
        return switch (holder) {
            case NoHolder none -> Optional.empty();
            case Failure failure -> throw new IllegalStateException("scene node lookup failed: " + failure.reason());
            case Found found -> capture(playerId, found.endpoint(), Math.max(1, Math.min(CAPTURE_TIMEOUT_MS, budget.remainingMillis())));
        };
    }

    private Optional<CaptureGarrisonSnapshotResponse> capture(long playerId, SceneAssetEndpoint endpoint, long timeoutMs) {
        SceneBattleCall call = SceneBattleCall.newBuilder()
                .setTargetInstanceId(endpoint.instanceId())
                .setPlayerId(playerId)
                .setBody(CaptureGarrisonSnapshotRequest.newBuilder().setPlayerId(playerId).build().toByteString())
                .build();
        SceneBattleReply reply = Deadline.after(timeoutMs + CAPTURE_REPLY_GRACE_MS)
                .await(capture.send(endpoint, call, Duration.ofMillis(timeoutMs)), "garrison snapshot from the scene");
        return switch (reply.getStatus()) {
            case SCENE_BATTLE_HANDLED -> {
                try {
                    yield Optional.of(CaptureGarrisonSnapshotResponse.parseFrom(reply.getBody()));
                } catch (InvalidProtocolBufferException e) {
                    throw new IllegalStateException("garrison snapshot reply is unreadable", e);
                }
            }
            // 节点刚换了实例：等同于此刻没有节点持有他
            case SCENE_BATTLE_NOT_HERE -> Optional.empty();
            default -> throw new IllegalStateException("scene refused the garrison snapshot call: " + reply.getStatus());
        };
    }
}
