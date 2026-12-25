package com.game.scene.world;

import com.game.navigation.MsetReader;
import com.game.navigation.ServerNavMeshQuery;
import com.game.table.BaseSceneTable;
import com.game.table.ClassTable;
import com.game.table.ConfigTables;
import com.game.table.DungeonTable;
import com.game.table.SkillRows;
import com.game.table.WorldTable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * 以配置表快照（{@link ConfigTables}）为数据源的 {@link SceneTables}。
 *
 * <p>派生数据（主世界配置列表、初始技能）在构造时一次算好；配置热更 = 用新快照重建本对象。
 */
public final class ConfigSceneTables implements SceneTables {

    /** 基线常量 {@code kTianyongSpawn}（mmorpg {@code spatial/constants/nav.h}）：BaseScene 没有有效出生点时的兜底。 */
    public static final Vec3 DEFAULT_SPAWN = new Vec3(180.0, 200.0, 0.0);
    private static final String NAV_PREFIX = "data/scene_nav_bin/";
    private static final String CURRENT_NAV_PREFIX = NAV_PREFIX + "current_maps/";

    private final ConfigTables tables;
    private final com.game.scene.skill.ClassSkillCatalog classSkills;
    private final List<Integer> worldSceneConfigIds;
    private final List<Integer> initialSkills;
    private final Map<Integer, SceneNavigation> navigation;

    private ConfigSceneTables(ConfigTables tables, List<Integer> worldSceneConfigIds, List<Integer> initialSkills,
                              Map<Integer, SceneNavigation> navigation) {
        this.tables = tables;
        this.classSkills = com.game.scene.skill.ClassSkillCatalog.from(tables);
        this.worldSceneConfigIds = worldSceneConfigIds;
        this.initialSkills = initialSkills;
        this.navigation = Map.copyOf(navigation);
    }

    /**
     * World 表为空时直接失败（没有可创建的主世界）。BaseScene 写了导航路径的地图必须真能加载：主世界栅格在
     * {@code navigationRoot}（{@code navmesh/current_maps}），副本与镜像的网格在它旁边的 {@code mset}；
     * 缺文件、内容损坏、出生点对不上或路径不认识都拒绝启动，不退成「没有导航」。
     */
    public static ConfigSceneTables from(ConfigTables tables, Path navigationRoot) {
        Set<Integer> world = new LinkedHashSet<>();
        for (WorldTable row : tables.world().all()) {
            if (row.getSceneId() != 0) {
                world.add(row.getSceneId());
            }
        }
        if (world.isEmpty()) {
            throw new IllegalStateException("World 表为空，无法创建主世界场景（检查 game.table-dir）");
        }

        SkillRows skillTable = tables.skill();
        Set<Integer> skills = new LinkedHashSet<>();
        for (ClassTable row : tables.classTable().all()) {
            for (int skill : row.getSkillList()) {
                if (skill != 0 && skillTable.contains(skill)) {
                    skills.add(skill);
                }
            }
        }
        Map<String, CurrentMapNavigation> loaded = new HashMap<>();
        Map<String, ServerNavMeshQuery> meshes = new HashMap<>();
        Map<Integer, SceneNavigation> navigation = new HashMap<>();
        for (BaseSceneTable row : tables.baseScene().all()) {
            String nav = row.getNavBinFile().replace('\\', '/');
            if (nav.isEmpty()) {
                continue;
            }
            Vec3 spawn = new Vec3(row.getSpawnX(), row.getSpawnY(), row.getSpawnZ());
            if (nav.startsWith(CURRENT_NAV_PREFIX)) {
                if (!nav.endsWith("/scene.bin")) {
                    throw new IllegalStateException("新版主世界导航路径缺少 /scene.bin: " + row.getId());
                }
                String relativeFolder = nav.substring(CURRENT_NAV_PREFIX.length(), nav.length() - "/scene.bin".length());
                int expectedSceneId = row.getId();
                CurrentMapNavigation grid = loaded.computeIfAbsent(relativeFolder,
                        k -> CurrentMapNavigation.loadVersionedCurrentMap(navigationRoot, k, expectedSceneId));
                if (!spawn.isFinite() || spawn.z() != grid.spawn().z()
                        || grid.spawn().horizontalDistance(spawn) > 1e-9 || !grid.isWalkable(spawn)) {
                    throw new IllegalStateException("BaseScene 出生点与新版主世界导航不一致: " + row.getId());
                }
                navigation.put(row.getId(), grid);
            } else if (nav.startsWith(NAV_PREFIX) && nav.endsWith(".bin") && nav.indexOf('/', NAV_PREFIX.length()) < 0) {
                ServerNavMeshQuery mesh = meshes.computeIfAbsent(nav.substring(NAV_PREFIX.length()),
                        file -> loadMesh(navigationRoot.resolveSibling("mset").resolve(file)));
                navigation.put(row.getId(), new MeshSceneNavigation(mesh, spawn));
            } else {
                throw new IllegalStateException("Unsupported BaseScene navigation path, scene_config_id=" + row.getId()
                        + " nav_bin_file=" + nav);
            }
        }
        return new ConfigSceneTables(tables, List.copyOf(world), List.copyOf(skills), navigation);
    }

    /** 文件缺失或损坏都让节点起不来：没有网格的副本等于没有墙。 */
    static ServerNavMeshQuery loadMesh(Path file) {
        try {
            return new ServerNavMeshQuery(new MsetReader().read(file));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load scene navigation mesh: " + file, e);
        }
    }

    @Override
    public List<Integer> worldSceneConfigIds() {
        return worldSceneConfigIds;
    }

    @Override
    public Vec3 spawnPoint(int sceneConfigId) {
        if (navigation.get(sceneConfigId) instanceof MeshSceneNavigation mesh) {
            return mesh.spawn();
        }
        Optional<BaseSceneTable> row = tables.baseScene().find(sceneConfigId);
        if (row.isEmpty()) {
            return DEFAULT_SPAWN;
        }
        Vec3 spawn = new Vec3(row.get().getSpawnX(), row.get().getSpawnY(), row.get().getSpawnZ());
        return spawn.isFinite() && !spawn.isOrigin() ? spawn : DEFAULT_SPAWN;
    }

    @Override
    public SceneNavigation navigation(int sceneConfigId) {
        return navigation.getOrDefault(sceneConfigId, SceneNavigation.NONE);
    }

    @Override
    public List<Integer> initialSkills() {
        return initialSkills;
    }

    @Override
    public List<Integer> initialSkills(int classId) {
        return tables.classTable().find(classId).map(ClassTable::getSkillList).orElse(List.of());
    }

    @Override
    public com.game.scene.skill.ClassSkillCatalog classSkills() { return classSkills; }

    @Override
    public boolean mirrorExists(int mirrorConfigId) {
        // 主键是 uint32、按 int 位型存：直接按位型查即是无符号查找（≥ 2^31 的值为负，表里不可能有）
        return mirrorConfigId != 0 && tables.mirror().contains(mirrorConfigId);
    }

    @Override
    public OptionalInt dungeonSceneConfigId(int dungeonConfigId) {
        if (dungeonConfigId == 0) {
            return OptionalInt.empty();
        }
        Optional<DungeonTable> row = tables.dungeon().find(dungeonConfigId);
        if (row.isEmpty() || row.get().getSceneId() == 0) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(row.get().getSceneId());
    }
}
