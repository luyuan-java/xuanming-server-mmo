package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.scene.player.Wallet;
import org.junit.jupiter.api.Test;

/** GM 查实体的内容：运行态 + 存档里已有内容的块名；要值才附内容，太长截断。 */
class PlayerDescriptionTest extends MovementFixture {

    @Test
    void 只列块名_要值才附内容_不在本节点为null() {
        ScenePlayer player = enterNew(11, 1001);
        player.wallet().add(Wallet.GOLD, 777);

        String names = world.describePlayer(1001, false);
        assertThat(names).startsWith("player=1001 ").contains(" epoch=1 ", " map=1 ", " battle=none ", " switch=NONE ",
                " connection_lost=false ").containsPattern("stored=\\[[a-z_,]*\\bcurrency\\b");
        assertThat(names).doesNotContain("777").doesNotContain("\n");

        String values = world.describePlayer(1001, true);
        assertThat(values).startsWith(names).contains("\ncurrency {").contains("777");

        assertThat(world.describePlayer(1002, true)).isNull();
    }

    @Test
    void 一块太长就截断() {
        ScenePlayer player = enterNew(11, 1001);
        // 64 条、每条 19 位的局号：约 4.6 KiB
        for (int battle = 0; battle < 64; battle++) {
            player.battleLedger().record(Long.MAX_VALUE - battle, clock.epochMillis());
        }
        assertThat(world.describePlayer(1001, true).lines())
                .anySatisfy(line -> assertThat(line).startsWith("battle_ledger {").hasSize(PlayerDescription.MAX_VALUE_LENGTH));
    }
}
