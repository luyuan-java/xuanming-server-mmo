package com.game.scene.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.token.GmPlayerCommandAuth;
import com.game.proto.GmAddCurrencyRequest;
import com.game.proto.GmBlockCurrencyRequest;
import com.game.proto.GmDeductCurrencyRequest;
import com.game.proto.GmGrantItemRequest;
import com.game.proto.GmGrantPetRequest;
import com.game.proto.GmSetPlayerLevelRequest;
import com.game.proto.GmUnblockCurrencyRequest;
import com.game.proto.scene_node.GmExecutePlayerCommandRequest;
import com.game.proto.scene_node.GmExecutePlayerCommandResponse;
import com.game.scene.battle.BattleFixture;
import com.game.scene.player.Wallet;
import com.game.scene.testing.Contracts;
import com.game.scene.world.ScenePlayer;
import com.game.table.CommonErrorTip;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 后台的在线玩家命令在场景这一端：谁能执行、七项各做什么、做完推什么。签名本身的用例在 {@code GmPlayerCommandAuthTest}。 */
class SceneGmCommandProviderTest {

    private static final String SECRET = "s".repeat(32);
    private static final long PLAYER = 1001;
    private static final int SESSION = 11;
    private static final long OWNER_EPOCH = 1;
    private static final int UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    private static final int PANEL_CHANGED = Contracts.REGISTRY.requireId("SceneAttributeClientPlayer", "NotifyAttributePanelChanged");

    private final BattleFixture f = new BattleFixture();
    private final SceneGmCommandProvider provider = provider(true);
    private ScenePlayer player;
    private long commandIds;

    @BeforeEach
    void enter() {
        player = f.enter(SESSION, PLAYER);
    }

    private SceneGmCommandProvider provider(boolean modeAllowsGm) {
        return new SceneGmCommandProvider(() -> f.world,
                new GmPlayerCommandAuth(SECRET, BattleFixture.LOCAL_NODE, () -> f.clock.epochMillis() / 1000),
                modeAllowsGm, f.logic, new SceneMaintenanceController.Gate(), f.currency, f.equipment, f.petFeature, f.attributeFeature);
    }

    private GmExecutePlayerCommandRequest signed(Consumer<GmExecutePlayerCommandRequest.Builder> change) {
        GmExecutePlayerCommandRequest.Builder command = GmExecutePlayerCommandRequest.newBuilder().setCommandId(++commandIds)
                .setPlayerId(PLAYER).setOperator("alice").setReason("工单 9").setTargetNodeId(BattleFixture.LOCAL_NODE)
                .setExpectedSessionId(SESSION).setExpectedLoginGeneration(OWNER_EPOCH).setIssuedAtMs(f.clock.epochMillis())
                .setAddCurrency(GmAddCurrencyRequest.newBuilder().setCurrencyType(Wallet.GOLD).setAmount(100));
        change.accept(command);
        return GmPlayerCommandAuth.sign(command.build(), SECRET);
    }

    private GmExecutePlayerCommandResponse execute(Consumer<GmExecutePlayerCommandRequest.Builder> change) {
        CompletableFuture<GmExecutePlayerCommandResponse> reply = provider.execute(signed(change));
        f.drain();
        return BattleFixture.done(reply);
    }

    private static void assertRefused(GmExecutePlayerCommandResponse response) {
        assertThat(response.getExecuted()).isFalse();
        assertThat(response.getErrorMessage().getId()).isEqualTo(UNAVAILABLE);
    }

    @Test
    void 货币四项_回执带余额_封锁之后拿不到() {
        GmExecutePlayerCommandResponse added = execute(c -> { });
        assertThat(added.getExecuted()).isTrue();
        assertThat(added.hasErrorMessage()).isFalse();
        assertThat(added.getCommandId()).isEqualTo(1);
        assertThat(added.getBalanceAfter()).isEqualTo(100);

        assertThat(execute(c -> c.setDeductCurrency(GmDeductCurrencyRequest.newBuilder().setCurrencyType(Wallet.GOLD).setAmount(30)))
                .getBalanceAfter()).isEqualTo(70);
        assertThat(execute(c -> c.setBlockCurrency(GmBlockCurrencyRequest.newBuilder().setCurrencyType(Wallet.GOLD))).getExecuted()).isTrue();
        assertThat(execute(c -> { }).getExecuted()).as("封着就发不进去").isFalse();
        assertThat(execute(c -> c.setUnblockCurrency(GmUnblockCurrencyRequest.newBuilder().setCurrencyType(Wallet.GOLD))).getExecuted()).isTrue();
        assertThat(f.gold(player)).isEqualTo(70);
    }

    @Test
    void 发物品发宝宝设等级_客户端靠推送看到() {
        assertThat(execute(c -> c.setGrantItem(GmGrantItemRequest.newBuilder().setConfigId(1).setCount(1))).getExecuted()).isTrue();

        GmExecutePlayerCommandResponse pet = execute(c -> c.setGrantPet(GmGrantPetRequest.newBuilder().setPetTableId(6)));
        assertThat(pet.getExecuted()).isTrue();
        assertThat(pet.getPetId()).isNotZero();
        assertThat(f.pushes(player, f.petListChangedId)).hasSize(1);

        assertThat(execute(c -> c.setSetLevel(GmSetPlayerLevelRequest.newBuilder().setLevel(40))).getExecuted()).isTrue();
        assertThat(player.level()).isEqualTo(40);
        assertThat(f.pushes(player, PANEL_CHANGED)).hasSize(1);
        assertThat(f.pushes(player, f.petListChangedId)).as("主人升级，宝宝也重算").hasSize(2);
    }

    @Test
    void 不是后台查到的那一次_人不在_在战斗里_都不执行() {
        assertRefused(execute(c -> c.setExpectedSessionId(SESSION + 1)));
        assertRefused(execute(c -> c.setExpectedLoginGeneration(OWNER_EPOCH + 1)));
        assertRefused(execute(c -> c.setPlayerId(PLAYER + 1)));
        f.fighting(PLAYER, 7);
        assertRefused(execute(c -> { }));
        assertThat(f.gold(player)).isZero();
    }

    @Test
    void 正式环境不执行_签名不对的进不了逻辑线程() {
        CompletableFuture<GmExecutePlayerCommandResponse> inProd = provider(false).execute(signed(c -> { }));
        f.drain();
        assertRefused(BattleFixture.done(inProd));

        CompletableFuture<GmExecutePlayerCommandResponse> forged = provider.execute(
                signed(c -> { }).toBuilder().setPlayerId(PLAYER + 1).build());
        assertThat(forged).isCompletedExceptionally();
        assertThat(forged.exceptionNow()).isInstanceOfSatisfying(RpcException.class, refused -> assertThat(refused.isAuthorization()).isTrue());
        assertThat(f.logic.pending()).isZero();
        assertThat(f.gold(player)).isZero();
    }
}
