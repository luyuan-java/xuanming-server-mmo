package com.game.scene.world;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/** 与客户端共用的保守矩形栅格。服务器 (x,y,z) = Unity (z,x,y)。 */
public final class CurrentMapNavigation implements SceneNavigation {
    private static final String YUEXI_REVISION = "yuexi-hd8x-20261128-v001";
    static final String YUEXI_FOLDER = "village/" + YUEXI_REVISION;
    static final String BIYUAN_FOLDER = "biyuan-water-palace/biyuan-body-20261127-v2";
    static final String BAJING_FOLDER = "island/bajing-continuous-20261127-v001";
    static final String QINGLAN_FOLDER = "qinglan-town/qinglan-20261127-v002";
    static final String CANGLAN_FOLDER = "canglan-harbor/canglan-harbor-20261128-v001";
    static final String WATERWHEEL_FOLDER = "waterwheel-courtyard/waterwheel-hd8-20261128";
    static final String SUMMIT_SNOW_FOLDER = "summit-snow/pc18000-summit-hd8-20261128";
    static final String LINGHE_FERRY_FOLDER = "linghe-ferry/linghe-ferry-20261128-v001";
    static final String YUNXIAO_PALACE_FOLDER = "yunxiao-palace/yunxiao-palace-20261128-v001";
    static final String XUANYUAN_TOMB_F1_FOLDER = "xuanyuan-tomb-f1/xuanyuan-tomb-f1-hd4x-20261202-v001";
    static final String MAP19002_FOLDER = "map19002/pc19002-hd8-20261128";
    static final String GUIDENG_MARKET_FOLDER = "guideng-market/guideng-market-20261128-v001";
    static final String MAP08100_FOLDER = "map08100/pc08100-hd4x-20261202";
    static final String MAP10100_FOLDER = "map10100/pc10100-hd8-20261128";
    static final String XUANYUAN_TOMB_F2_FOLDER = "xuanyuan-tomb-f2/xuanyuan-tomb-f2-hd4x-20261202-v002";
    static final String HEFENG_WATER_PAVILION_FOLDER = "hefeng-water-pavilion/hefeng-water-pavilion-20261128-v002";
    static final String XUANCHAO_MARSH_FOLDER = "xuanchao-marsh/xuanchao-marsh-20261128-v001";
    static final String TINGZHU_VILLAGE_FOLDER = "tingzhu-village/tingzhu-village-20261128-v001";
    static final String YUNYIN_ESTATE_FOLDER = "yunyin-estate/yunyin-estate-20261128-v001";
    static final String PALACE_GALLERY_FOLDER = "palace-gallery/palace-gallery-hd4-20261202-v001";
    static final String XUANYUAN_TOMB_F3_FOLDER = "xuanyuan-tomb-f3/xuanyuan-tomb-f3-hd4x-20261202-v004";
    static final String BEIHAI_BEACH_FOLDER = "beihai-beach/beihai-beach-hd4x-20261202-v001";
    static final String WUMING_TOWN_FOLDER = "wuming-town/wuming-town-1to1-20261204";
    static final String TAOLIU_FOREST_FOLDER = "taoliu-forest/taoliu-forest-hd4x-20261202";
    static final String MAP01007_FOLDER = "map01007/pc01007-hd8x-2048-20261202";
    static final String MAP08000_FOLDER = "map08000/pc08000-taiji-hd4x-20261202";
    static final String MAP08200_FOLDER = "map08200/pc08200-hd4x-20261202";
    static final String MAP09000_FOLDER = "map09000/pc09000-shoreline-v006-runtime2048-20261204";
    static final String MAP15000_FOLDER = "map15000/pc15000-spring-393-7680x9192-20261202";
    static final String MAP19000_FOLDER = "map19000/pc19000-hd4x-20261202-v001";
    static final String MAP23007_FOLDER = "map23007/pc23007-hd4x-v003-495-492";
    static final String YUNQI_ISLAND_FOLDER = "yunqi-island/yunqi-island-hd8x-20261127";
    static final String MAIN_GUIYUAN_FOLDER = "main/rebuild-20261204-hd4x-pure-q";
    static final String TAIXUAN_TEMPLE_FOLDER = "taixuan-temple/taixuan-temple-dual-20261127-v001";
    static final String MAP02000_FOLDER = "map02000/map09-02000-1to1-20261204";
    static final String MAP04000_FOLDER = "map04000/pc04000-hd4x-20261202-v001";
    static final String MAP06000_FOLDER = "map06000/pc06000-lindi-hd4x-nearfix-20261205";
    static final String MAP11005_FOLDER = "map11005/pc11005-full-density-20261204-v001";
    static final String MAP24000_FOLDER = "map24000/festival24000hd4xnf1s499m496";
    static final String MAP60000_FOLDER = "map60000/pc60000-double-halls-hd4x-close-detail-20261204";
    static final String MAP23000_FOLDER = "map23000/pc23000-hd-20261202-v003";
    static final String MAP11000_FOLDER = "map11000/map03-festivals-v001";
    static final String WULONG_CAVERN_FOLDER = "wulong-cavern/map20-wulong-hd-20261202-v003";
    static final String MAP01000_FOLDER = "map01000/pc01000-lowland-near-detail-v2-20261204";
    static final String MAP50001_FOLDER = "map50001/pc50001-spring-hd4x-20261204-v004";
    static final String FENGHUANG_MOUNTAIN_FOLDER = "fenghuang-mountain/map04-fenghuang-hd8000-20261128";
    static final String MAP40140_FOLDER = "map40140/pc40140-hd4x-20261202";
    static final String MAP14_COURTYARD_FOLDER = "map14-courtyard/pc08000-map14-courtyard-hd-v001";
    static final String DIEYUN_PASS_FOLDER = "dieyun-pass/dieyun-pass-hd4x-20261203";
    static final String LUTING_FERRY_FOLDER = "luting-ferry/luting-ferry-v003-20261204";
    static final String CHITAO_MARKET_FOLDER = "chitao-market/chitao-market-hd4x-20261204";
    static final String MAP03000_FOLDER = "map03000/pc03000-festivals-hd8-20261205-v001";
    static final String MAP07000_FOLDER = "map07000/pc07000-hd4x-20261202";
    static final String MAP07001_FOLDER = "map07001/pc07001-festivals-20261123-v001";
    static final String MAP08001_FOLDER = "map08001/pc08001-hd4x-20261124-v001";
    static final String MAP33009_FOLDER = "map33009/pc33009-festivals-20261123-v001";
    static final String MAP41081_FOLDER = "map41081/pc41081-festivals-20261123-v001";
    static final String WATERFALL_TOWN_FOLDER = "waterfall-town/pc01000-map01-native-20261204";
    static final String WINDMOON_GARDEN_FOLDER = "windmoon-garden/pc07000-spring-255-20261203-v001";
    private static final int RESOLUTION = 150;
    private static final double CELL_SIZE = 2;
    private static final double BACKOFF = 0.05;
    private final byte[] mask;
    private final Vec3 spawn;
    private final int columns, rows;
    private final double originX, originZ, cellSize;
    private final double minX, minZ, maxX, maxZ;
    private final int[] connectedDomains;
    private final boolean requiresConnectedTeleport;

