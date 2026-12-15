package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

@EnabledIf("com.game.scene.world.CurrentMapNavigationTest#yuexiDataPresent")
class YuexiBayNavigationTest {
    private static final int COLUMNS = 576;
    private static final int ROWS = 512;
    private static final double CELL_SIZE = 0.5;
    private static final double WORLD_HEIGHT = 256.0;
    private static final int WALKABLE_COUNT = 21368;

    @Test
    void 正式月汐湾全部栅格与客户端位序一致且全图单连通并阻挡水边越界() throws Exception {
        Path root = CurrentMapNavigationTest.navigationRoot();
        Path source = root.resolve(CurrentMapNavigation.YUEXI_FOLDER);
        CurrentMapNavigation grid = CurrentMapNavigation.loadYuexi(root);
        byte[] mask = Base64.getDecoder().decode(
                new String(Files.readAllBytes(source.resolve("walkmask.txt")), java.nio.charset.StandardCharsets.US_ASCII).trim());
        int count = 0;
        for (int row = 0; row < ROWS; row++) {
            for (int col = 0; col < COLUMNS; col++) {
                int at = row * COLUMNS + col;
                boolean expected = (mask[at / 8] & (0x80 >>> (at % 8))) != 0;
                Vec3 center = new Vec3(WORLD_HEIGHT - (row + 0.5) * CELL_SIZE, (col + 0.5) * CELL_SIZE, 0);
                assertThat(grid.isWalkable(center)).as("row=%s col=%s", row, col).isEqualTo(expected);
                if (expected) {
                    assertThat(grid.sameConnectedDomain(grid.spawn(), center)).as("row=%s col=%s", row, col).isTrue();
                    count++;
                }
            }
        }
        assertThat(count).isEqualTo(WALKABLE_COUNT);
        assertThat(grid.spawn()).isEqualTo(new Vec3(152.0, 67.0, 0.0));
        assertThat(grid.isWalkable(new Vec3(10.0, 10.0, 0))).isFalse();
        SceneNavigation.Move move = grid.trace(new Vec3(205.75, 66.75, 0), new Vec3(205.75, 71.0, 0));
        assertThat(move.blocked()).isTrue();
        assertThat(grid.isWalkable(move.position())).isTrue();
    }

    @Test
    void 版本化合同缺失和遮罩篡改都拒绝装配(@TempDir Path root) throws Exception {
        assertThatThrownBy(() -> CurrentMapNavigation.loadYuexi(root)).isInstanceOf(RuntimeException.class);
        Path original = CurrentMapNavigationTest.navigationRoot().resolve(CurrentMapNavigation.YUEXI_FOLDER);
        Path folder = Files.createDirectories(root.resolve(CurrentMapNavigation.YUEXI_FOLDER));
        Files.copy(original.resolve("source.json"), folder.resolve("source.json"));
        byte[] text = Files.readAllBytes(original.resolve("walkmask.txt"));
        text[0] = text[0] == 'A' ? (byte) 'B' : (byte) 'A';
        Files.write(folder.resolve("walkmask.txt"), text);
        assertThatThrownBy(() -> CurrentMapNavigation.loadYuexi(root))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SHA256");
        Files.copy(original.resolve("walkmask.txt"), folder.resolve("walkmask.txt"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Path source = folder.resolve("source.json");
        Files.writeString(source, Files.readString(source).replace(
                "\"walkableCellCount\": " + WALKABLE_COUNT, "\"walkableCellCount\": " + (WALKABLE_COUNT + 1)));
        assertThatThrownBy(() -> CurrentMapNavigation.loadYuexi(root))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("可走格计数");
    }
}
