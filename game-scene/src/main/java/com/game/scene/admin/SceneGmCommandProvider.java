package com.game.scene.admin;

import com.game.api.SceneGmCommandService;
import com.game.common.token.GmPlayerCommandAuth;
import com.game.common.token.GmRequestAuth;
import com.game.proto.TipInfoMessage;
import com.game.proto.scene_node.GmExecutePlayerCommandRequest;
import com.game.proto.scene_node.GmExecutePlayerCommandResponse;
import com.game.scene.attribute.AttributeFeature;
import com.game.scene.audit.AssetAudit;
import com.game.scene.currency.CurrencyService;
import com.game.scene.equip.EquipmentService;
import com.game.scene.pet.PetFeature;
import com.game.scene.pet.PetService;
import com.game.scene.player.Wallet;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.table.CommonErrorTip;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;
import org.apache.dubbo.rpc.RpcException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 后台对在线玩家的七项操作的接收端（同主仓 {@code SceneNodeGrpcImpl::GmExecutePlayerCommand}）。在 Dubbo 线程上验签，进逻辑线程后一步做完：
 * 只有 dev / test 运行模式才执行；人要在本节点上、连着、没在跨节点交出、没在战斗里，会话号与归属 epoch 还是后台查到的那一次；不满足一律回 1006。
 * 做的事与同名的客户端 GM 指令走同一批服务，只是没有客户端请求可回，宝宝列表与属性面板靠推送刷新。
 *
 * <p>与主仓的差异：登录代次这一栏放的是归属 epoch，每次登录、每次换节点都夺一个新的，比主仓只认登录更严；
 * 没有「同命令号回上次结果」的缓存：命令号就是签名里的 nonce，重复到达在验签那一步就被拒，后台也从不重发直接操作。
 */
public final class SceneGmCommandProvider implements SceneGmCommandService {

    private static final Logger log = LoggerFactory.getLogger(SceneGmCommandProvider.class);

    private final Supplier<SceneWorld> world;
    private final GmPlayerCommandAuth auth;
    private final boolean modeAllowsGm;
    private final Executor logic;
    private final SceneMaintenanceController.Gate maintenance;
    private final CurrencyService currency;
    private final EquipmentService equipment;
    private final PetFeature pets;
    private final AttributeFeature attributes;

    /** @param modeAllowsGm 运行模式放不放行 GM 指令（{@code RunMode#allowsGmCommands}） */
    public SceneGmCommandProvider(Supplier<SceneWorld> world, GmPlayerCommandAuth auth, boolean modeAllowsGm, Executor logic,
                                  SceneMaintenanceController.Gate maintenance, CurrencyService currency, EquipmentService equipment,
                                  PetFeature pets, AttributeFeature attributes) {
        this.world = Objects.requireNonNull(world, "world");
        this.auth = Objects.requireNonNull(auth, "auth");
        this.modeAllowsGm = modeAllowsGm;
        this.logic = Objects.requireNonNull(logic, "logic");
        this.maintenance = Objects.requireNonNull(maintenance, "maintenance");
        this.currency = Objects.requireNonNull(currency, "currency");
        this.equipment = Objects.requireNonNull(equipment, "equipment");
        this.pets = Objects.requireNonNull(pets, "pets");
        this.attributes = Objects.requireNonNull(attributes, "attributes");
    }

    @Override
    public CompletableFuture<GmExecutePlayerCommandResponse> execute(GmExecutePlayerCommandRequest command) {
        GmRequestAuth.Result verified = auth.verify(command);
        if (verified != GmRequestAuth.Result.OK) {
            log.warn("[GmPlayerCommand] authentication rejected reason={}", verified.logName());
            return CompletableFuture.failedFuture(new RpcException(RpcException.AUTHORIZATION_EXCEPTION, "player command is not authorized"));
        }
        CompletableFuture<GmExecutePlayerCommandResponse> result = new CompletableFuture<>();
        try {
            SceneMaintenanceController.Lease admitted = maintenance.admit(command.toByteArray());
            result.whenComplete((response, failure) -> admitted.complete(failure));
            logic.execute(() -> {
                try {
                    result.complete(run(command));
                } catch (RuntimeException failure) {
                    // 做到哪一步不清楚：后台按结局未知留单，不重发
                    result.completeExceptionally(failure);
                    throw failure;
                }
            });
        } catch (RejectedExecutionException stopped) {
            result.completeExceptionally(stopped);
        }
        return result;
    }