    CurrentMapNavigation(byte[] mask, Vec3 spawn) {
        this(mask, spawn, RESOLUTION, RESOLUTION, CELL_SIZE, 50, 0, 50, 0, 350, 300);
    }

    /** 场景 3 只有引用正式版本化资源路径时才切换到月汐湾矩形栅格（单连通域校验）。 */
    static CurrentMapNavigation loadYuexi(Path root) {
        CurrentMapNavigation map = loadVersionedCurrentMap(root, YUEXI_FOLDER, 3);
        for (int row = 0; row < map.rows; row++) {
            for (int col = 0; col < map.columns; col++) {
                if (!map.cell(col, row)) continue;
                int label = map.connectedDomains[row * map.columns + col];
                if (label != 1) {
                    throw new IllegalArgumentException("月汐湾导航含有效范围外或与出生点断开的可走格: " + root.resolve(YUEXI_FOLDER));
                }
            }
        }
        return map;
    }

    /** 通用 schemaVersion=2 版本化主世界导航包（如场景 5 碧渊水宫）；校验 sceneId / key / revision 与位图 SHA256。 */
    static CurrentMapNavigation loadVersionedCurrentMap(Path root, String relativeFolder, int expectedSceneId) {
        Path folder = root.resolve(relativeFolder);
        try {
            byte[] sourceBytes = Files.readAllBytes(folder.resolve("source.json"));
            JsonNode source = new ObjectMapper().readTree(sourceBytes);
            String key = source.path("key").asText("");
            String revision = source.path("revision").asText("");
            String expectedFolder = key + "/" + revision;
            String encoding = source.path("maskEncoding").asText("");
            if (!source.path("schemaVersion").isIntegralNumber() || source.path("schemaVersion").intValue() != 2
                    || !source.path("sceneId").isIntegralNumber() || source.path("sceneId").intValue() != expectedSceneId
                    || key.isEmpty() || revision.isEmpty() || !relativeFolder.equals(expectedFolder)
                    || (!encoding.isEmpty() && !"base64-msb-first-row-major-top-to-bottom".equals(encoding))) {
                throw new IllegalArgumentException("新版主世界导航身份与目录不匹配: " + folder);
            }
            CurrentMapNavigation map = loadRectangular(source, Files.readAllBytes(folder.resolve("walkmask.txt")), folder);
            if (source.has("walkableCellCount")) {
                int count = 0;
                for (int row = 0; row < map.rows; row++) {
                    for (int col = 0; col < map.columns; col++) {
                        if (map.cell(col, row)) count++;
                    }
                }
                if (count != positiveInteger(source, "walkableCellCount")) {
                    throw new IllegalArgumentException("新版主世界导航可走格计数不一致: " + folder);
                }
            }
            return map;
        } catch (IOException e) {
            throw new UncheckedIOException("读取新版主世界导航失败: " + folder, e);
        }
    }

    private static boolean rectangleEquals(JsonNode rect, double x, double z, double width, double height) {
        return coordinate(rect, "x") == x && coordinate(rect, "y") == z
                && coordinate(rect, "width") == width && coordinate(rect, "height") == height;
    }

    /** 矩形栅格使用世界原点定位；有效区域可截断末行、末列，不能扩张到整格。 */
    CurrentMapNavigation(byte[] mask, Vec3 spawn, int columns, int rows, double cellSize,
                         double originX, double originZ, double minX, double minZ, double maxX, double maxZ) {
        this(mask, spawn, columns, rows, cellSize, originX, originZ, minX, minZ, maxX, maxZ, false);
    }

    private CurrentMapNavigation(byte[] mask, Vec3 spawn, int columns, int rows, double cellSize,
                                 double originX, double originZ, double minX, double minZ, double maxX, double maxZ,
                                 boolean requiresConnectedTeleport) {
        long cells = (long) columns * rows;
        if (columns <= 0 || rows <= 0 || cells > 1_000_000 || mask.length != (cells + 7) / 8
                || !Double.isFinite(cellSize) || cellSize <= 0
                || !Double.isFinite(originX) || !Double.isFinite(originZ)
                || !Double.isFinite(minX) || !Double.isFinite(minZ) || !Double.isFinite(maxX) || !Double.isFinite(maxZ)
                || minX < originX || minZ < originZ || maxX <= minX || maxZ <= minZ
                || maxX > originX + columns * cellSize || maxZ > originZ + rows * cellSize
                || (cells % 8 != 0 && (mask[mask.length - 1] & ((1 << (8 - cells % 8)) - 1)) != 0)) {
            throw new IllegalArgumentException("当前地图遮罩长度或尾部填充位错误");
        }
        this.columns = columns;
        this.rows = rows;
        this.cellSize = cellSize;
        this.originX = originX;
        this.originZ = originZ;
        this.minX = minX;
        this.minZ = minZ;
        this.maxX = maxX;
        this.maxZ = maxZ;
        this.requiresConnectedTeleport = requiresConnectedTeleport;
        this.mask = mask.clone();
        this.spawn = spawn;
        if (!isWalkable(spawn) || spawn.z() != 0) {
            throw new IllegalArgumentException("当前地图出生点不在可走地面上");
        }
        connectedDomains = labelConnectedDomains();
    }