    private GmExecutePlayerCommandResponse run(GmExecutePlayerCommandRequest command) {
        GmExecutePlayerCommandResponse.Builder response = GmExecutePlayerCommandResponse.newBuilder().setCommandId(command.getCommandId());
        SceneWorld current = world.get();
        ScenePlayer player = modeAllowsGm && current != null ? current.playerById(command.getPlayerId()) : null;
        int tip = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
        if (player != null && isExpected(player, command)) {
            // 先留痕再动资产
            log.info("[GmPlayerCommand] executing command_id={} operator={} player_id={} command={} reason={}",
                    Long.toUnsignedString(command.getCommandId()), command.getOperator(), Long.toUnsignedString(command.getPlayerId()),
                    command.getCommandCase(), command.getReason().replaceAll("\\p{Cntrl}", " "));
            tip = apply(current, player, command, response);
        }
        log.info("[GmPlayerCommand] completed command_id={} operator={} player_id={} command={} tip={}",
                Long.toUnsignedString(command.getCommandId()), command.getOperator(), Long.toUnsignedString(command.getPlayerId()),
                command.getCommandCase(), tip);
        if (tip != 0) {
            response.setErrorMessage(TipInfoMessage.newBuilder().setId(tip));
        }
        return response.setExecuted(tip == 0).build();
    }

    private static boolean isExpected(ScenePlayer player, GmExecutePlayerCommandRequest command) {
        return player.scene() != null && !player.frozen() && !player.inBattle()
                && player.session() != null && player.session().sessionId() == command.getExpectedSessionId()
                && player.ownerEpoch() == command.getExpectedLoginGeneration();
    }

    private int apply(SceneWorld current, ScenePlayer player, GmExecutePlayerCommandRequest command,
                      GmExecutePlayerCommandResponse.Builder response) {
        return switch (command.getCommandCase()) {
            case ADD_CURRENCY -> balance(currency.add(player, command.getAddCurrency().getCurrencyType(), command.getAddCurrency().getAmount(),
                    AssetAudit.Reason.GM_GRANT), response);
            case DEDUCT_CURRENCY -> balance(currency.deduct(player, command.getDeductCurrency().getCurrencyType(),
                    command.getDeductCurrency().getAmount(), AssetAudit.Reason.GM_DEDUCT), response);
            case BLOCK_CURRENCY -> saved(current, player, currency.block(player, command.getBlockCurrency().getCurrencyType()));
            case UNBLOCK_CURRENCY -> saved(current, player, currency.unblock(player, command.getUnblockCurrency().getCurrencyType()));
            case GRANT_ITEM -> equipment.grant(player, command.getGrantItem().getConfigId(), command.getGrantItem().getCount()).tip();
            case GRANT_PET -> {
                PetService.Grant grant = pets.grantAndPush(current, player, command.getGrantPet().getPetTableId());
                response.setPetId(grant.petId());
                yield grant.tip();
            }
            case SET_LEVEL -> attributes.setLevel(current, player, command.getSetLevel().getLevel());
            case COMMAND_NOT_SET -> CommonErrorTip.common_error.kInvalidParameter_VALUE;
        };
    }

    private static int balance(Wallet.Change change, GmExecutePlayerCommandResponse.Builder response) {
        if (change.ok()) {
            response.setBalanceAfter(change.after());
        }
        return change.tipId();
    }

    private static int saved(SceneWorld current, ScenePlayer player, int tip) {
        if (tip == 0) {
            current.requestKeyProgressSave(player);
        }
        return tip;
    }
}