    /** schema 2 为新版主世界与隔离联调地图共用的矩形和位图格式。 */
    static CurrentMapNavigation loadRectangular(JsonNode source, byte[] text, Path folder) {
        byte[] mask = Base64.getDecoder().decode(new String(text, java.nio.charset.StandardCharsets.US_ASCII).trim());
        if (!sha256(text).equals(source.path("walkmaskSha256").asText())
                || !sha256(mask).equals(source.path("walkmaskPackedSha256").asText())) {
            throw new IllegalArgumentException("导航位图 SHA256 不一致: " + folder);
        }

        JsonNode world = source.path("worldRect"), effective = source.path("effectiveWorldRect");
        double x = coordinate(world, "x"), z = coordinate(world, "y");
        double width = coordinate(world, "width"), height = coordinate(world, "height");
        double size = coordinate(source, "cellSize");
        int columns = positiveInteger(source, "walkmaskColumns"), rows = positiveInteger(source, "walkmaskRows");
        if (width <= 0 || height <= 0 || size <= 0
                || columns != Math.ceil(width / size) || rows != Math.ceil(height / size)) {
            throw new IllegalArgumentException("导航栅格与世界矩形宽高不匹配: " + folder);
        }
        double ex = coordinate(effective, "x"), ez = coordinate(effective, "y");
        double ew = coordinate(effective, "width"), eh = coordinate(effective, "height");
        JsonNode spawn = source.path("spawnWorld");
        return new CurrentMapNavigation(mask,
                new Vec3(coordinate(spawn, "z"), coordinate(spawn, "x"), coordinate(spawn, "y")),
                columns, rows, size, x, z, Math.max(x, ex), Math.max(z, ez),
                Math.min(x + width, ex + ew), Math.min(z + height, ez + eh), true);
    }

    private static double coordinate(JsonNode object, String key) {
        JsonNode node = object.path(key);
        if (!node.isNumber() || !Double.isFinite(node.doubleValue())) {
            throw new IllegalArgumentException("导航坐标必须为有限数值: " + key);
        }
        return node.doubleValue();
    }

    private static int positiveInteger(JsonNode object, String key) {
        JsonNode node = object.path(key);
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.intValue() <= 0) {
            throw new IllegalArgumentException("导航维度必须为正整数: " + key);
        }
        return node.intValue();
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Vec3 spawn() { return spawn; }

    boolean requiresConnectedTeleport() { return requiresConnectedTeleport; }

    /** 瞬移只比较可达域，不要求两点间直线可走；四连通不会把对角相触的平台合并。 */
    boolean sameConnectedDomain(Vec3 from, Vec3 to) {
        if (!isWalkable(from) || !isWalkable(to)) return false;
        int start = (int) Math.floor((from.x() - originZ) / cellSize) * columns
                + (int) Math.floor((from.y() - originX) / cellSize);
        int end = (int) Math.floor((to.x() - originZ) / cellSize) * columns
                + (int) Math.floor((to.y() - originX) / cellSize);
        return connectedDomains[start] != 0 && connectedDomains[start] == connectedDomains[end];
    }

    // 仅装配时标记一次，归队瞬移不在场景线程上重新遍历整个地图。
    private int[] labelConnectedDomains() {
        int[] domains = new int[columns * rows];
        int[] queue = new int[domains.length];
        int label = 0;
        for (int start = 0; start < domains.length; start++) {
            if (domains[start] != 0 || !domainCell(start % columns, start / columns)) continue;
            domains[start] = ++label;
            int head = 0, tail = 0;
            queue[tail++] = start;
            while (head < tail) {
                int at = queue[head++], col = at % columns, row = at / columns;
                for (int direction = 0; direction < 4; direction++) {
                    int x = col + (direction == 0 ? 1 : direction == 1 ? -1 : 0);
                    int y = row + (direction == 2 ? 1 : direction == 3 ? -1 : 0);
                    if (!domainCell(x, y)) continue;
                    int next = y * columns + x;
                    if (domains[next] == 0) {
                        domains[next] = label;
                        queue[tail++] = next;
                    }
                }
            }
        }
        return domains;
    }

    private boolean domainCell(int col, int row) {
        return cell(col, row) && originX + (col + 1) * cellSize > minX
                && originX + col * cellSize < maxX && originZ + (row + 1) * cellSize > minZ
                && originZ + row * cellSize < maxZ;
    }

    @Override
    public boolean isWalkable(Vec3 point) {
        return point.isFinite() && point.y() >= minX && point.y() < maxX && point.x() >= minZ && point.x() < maxZ
                && cell((int) Math.floor((point.y() - originX) / cellSize),
                        (int) Math.floor((point.x() - originZ) / cellSize));
    }

    /** col 向 Unity x 正向，row 向 Unity z 正向；存盘位序的行则从图片上方开始。 */
    private boolean cell(int col, int row) {
        if (col < 0 || row < 0 || col >= columns || row >= rows) return false;
        int bit = (rows - 1 - row) * columns + col;
        return (mask[bit / 8] & (1 << (7 - bit % 8))) != 0;
    }

    @Override
    public Vec3 velocity(Vec3 velocity) { return new Vec3(velocity.x(), velocity.y(), 0); }

    @Override
    public Move trace(Vec3 from, Vec3 to) {
        if (!isWalkable(from)) return new Move(spawn, true);
        if (!MovementRules.insideWorld(to)) return new Move(new Vec3(from.x(), from.y(), 0), true);
        double u = (from.y() - originX) / cellSize;
        double v = (from.x() - originZ) / cellSize;
        double du = (to.y() - from.y()) / cellSize;
        double dv = (to.x() - from.x()) / cellSize;
        // 与半开有效矩形求最早出界参数；末格可能只有 0.4 m，不能等到下一整格线。
        double boundary = Double.POSITIVE_INFINITY;
        if (to.y() < minX) boundary = Math.min(boundary, (minX - from.y()) / (to.y() - from.y()));
        if (to.y() >= maxX) boundary = Math.min(boundary, (maxX - from.y()) / (to.y() - from.y()));
        if (to.x() < minZ) boundary = Math.min(boundary, (minZ - from.x()) / (to.x() - from.x()));
        if (to.x() >= maxZ) boundary = Math.min(boundary, (maxZ - from.x()) / (to.x() - from.x()));
        int col = (int) Math.floor(u), row = (int) Math.floor(v);
        int sx = du > 0 ? 1 : du < 0 ? -1 : 0;
        int sy = dv > 0 ? 1 : dv < 0 ? -1 : 0;
        double deltaX = sx == 0 ? Double.POSITIVE_INFINITY : 1 / Math.abs(du);
        double deltaY = sy == 0 ? Double.POSITIVE_INFINITY : 1 / Math.abs(dv);
        double nextX = sx > 0 ? (col + 1 - u) / du : sx < 0 ? (col - u) / du : Double.POSITIVE_INFINITY;
        double nextY = sy > 0 ? (row + 1 - v) / dv : sy < 0 ? (row - v) / dv : Double.POSITIVE_INFINITY;
        // 每次至少跨过一条格线；越出矩形边界立即阻挡，无需采样步长或无限循环。
        while (Math.min(nextX, nextY) <= Math.min(1, boundary)) {
            double at = Math.min(nextX, nextY);
            boolean crossX = nextX <= nextY + 1e-12;
            boolean crossY = nextY <= nextX + 1e-12;
            if ((crossX && !cell(col + sx, row)) || (crossY && !cell(col, row + sy))
                    || (crossX && crossY && !cell(col + sx, row + sy))) {
                return blocked(from, to, at);
            }
            if (crossX) { col += sx; nextX += deltaX; }
            if (crossY) { row += sy; nextY += deltaY; }
        }
        if (boundary <= 1) return blocked(from, to, boundary);
        return new Move(new Vec3(to.x(), to.y(), 0), false);
    }

    private Move blocked(Vec3 from, Vec3 to, double at) {
        double distance = from.horizontalDistance(to);
        double fraction = Math.max(0, at - (distance > 0 ? BACKOFF / distance : 0));
        return new Move(new Vec3(from.x() + (to.x() - from.x()) * fraction,
                from.y() + (to.y() - from.y()) * fraction, 0), true);
    }

    /**
     * 在起点所在 4-连通域内查找离 target 欧氏距离最近的可走点（无搜索半径限制）。
     * 目标已可走且同连通域时返回精确目标点；否则返回最近可达格的有效中心（等距优先离起点更近）。
     */
    public Optional<Vec3> findNearestReachable(Vec3 from, Vec3 target) {
        if (from == null || target == null || !isWalkable(from) || !target.isFinite()) return Optional.empty();
        int startCol = clampIndex((int) Math.floor((from.y() - originX) / cellSize), columns);
        int startRow = clampIndex((int) Math.floor((from.x() - originZ) / cellSize), rows);
        int startDomain = connectedDomains[startRow * columns + startCol];
        if (startDomain == 0) return Optional.empty();

        if (isWalkable(target)) {
            int targetCol = clampIndex((int) Math.floor((target.y() - originX) / cellSize), columns);
            int targetRow = clampIndex((int) Math.floor((target.x() - originZ) / cellSize), rows);
            if (connectedDomains[targetRow * columns + targetCol] == startDomain) {
                return Optional.of(new Vec3(target.x(), target.y(), 0));
            }
        }

        int bestIdx = findNearestReachableCellIndex(startDomain, from, target);
        if (bestIdx < 0) return Optional.empty();
        return Optional.of(cellCenter(bestIdx % columns, bestIdx / columns));
    }

    /**
     * 贴近寻路：起点必须合法，终点允许在阻挡、地图外或孤岛；
     * 输出从起点到起点连通域内欧氏最近可走点的合法路径（每段保证 trace 不阻挡）。
     */
    public List<Vec3> findApproachPath(Vec3 from, Vec3 target) {
        Optional<Vec3> resolved = findNearestReachable(from, target);
        if (resolved.isEmpty()) return List.of();
        Vec3 start = new Vec3(from.x(), from.y(), 0);
        Vec3 goal = resolved.get();
        if (start.horizontalDistance(goal) <= 0.05) return List.of(start);
        if (!trace(start, goal).blocked()) return List.of(start, goal);

        int startCol = clampIndex((int) Math.floor((start.y() - originX) / cellSize), columns);
        int startRow = clampIndex((int) Math.floor((start.x() - originZ) / cellSize), rows);
        int goalCol = clampIndex((int) Math.floor((goal.y() - originX) / cellSize), columns);
        int goalRow = clampIndex((int) Math.floor((goal.x() - originZ) / cellSize), rows);
        int startIdx = startRow * columns + startCol;
        int goalIdx = goalRow * columns + goalCol;
        if (startIdx == goalIdx) return List.of(start, goal);

        int total = columns * rows;
        double[] g = new double[total];
        Arrays.fill(g, Double.POSITIVE_INFINITY);
        boolean[] closed = new boolean[total];
        int[] parent = new int[total];
        Arrays.fill(parent, -1);
        g[startIdx] = 0;

        int[] heapCells = new int[64];
        double[] heapScores = new double[64];
        int heapSize = 0;
        heapCells[0] = startIdx;
        heapScores[0] = octileHeuristic(startCol, startRow, goalCol, goalRow);
        heapSize = 1;

        final int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        while (heapSize > 0) {
            int cur = heapCells[0];
            heapSize--;
            if (heapSize > 0) {
                int lastCell = heapCells[heapSize];
                double lastScore = heapScores[heapSize];
                int idx = 0;
                while (true) {
                    int left = (idx << 1) + 1;
                    if (left >= heapSize) break;
                    int right = left + 1;
                    int smallest = (right < heapSize && heapScores[right] < heapScores[left]) ? right : left;
                    if (lastScore <= heapScores[smallest]) break;
                    heapCells[idx] = heapCells[smallest];
                    heapScores[idx] = heapScores[smallest];
                    idx = smallest;
                }
                heapCells[idx] = lastCell;
                heapScores[idx] = lastScore;
            }
            if (closed[cur]) continue;
            closed[cur] = true;
            if (cur == goalIdx) break;

            int cc = cur % columns, cr = cur / columns;
            double curG = g[cur];
            for (int[] d : dirs) {
                int nc = cc + d[0], nr = cr + d[1];
                if (!domainCell(nc, nr)) continue;
                int next = nr * columns + nc;
                if (closed[next]) continue;
                boolean diag = d[0] != 0 && d[1] != 0;
                if (diag && (!domainCell(cc + d[0], cr) || !domainCell(cc, cr + d[1]))) continue;
                double tentative = curG + (diag ? 1.4142135623730951 : 1.0);
                if (tentative >= g[next]) continue;
                g[next] = tentative;
                parent[next] = cur;
                double f = tentative + octileHeuristic(nc, nr, goalCol, goalRow);
                if (heapSize == heapCells.length) {
                    heapCells = Arrays.copyOf(heapCells, heapCells.length * 2);
                    heapScores = Arrays.copyOf(heapScores, heapScores.length * 2);
                }
                int pos = heapSize++;
                while (pos > 0) {
                    int p = (pos - 1) >> 1;
                    if (heapScores[p] <= f) break;
                    heapCells[pos] = heapCells[p];
                    heapScores[pos] = heapScores[p];
                    pos = p;
                }
                heapCells[pos] = next;
                heapScores[pos] = f;
            }
        }
        if (parent[goalIdx] < 0) return List.of();

        List<Vec3> raw = new ArrayList<>();
        raw.add(goal);
        for (int cur = parent[goalIdx]; cur != startIdx && cur >= 0; cur = parent[cur]) {
            raw.add(cellCenter(cur % columns, cur / columns));
        }
        raw.add(start);
        Collections.reverse(raw);
        if (raw.size() <= 2) return List.copyOf(raw);

        List<Vec3> smoothed = new ArrayList<>();
        smoothed.add(raw.getFirst());
        int anchor = 0;
        while (anchor < raw.size() - 1) {
            int furthest = anchor + 1;
            for (int cand = raw.size() - 1; cand > anchor + 1; cand--) {
                if (!trace(raw.get(anchor), raw.get(cand)).blocked()) {
                    furthest = cand;
                    break;
                }
            }
            smoothed.add(raw.get(furthest));
            anchor = furthest;
        }
        return List.copyOf(smoothed);
    }

    private int findNearestReachableCellIndex(int startDomain, Vec3 from, Vec3 target) {
        double tx = target.y(), tz = target.x();
        int seedCol = clampIndex((int) Math.floor((tx - originX) / cellSize), columns);
        int seedRow = clampIndex((int) Math.floor((tz - originZ) / cellSize), rows);
        int maxRadius = Math.max(Math.max(seedCol, columns - 1 - seedCol), Math.max(seedRow, rows - 1 - seedRow));
        double outsideX = tx < minX ? minX - tx : tx > maxX ? tx - maxX : 0;
        double outsideZ = tz < minZ ? minZ - tz : tz > maxZ ? tz - maxZ : 0;

        int bestIdx = -1;
        double bestDistSq = Double.POSITIVE_INFINITY;
        double bestStartDistSq = Double.POSITIVE_INFINITY;

        for (int r = 0; r <= maxRadius; r++) {
            if (bestIdx >= 0 && r > 0) {
                double minVertXGap = Double.POSITIVE_INFINITY;
                if (seedCol + r < columns)
                    minVertXGap = Math.min(minVertXGap, Math.max(0, originX + (seedCol + r) * cellSize - tx));
                if (seedCol - r >= 0)
                    minVertXGap = Math.min(minVertXGap, Math.max(0, tx - (originX + (seedCol - r + 1) * cellSize)));

                double minHorizZGap = Double.POSITIVE_INFINITY;
                if (seedRow + r < rows)
                    minHorizZGap = Math.min(minHorizZGap, Math.max(0, originZ + (seedRow + r) * cellSize - tz));
                if (seedRow - r >= 0)
                    minHorizZGap = Math.min(minHorizZGap, Math.max(0, tz - (originZ + (seedRow - r + 1) * cellSize)));

                double vertMinSq = Double.isInfinite(minVertXGap) ? Double.POSITIVE_INFINITY
                        : minVertXGap * minVertXGap + outsideZ * outsideZ;
                double horizMinSq = Double.isInfinite(minHorizZGap) ? Double.POSITIVE_INFINITY
                        : outsideX * outsideX + minHorizZGap * minHorizZGap;
                if (Math.min(vertMinSq, horizMinSq) > bestDistSq + 1e-6) break;
            }

            if (r == 0) {
                int idx = seedRow * columns + seedCol;
                if (connectedDomains[idx] == startDomain) {
                    Vec3 c = cellCenter(seedCol, seedRow);
                    bestIdx = idx;
                    bestDistSq = horizontalDistSq(c, target);
                    bestStartDistSq = horizontalDistSq(c, from);
                }
                continue;
            }

            int minCol = Math.max(0, seedCol - r), maxCol = Math.min(columns - 1, seedCol + r);
            int minRow = Math.max(0, seedRow - r + 1), maxRow = Math.min(rows - 1, seedRow + r - 1);

            if (seedRow + r < rows) {
                int row = seedRow + r;
                for (int col = minCol; col <= maxCol; col++) {
                    int idx = row * columns + col;
                    if (connectedDomains[idx] != startDomain) continue;
                    Vec3 c = cellCenter(col, row);
                    double dSq = horizontalDistSq(c, target), sSq = horizontalDistSq(c, from);
                    if (bestIdx < 0 || dSq < bestDistSq - 1e-6 || (Math.abs(dSq - bestDistSq) <= 1e-6 && sSq < bestStartDistSq)) {
                        bestIdx = idx; bestDistSq = dSq; bestStartDistSq = sSq;
                    }
                }
            }
            if (seedRow - r >= 0) {
                int row = seedRow - r;
                for (int col = minCol; col <= maxCol; col++) {
                    int idx = row * columns + col;
                    if (connectedDomains[idx] != startDomain) continue;
                    Vec3 c = cellCenter(col, row);
                    double dSq = horizontalDistSq(c, target), sSq = horizontalDistSq(c, from);
                    if (bestIdx < 0 || dSq < bestDistSq - 1e-6 || (Math.abs(dSq - bestDistSq) <= 1e-6 && sSq < bestStartDistSq)) {
                        bestIdx = idx; bestDistSq = dSq; bestStartDistSq = sSq;
                    }
                }
            }
            if (seedCol - r >= 0) {
                int col = seedCol - r;
                for (int row = minRow; row <= maxRow; row++) {
                    int idx = row * columns + col;
                    if (connectedDomains[idx] != startDomain) continue;
                    Vec3 c = cellCenter(col, row);
                    double dSq = horizontalDistSq(c, target), sSq = horizontalDistSq(c, from);
                    if (bestIdx < 0 || dSq < bestDistSq - 1e-6 || (Math.abs(dSq - bestDistSq) <= 1e-6 && sSq < bestStartDistSq)) {
                        bestIdx = idx; bestDistSq = dSq; bestStartDistSq = sSq;
                    }
                }
            }
            if (seedCol + r < columns) {
                int col = seedCol + r;
                for (int row = minRow; row <= maxRow; row++) {
                    int idx = row * columns + col;
                    if (connectedDomains[idx] != startDomain) continue;
                    Vec3 c = cellCenter(col, row);
                    double dSq = horizontalDistSq(c, target), sSq = horizontalDistSq(c, from);
                    if (bestIdx < 0 || dSq < bestDistSq - 1e-6 || (Math.abs(dSq - bestDistSq) <= 1e-6 && sSq < bestStartDistSq)) {
                        bestIdx = idx; bestDistSq = dSq; bestStartDistSq = sSq;
                    }
                }
            }
        }
        return bestIdx;
    }

    private Vec3 cellCenter(int col, int row) {
        double x0 = Math.max(originX + col * cellSize, minX);
        double x1 = Math.min(originX + (col + 1) * cellSize, maxX);
        double z0 = Math.max(originZ + row * cellSize, minZ);
        double z1 = Math.min(originZ + (row + 1) * cellSize, maxZ);
        return new Vec3((z0 + z1) * 0.5, (x0 + x1) * 0.5, 0);
    }

    private static int clampIndex(int value, int limit) {
        return Math.max(0, Math.min(limit - 1, value));
    }

    private static double horizontalDistSq(Vec3 a, Vec3 b) {
        double dx = a.x() - b.x(), dy = a.y() - b.y();
        return dx * dx + dy * dy;
    }

    private static double octileHeuristic(int c1, int r1, int c2, int r2) {
        int dc = Math.abs(c1 - c2), dr = Math.abs(r1 - r2);
        return Math.max(dc, dr) + 0.4142135623730951 * Math.min(dc, dr);
    }
}
