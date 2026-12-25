package com.game.scene.world;

import static com.game.scene.world.SceneMessageIds.push;
import static com.game.scene.world.SceneMessageIds.reply;
import static com.game.scene.world.SceneMessageIds.tip;

import com.game.api.proto.ClientForward;
import com.game.common.RunMode;
import com.game.common.killswitch.KillSwitch;
import com.game.contract.MessageIdRegistry;
import com.game.contract.MessageMethod;
import com.game.proto.EnterSceneC2SRequest;
import com.game.proto.EnterSceneC2SResponse;
import com.game.proto.Empty;
import com.game.proto.ListSkillsResponse;
import com.game.proto.MessageContent;
import com.game.proto.MoveStartC2S;
import com.game.proto.MoveStopC2S;
import com.game.proto.MoveSyncC2S;
import com.game.proto.PlayerSkillComp;
import com.game.proto.PlayerSkillListComp;
import com.game.proto.SceneInfoComp;
import com.game.proto.SceneInfoRequest;
import com.game.proto.TravelToZoneRequest;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.metrics.SceneMetrics.BattleGate;
import com.game.scene.metrics.SceneMetrics.FrozenRejection;
import com.game.scene.metrics.SceneMetrics.MoveResult;
import com.game.table.CommonErrorTip;
import com.game.table.SceneErrorTip;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 进场后的客户端消息（gate 经节点链路转来的 {@code ClientForward}）：校验后按消息号分发给注册的处理器。只在场景逻辑线程上调用。
 *
 * <p>规则按契约文档 §4：
 * <ul>
 *   <li>派发前丢弃（不调处理器）：会话不在本节点或还在加载、player_id 与会话不符、消息号未知或不是 scene 的客户端服务、
 *       请求体解析失败、字段超规模或有符号整数为负（{@link RequestFieldCheck}，基线 ProtoFieldChecker）。
 *       其中「请求-响应」类客户端请求——请求号非 0、方法属于客户端协议服务、应答类型不是 {@code Empty}——恰好回一个
 *       带请求号的信封 {@code MessageContent{message_id = 请求号, id = 请求 id, error_message{1003}}}（{@code replyNotDispatched}），
 *       客户端当场按请求号对上失败（确定没执行，重试安全），不用等满自己的 15 s 请求超时；其余（请求号为 0 无从关联、
 *       应答 Empty 的单向消息、未知号与非客户端协议的号）仍静默丢弃。2026-10-19 起与 C++ 版同批（mmorpg
 *       {@code docs/design/client-rpc-callback.md} §7 R1：C++ 版由 gate 在 scene 早退时补回同形信封）；</li>
 *   <li>GM 类指令（方法名 {@code Gm*} / {@code Debug*} / {@code Test*}）在运行模式不是 dev / test 时回应答内
 *       {@code error_message{1006}}，不调处理器——gate 是第一道锁，这里防绕开 gate 直连链路端口（基线 SCENE_RUN_MODE）；</li>
 *   <li>应答类型是 {@code Empty} 的方法（所有 Notify*、SceneInfoC2S、移动三条上行）不回包；没有处理器的这类方法静默忽略；</li>
 *   <li>通过会话与消息号校验的每条消息都刷新该玩家的活跃帧（挂机判定，见 {@link SceneWorld#touch}）；</li>
 *   <li>应答的 {@code message_id} 同请求、{@code id} 回显请求号；应答里的 {@code error_message} 总是带上（成功时 id=0）；</li>
 *   <li>没有处理器的方法回 {@code kFeatureUnavailable}(1006)，不断连、不抛异常。136 TeleportRequest 也在其中
 *       （基线是空桩，回 id=0 的空 tip；Java 如实说「不支持」，PARITY 登记为有意差异）；</li>
 *   <li>有应答的方法，处理器返回时必须已经回过（{@link PlayerCall#reply}）或已转成延迟应答（{@link PlayerCall#defer}，批次 5.4）；
 *       两样都没做（或中途抛了异常）由这里补回 1006，不让客户端卡住。已延迟的不补（目前只有 226：在队检查读回来才回，
 *       由 {@link SceneWorld} 保证在在队检查上限 + 1 s 内必到、至多一个）——除非处理器在延迟之后抛了异常且还没人回，
 *       这时经同一个 {@link DeferredReply} 补 1006；</li>
 *   <li><b>冻结闸</b>（跨节点换图的交出事务在途，{@link ScenePlayer#frozen()}；scene-handoff-spec §5.9，D7）：排在 GM 闸与
 *       「有没有处理器」之后、调处理器之前，按注册时声明的 {@link FreezePolicy} 处理——DROP 静默丢（移动）、REJECT 回应答内
 *       {@code error_message{1005}}（缺省，没声明的方法都是它），其余照常进处理器（GATED 由服务闸回基线码）。
 *       基线没有中心闸、各系统自己查冻结；Java 收拢到这里、缺省拒绝，漏掉的闸由交出时的快照比对兜底检测。
 *       选目标中（RESOLVING）不冻结，不经这道闸。</li>
 *   <li><b>热关停</b>（{@link KillSwitch}，architecture.md §4.15）：排在冻结闸与战斗闸之后，按本节点的类型与实例判，
 *       命中回应答内 {@code error_message{1003}}，应答是 {@code Empty} 的不回；</li>
 *   <li><b>先读再派发</b>（{@link ReadFirst}）：结果取决于权威数据的方法，过完上面的闸先去读，读有了结果再从查会话起把闸重过一遍；</li>
 * </ul>
 * 处理器按功能注册（{@link SceneFeature}）；本类自己注册场景核心的移动、技能列表（77）、换场景、场景信息、跨 zone 传送（226）
 * （放技能 84 在 {@code SkillFeature}）。
 */
public final class ClientRequestHandler {

    private static final Logger log = LoggerFactory.getLogger(ClientRequestHandler.class);

    private static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    /** 派发前丢弃的请求-响应类请求回的码（与 C++ gate 在 scene 早退时补回的码、Java gate 转发失败回的码同一个）。 */
    private static final int SERVICE_UNAVAILABLE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    /** 冻结中被 {@link FreezePolicy#REJECT} 拒的方法回的码（基线各写入口冻结时回的 kInvalidParameter）。 */
    private static final int FROZEN_REJECTED = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    private static final int ENTER_PARAM_ERROR = SceneErrorTip.scene_error.kEnterSceneParamError_VALUE;
    private static final int ENTER_IN_CURRENT_SCENE = SceneErrorTip.scene_error.kEnterSceneYouInCurrentScene_VALUE;
    private static final int ENTER_FAILED = SceneErrorTip.scene_error.kEnterSceneFailed_VALUE;
    private static final int ENTER_CHANGING_SCENE = SceneErrorTip.scene_error.kEnterSceneChangingScene_VALUE;

    /**
     * @param rpcPath   热关停规则匹配用的方法全路径 {@code /proto 包.服务名/方法名}
     * @param readFirst 派发之前的现读；null = 不用读
     */
    private record Registered(Class<? extends Message> requestType, String rpcPath, FreezePolicy freeze, BattlePolicy battle,
                              ReadFirst<Message> readFirst, PlayerRequestHandler<Message> handler) {
    }

    private final SceneWorld world;
    private final MessageIdRegistry registry;
    private final SceneMessageIds ids;
    private final RunMode runMode;
    private final SceneMetrics metrics;
    private final Map<Integer, Registered> handlers = new HashMap<>();
    /** 是否启用场景 lane 交接期白名单请求回 retry_later（生产 SceneNode 开启；旧冻结单测默认关闭保持 1005 语义）。 */
    private volatile boolean handoffRetryLaterEnabled;

    public ClientRequestHandler withHandoffRetryLater(boolean enabled) {
        this.handoffRetryLaterEnabled = enabled;
        return this;
    }

    /** 只有场景核心功能、生产运行模式（测试用）。 */
    public ClientRequestHandler(SceneWorld world, MessageIdRegistry registry, SceneMessageIds ids) {
        this(world, registry, ids, RunMode.PROD, List.of());
    }

    /**
     * @param runMode  运行模式：只决定 GM 类指令放不放行
     * @param features 玩法功能（各自注册自己的方法；同一方法注册两次启动即失败）
     */
    public ClientRequestHandler(SceneWorld world, MessageIdRegistry registry, SceneMessageIds ids,
                                RunMode runMode, List<SceneFeature> features) {
        this.world = world;
        this.registry = registry;
        this.ids = ids;
        this.runMode = runMode;
        this.metrics = world.metrics();
        registerCore();
        SceneFeature.Registrar registrar = new SceneFeature.Registrar() {
            @Override
            public <Q extends Message> void on(String service, String method, Class<Q> requestType, FreezePolicy freeze,
                                               BattlePolicy battle, ReadFirst<Q> readFirst, PlayerRequestHandler<Q> handler) {
                if (freeze == FreezePolicy.DROP) {
                    // DROP 在分发处按「移动」计数，只给场景核心的移动上行；玩法功能要么拒（REJECT）要么经服务闸（GATED）
                    throw new IllegalStateException(service + "." + method + " 声明了 DROP：冻结中静默丢只给移动上行");
                }
                if (battle == BattlePolicy.DROP || battle == BattlePolicy.STOP_ONLY) {
                    throw new IllegalStateException(service + "." + method + " 声明了战斗策略 " + battle + "：只给场景核心的移动上行");
                }
                register(registry.requireId(service, method), requestType, freeze, battle, readFirst, handler);
            }
        };
        for (SceneFeature feature : features) {
            feature.register(registrar);
        }
        // 未挂载 ClassSkillFeature 的纯核心单测保留兜底 ListSkills 注册；挂载后走带 AttributeService 的完整快照
        if (!handlers.containsKey(ids.listSkills())) {
            register(ids.listSkills(), com.game.proto.ListSkillsRequest.class, FreezePolicy.READ_ONLY, BattlePolicy.ALLOW,
                    (call, req) -> call.reply(com.game.scene.skill.ClassSkillService.book(
                            call.player(), req.getPetId(), world.activeSeasonId(), world.isCraftUnlockGateEnabled())));
        }
    }

    private void registerCore() {
        // 移动上行冻结中静默丢（基线 player_movement_handler 同样静默丢冻结实体的上报）：冻结前已 stopMotion，位置停在快照上
        register(ids.moveSync(), MoveSyncC2S.class, FreezePolicy.DROP, BattlePolicy.DROP,
                (call, req) -> world.applyMove(call.player(), MoveInput.of(req)));
        register(ids.moveStart(), MoveStartC2S.class, FreezePolicy.DROP, BattlePolicy.DROP,
                (call, req) -> world.applyMove(call.player(), MoveInput.of(req)));
        register(ids.moveStop(), MoveStopC2S.class, FreezePolicy.DROP, BattlePolicy.STOP_ONLY,
                (call, req) -> world.applyMove(call.player(), MoveInput.of(req)));
        // 63 自己判在途（选目标中 / 冻结中都回 3014），冻结闸对它放行
        // 63 自己判战斗在途（3023，先于换图在途 3014，scene-battle-spec §7.13）
        register(ids.enterScene(), EnterSceneC2SRequest.class, FreezePolicy.ALLOW, BattlePolicy.GATED, this::enterScene);
        // 应答是 Empty 不回包，改推 31（基线 player_scene_handler.cpp SceneInfoC2S）。
        register(ids.sceneInfoC2S(), SceneInfoRequest.class, FreezePolicy.READ_ONLY, BattlePolicy.ALLOW,
                (call, req) -> world.requestSceneInfo(call.player(), req.getWithChannelDirectory(),
                        req.getWithWorldMapOverview()));
        // 253 落地恢复按域版本摘要：应答 Empty 不回包，改推 254 NotifySyncDigest（所有失败推 UNAVAILABLE）。
        register(ids.getSyncDigest(), com.game.proto.GetSyncDigestRequest.class, FreezePolicy.READ_ONLY, BattlePolicy.ALLOW,
                (call, req) -> world.requestSyncDigest(call.player()));
        // 226 跨 zone 传送（批次 5.4，zone-travel-spec §5.5）：自己判战斗在途（3025）与换图在途（冻结中 / 传送在途 13000，63 在途 3014），
        // 冻结闸与战斗闸都放行；应答可能是延迟应答（在队检查读回来才回）
        register(ids.travelToZone(), TravelToZoneRequest.class, FreezePolicy.ALLOW, BattlePolicy.GATED,
                (call, req) -> world.requestTravel(call, req.getTargetZoneId(), req.getSceneConfigId()));
        // 组队跟随声明（TeamFollowC2S，单向无应答；冻结期拒改意图，战斗中允许挂/摘意图由队形统一处理）
        register(ids.teamFollow(), com.game.proto.TeamFollowC2S.class, FreezePolicy.REJECT, BattlePolicy.ALLOW,
                (call, req) -> world.handleTeamFollow(call.player(), req.getFollow()));
        // 589/590 局外人观战交流个人偏好：只读允许冻结/战斗中查询，写入拒交出冻结期、允许战斗中修改（下次进战斗生效）
        register(ids.getSpectateChatSetting(), com.game.proto.GetSpectateChatSettingRequest.class,
                FreezePolicy.READ_ONLY, BattlePolicy.ALLOW, this::getSpectateChatSetting);
        register(ids.setSpectateChatSetting(), com.game.proto.SetSpectateChatSettingRequest.class,
                FreezePolicy.REJECT, BattlePolicy.ALLOW, this::setSpectateChatSetting);
    }

    private void getSpectateChatSetting(PlayerCall call, com.game.proto.GetSpectateChatSettingRequest ignored) {
        int raw = call.player().spectateChatPref();
        var pref = com.game.proto.eSpectateChatPreference.forNumber(raw);
        if (pref == null) {
            pref = com.game.proto.eSpectateChatPreference.SPECTATE_CHAT_PREF_UNSPECIFIED;
        }
        boolean effectiveAllow = pref != com.game.proto.eSpectateChatPreference.SPECTATE_CHAT_PREF_FORBID;
        call.reply(com.game.proto.GetSpectateChatSettingResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setPreference(pref)
                .setEffectiveAllow(effectiveAllow)
                .build());
    }

    private void setSpectateChatSetting(PlayerCall call, com.game.proto.SetSpectateChatSettingRequest req) {
        int raw = req.getPreferenceValue();
        var pref = com.game.proto.eSpectateChatPreference.forNumber(raw);
        if (pref == null) {
            call.reply(com.game.proto.SetSpectateChatSettingResponse.newBuilder()
                    .setErrorMessage(tip(CommonErrorTip.common_error.kInvalidParameter_VALUE))
                    .build());
            return;
        }
        ScenePlayer player = call.player();
        player.setSpectateChatPref(pref.getNumber());
        world.requestSave(player);
        boolean effectiveAllow = pref != com.game.proto.eSpectateChatPreference.SPECTATE_CHAT_PREF_FORBID;
        call.reply(com.game.proto.SetSpectateChatSettingResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setPreference(pref)
                .setEffectiveAllow(effectiveAllow)
                .build());
    }

    private <Q extends Message> void register(int messageId, Class<Q> requestType, FreezePolicy freeze, BattlePolicy battle,
                                              PlayerRequestHandler<Q> handler) {
        register(messageId, requestType, freeze, battle, null, handler);
    }

    @SuppressWarnings("unchecked")
    private <Q extends Message> void register(int messageId, Class<Q> requestType, FreezePolicy freeze, BattlePolicy battle,
                                              ReadFirst<Q> readFirst, PlayerRequestHandler<Q> handler) {
        MessageMethod method = registry.byId(messageId)
                .orElseThrow(() -> new IllegalStateException("契约里没有消息号 " + messageId));
        if (!method.playerService() || !method.clientService()) {
            throw new IllegalStateException(method.key() + " 不是 scene 的客户端玩家服务，不能在 scene 注册");
        }
        if (!requestType.isInstance(method.requestPrototype())) {
            throw new IllegalStateException(method.key() + " 的请求类型是 " + method.requestPrototype().getClass().getName()
                    + "，注册的是 " + requestType.getName());
        }
        if (freeze == null) {
            throw new IllegalStateException(method.key() + " 没有冻结策略");
        }
        if (freeze == FreezePolicy.DROP && !(method.responsePrototype() instanceof Empty)) {
            // 静默丢一个带应答的请求会让客户端一直等
            throw new IllegalStateException(method.key() + " 有应答，冻结策略不能是 DROP");
        }
        if (battle == null) {
            throw new IllegalStateException(method.key() + " 没有战斗策略");
        }
        if ((battle == BattlePolicy.DROP || battle == BattlePolicy.STOP_ONLY) && !(method.responsePrototype() instanceof Empty)) {
            throw new IllegalStateException(method.key() + " 有应答，战斗策略不能是 " + battle);
        }
        String rpcPath = "/" + method.method().getService().getFullName() + "/" + method.methodName();
        if (handlers.putIfAbsent(messageId, new Registered(requestType, rpcPath, freeze, battle,
                (ReadFirst<Message>) (ReadFirst<?>) readFirst, (PlayerRequestHandler<Message>) handler)) != null) {
            throw new IllegalStateException(method.key() + " 注册了两次");
        }
    }

    /**
     * 某消息号注册时声明的冻结策略；没有处理器为 null（测试与排查用：核对 §5.9 的逐方法策略表）。
     */
    public FreezePolicy freezePolicy(int messageId) {
        Registered registered = handlers.get(messageId);
        return registered == null ? null : registered.freeze();
    }

    /** 某消息号注册时声明的战斗策略；没有处理器为 null（测试与排查用：核对 scene-battle-spec §7.13 的逐方法策略表）。 */
    public BattlePolicy battlePolicy(int messageId) {
        Registered registered = handlers.get(messageId);
        return registered == null ? null : registered.battle();
    }

    public void onClientForward(long linkId, ClientForward forward) {
        dispatch(linkId, forward, null);
    }

    /**
     * @param afterRead 声明了 {@link ReadFirst} 的方法走两遍：第一遍为 null，过完全部闸后改为去读；读有了结果再从头走一遍，
     *                  这时它是带着读到的内容去处理的处理器，不再读第二次
     */
    private void dispatch(long linkId, ClientForward forward, PlayerRequestHandler<Message> afterRead) {
        SessionKey key = new SessionKey(linkId, forward.getSessionId());
        Optional<MessageMethod> foundEarly = registry.byId(forward.getMessageId());
        // 旧场景消息闸（S13）：若 gate 标明该消息在换场景前收到且不在换节点白名单内，严禁在新场景执行（请求回 1003、单向丢弃）。
        if (forward.getReceivedOnPreviousRoute()
                && foundEarly.isPresent()
                && !SceneHandoffWhitelist.isWhitelisted(foundEarly.get())) {
            if (hasResponse(foundEarly.get())) {
                replyNotDispatched(key, forward);
            } else {
                log.debug("旧场景单向消息不在白名单内，静默丢弃 method={} session={}", foundEarly.get().key(), key);
            }
            return;
        }
        ScenePlayer player = world.playerBySession(key);
        if (player == null) {
            if (handoffRetryLaterEnabled
                    && foundEarly.isPresent()
                    && hasResponse(foundEarly.get())
                    && SceneHandoffWhitelist.isWhitelisted(foundEarly.get())) {
                world.sendRetryLater(key, forward.getPlayerId(), forward.getRequestId(), forward.getMessageId());
                return;
            }
            log.debug("会话不在本节点或仍在加载，丢弃 message_id={} session={}", forward.getMessageId(), key);
            replyNotDispatched(key, forward);
            return;
        }
        if (player.playerId() != forward.getPlayerId()) {
            log.warn("转发帧的 player_id 与会话上的玩家不符，丢弃 帧={} 会话上={} message_id={}",
                    forward.getPlayerId(), player.playerId(), forward.getMessageId());
            replyNotDispatched(key, forward);
            return;
        }
        Optional<MessageMethod> found = foundEarly;
        // 只有标了 OptionIsPlayerService 的客户端服务归 scene 处理（按服务语义，不看 proto 所在目录）
        if (found.isEmpty() || !found.get().playerService() || !found.get().clientService()) {
            log.warn("不是 scene 的客户端消息，丢弃 message_id={} player={}", forward.getMessageId(), player.playerId());
            replyNotDispatched(key, forward);
            return;
        }
        MessageMethod method = found.get();
        world.touch(player);
        Message request;
        try {
            request = method.requestPrototype().getParserForType().parseFrom(forward.getBody());
        } catch (InvalidProtocolBufferException e) {
            log.warn("请求体解析失败，丢弃 message_id={} player={}", forward.getMessageId(), player.playerId());
            replyNotDispatched(key, forward);
            return;
        }
        String violation = RequestFieldCheck.violation(request);
        if (violation != null) {
            log.warn("请求字段超规模或含负数，丢弃 {} player={}：{}", method.key(), player.playerId(), violation);
            replyNotDispatched(key, forward);
            return;
        }
        long requestId = forward.getRequestId();
        boolean hasResponse = hasResponse(method);

        if (method.gmCommand() && !runMode.allowsGmCommands()) {
            log.warn("运行模式不允许 GM 指令（绕过了 gate 的闸？），拒绝 {} player={}", method.key(), player.playerId());
            if (hasResponse) {
                replyUnavailable(player, method, requestId);
            }
            return;
        }
        Registered registered = handlers.get(method.messageId());
        if (registered == null) {
            if (hasResponse) {
                replyUnavailable(player, method, requestId);
            } else {
                log.debug("客户端发来无应答的方法，忽略 {} player={}", method.key(), player.playerId());
            }
            return;
        }
        if (player.frozen()) {
            if (handoffRetryLaterEnabled && hasResponse && SceneHandoffWhitelist.isWhitelisted(method)) {
                world.sendRetryLater(key, player.playerId(), requestId, method.messageId());
                return;
            }
            if (!admitWhileFrozen(player, method, registered.freeze(), requestId, hasResponse)) {
                return;
            }
        } else if (player.inBattle() && !admitInBattle(player, method, registered.battle(), requestId, hasResponse)) {
            // 两种冻结互斥（scene-battle-spec §7.13）：交出冻结按 FreezePolicy，否则战斗在途按 BattlePolicy
            return;
        }
        Optional<KillSwitch> killSwitch = KillSwitch.global();
        if (killSwitch.isPresent() && killSwitch.get().blocked(registered.rpcPath()).isPresent()) {
            // gate 只按 gate 自己的身份判过一遍，点名场景类型或本节点实例的规则在这里生效
            log.debug("client method blocked by kill switch method={} player={}", method.key(), player.playerId());
            killSwitch.get().recordBlocked(method.serviceName() + "." + method.methodName());
            if (hasResponse) {
                // 不经 replyError：运维主动关的不算服务端故障（rpc_inband_fault）
                world.sendTo(player, errorContent(method, requestId, SERVICE_UNAVAILABLE));
            }
            return;
        }
        PlayerCall call = new PlayerCall(world, player, method, requestId);
        boolean threw = false;
        try {
            if (afterRead == null && registered.readFirst() != null
                    && registered.readFirst().start(player, request, handler -> dispatch(linkId, forward, handler))) {
                return;
            }
            (afterRead != null ? afterRead : registered.handler()).handle(call, request);
        } catch (RuntimeException e) {
            // 处理器的编程错误：留 ERROR 待修；逻辑线程继续服务其他玩家，下面照常补应答
            threw = true;
            log.error("处理器抛出异常 {} player={}", method.key(), player.playerId(), e);
        }
        if (!hasResponse) {
            return;
        }
        if (call.deferred()) {
            // 应答已转成延迟应答（PlayerCall.defer，批次 5.4）：由拿着 DeferredReply 的人稍后回，这里不补 1006。
            // 唯一的例外：处理器在 defer() 之后又抛了异常——后续的异步步骤多半没发起，没人会再回这条请求；
            // 趁它还待回，经同一个 DeferredReply 补 1006（之后迟到的 reply 返回 false、不会有第二个应答）
            DeferredReply deferred = call.deferredReply();
            if (threw && deferred.pending()) {
                log.error("处理器在转成延迟应答之后抛了异常，补回 1006 {} player={}", method.key(), player.playerId());
                deferred.send(errorContent(method, requestId, FEATURE_UNAVAILABLE));
            }
            return;
        }
        if (!call.replied()) {
            // 处理器的编程错误（没回或中途抛了）：客户端在等应答，回 1006 不让它卡住
            log.error("处理器没有回应答，补回 1006 {} player={}", method.key(), player.playerId());
            replyUnavailable(player, method, requestId);
        }
    }

    /**
     * 冻结闸（§5.9）：冻结中的玩家发来已注册的方法，按声明的策略决定进不进处理器。返回 false = 已处理完（丢弃或已回拒绝），不调处理器。
     */
    private boolean admitWhileFrozen(ScenePlayer player, MessageMethod method, FreezePolicy freeze, long requestId,
                                     boolean hasResponse) {
        switch (freeze) {
            case ALLOW, READ_ONLY, GATED -> {
                return true;
            }
            case DROP -> {
                // 注册时保证 DROP 只给场景核心的移动上行（应答 Empty）：每条移动上行在 moves{result} 里恰好计一次
                metrics.move(MoveResult.FROZEN);
                metrics.frozenRejection(FrozenRejection.MOVE);
                log.debug("冻结中，丢弃移动上行 {} player={}", method.key(), player.playerId());
                return false;
            }
            case REJECT -> {
                metrics.frozenRejection(FrozenRejection.REQUEST);
                log.info("冻结中（跨节点换图交出在途），拒绝 {} player={}", method.key(),
                        Long.toUnsignedString(player.playerId()));
                if (hasResponse) {
                    replyError(player, method, requestId, FROZEN_REJECTED);
                }
                return false;
            }
        }
        throw new IllegalStateException("未知冻结策略 " + freeze);
    }

    /**
     * 战斗在途闸（scene-battle-spec §7.13，D11）：回合制战斗在途的玩家发来已注册的方法，按声明的战斗策略决定进不进处理器。
     * 返回 false = 已处理完（丢弃、只清速度或已回拒绝），不调处理器。
     */
    private boolean admitInBattle(ScenePlayer player, MessageMethod method, BattlePolicy battle, long requestId,
                                  boolean hasResponse) {
        switch (battle) {
            case ALLOW, GATED -> {
                return true;
            }
            case DROP -> {
                // 134 / 132静默丢（mmorpg 275f9c5c0 mvh.cpp MoveStart:171-174 / MoveSync:221-224战斗·冻结闸）：每条上行计一次。
                metrics.move(MoveResult.IN_BATTLE);
                metrics.battleGateReject(BattleGate.MOVE);
                log.debug("回合制战斗在途，丢弃移动上行 {} player={}", method.key(), player.playerId());
                return false;
            }
            case STOP_ONLY -> {
                // 131只清速度、不收位置（mmorpg 275f9c5c0 mvh.cpp MoveStop:195-202）；C++无条件发133，Java原本在动才当场发。
                metrics.move(MoveResult.IN_BATTLE);
                metrics.battleGateReject(BattleGate.MOVE);
                if (!player.velocity().isOrigin()) {
                    world.haltForBattle(player);
                }
                return false;
            }
            case REJECT -> {
                metrics.battleGateReject(BattleGate.DEFAULT);
                log.info("回合制战斗在途，拒绝 {} player={}", method.key(), Long.toUnsignedString(player.playerId()));
                if (hasResponse) {
                    replyError(player, method, requestId, FROZEN_REJECTED);
                }
                return false;
            }
        }
        throw new IllegalStateException("未知战斗策略 " + battle);
    }

    /**
     * 63：按基线顺序校验（契约文档 §4.3；player_scene_handler.cpp:37-171），先回应答（无错 = 已受理、不代表已到达），再换场景：
     * 战斗在途 3023（scene-battle-spec §7.13）→ 换图在途（选目标中 / 镜像取号中 / 冻结中）<b>3014</b> → 三个号全 0 回 3005
     * → 镜像分支（{@code mirror_config_id ≠ 0 且 scene_id = 0}，批次 5.3）→ scene_id 就是当前场景回 3008
     * → 去向（{@link SceneWorld#resolveSwitchTarget}，批次 5.1 scene-channels-spec §4.12）。
     * Java 场景节点都是同构的主世界节点（dungeon-mirror-spec D15）、没有「缺会话快照」，所以 3004 与第二个 3005 不会出现。
     * <ul>
     *   <li>镜像分支（dungeon-mirror-spec §6.7）：同步校验（当前场景不是主世界频道、M 不在 Mirror 表、当前频道在排空、停止接客、实例数上限）
     *       任一不满足回 3005、不发 79；否则先回 {@code {0}}，再进 RESOLVING 向 scene-manager 取实例号（{@link SceneWorld#beginMirrorCreate}），
     *       号回来后在本节点建镜像并换入：旁人 51 → 本人 79（镜像 info）/ 21 / 47，同图保留坐标。之后的失败以 23 推送：取号调用失败 {3028}、
     *       scene-manager 拒绝 / 玩家已不在源场景等 {3023}（D5、D6）；在途期间再发 63 回 3014（D4）；</li>
     *   <li>显式世界线：包含本节点目标在内统一请 manager 预检，拒绝以 23 推送：线不可用 3029、满员 3006、冷却中 3030、其余 3023；成功后才写共享冷却（5.6）。
     *       只带地图与按号进本地镜像 / 副本仍同步换场景；只带当前地图时在本节点同图频道里挑最空的（含自己、并列留原地，D17），
     *       挑回原频道 = 受理、不发 79；</li>
     *   <li>远端（批次 5.2，scene-handoff-spec §5.5）：先回 {@code {0}}，再经 scene-manager 选目标、冻结、交出、由 gate 改绑到目标节点
     *       （{@link SceneWorld#beginRemoteSwitch}）。之后的失败以 23 推送：选目标拒绝 / 交出没提交 {3023}、调用失败 {3028}（5.6 更新 D12）；
     *       交出提交之后的失败 23 {3023} 后断开（D5）。在途期间再发 63 回 3014（基线 IsSceneChangeBusy 同码）。</li>
     * </ul>
     * 63 自己处理在途判定，冻结闸（§5.9）对它放行。
     */
    private void enterScene(PlayerCall call, EnterSceneC2SRequest request) {
        ScenePlayer player = call.player();
        SceneInfoComp want = request.getSceneInfo();
        Scene current = player.scene();
        Scene target = null;
        boolean remote = false;
        boolean mirror = false;
        int tipId;
        if (player.inBattle()) {
            // 回合制战斗在途（备战或战斗中）→ 3023，先于换图在途的 3014（基线 psh.cpp:54-61；scene-battle-spec §7.13）
            tipId = ENTER_FAILED;
            metrics.battleGateReject(BattleGate.ENTER_SCENE);
        } else if (world.switchInFlight(player)) {
            tipId = ENTER_CHANGING_SCENE;
        } else if (want.getSceneConfigId() == 0 && want.getSceneId() == 0 && want.getMirrorConfigId() == 0) {
            tipId = ENTER_PARAM_ERROR;
        } else if (want.getMirrorConfigId() != 0 && want.getSceneId() == 0) {
            // 镜像分支（批次 5.3 §6.7；uint32 只能判 ≠ 0）：请求里的 scene_config_id / dungeon_config_id / creators 都忽略（同基线）
            tipId = world.checkMirrorRequest(player, want.getMirrorConfigId());
            mirror = tipId == 0;
        } else if (want.getSceneId() != 0 && want.getSceneId() == current.sceneId()) {
            tipId = ENTER_IN_CURRENT_SCENE;
        } else if (world.needsChannelPrecheck(want.getSceneId())) {
            // 显式世界选线即使目标就在本节点，也必须经过同一套满员 / 开关 / 地图 / 冷却预检。
            // 本机成功后的共享冷却写可能尚未完成；按玩家的短闸覆盖重连重建实体，不发第二次 manager 请求。
            tipId = world.channelCooldownPending(player.playerId()) ? ENTER_CHANGING_SCENE : 0;
            remote = tipId == 0;
        } else {
            switch (world.resolveSwitchTarget(current, want.getSceneId(), want.getSceneConfigId())) {
                case SwitchTarget.Reject reject -> tipId = reject.tip();
                case SwitchTarget.Local local -> {
                    if (want.getSceneConfigId() != 0 && local.scene().configId() != want.getSceneConfigId()) {
                        tipId = ENTER_PARAM_ERROR;
                    } else {
                        tipId = 0;
                        target = local.scene();
                    }
                }
                case SwitchTarget.Remote ignored -> {
                    tipId = 0;
                    remote = true;
                }
            }
        }
        call.reply(EnterSceneC2SResponse.newBuilder().setErrorMessage(tip(tipId)).build());
        if (target != null && target != current) {
            world.switchScene(player, target);
        } else if (remote) {
            world.beginRemoteSwitch(player, want.getSceneId(), want.getSceneConfigId(), want.getSceneId() != 0);
        } else if (mirror) {
            world.beginMirrorCreate(player, want.getMirrorConfigId());
        }
    }

    /**
     * 派发前丢弃的请求回执（mmorpg client-rpc-callback.md §7 R1，2026-10-19 两版同批）。只对「请求-响应」类客户端请求回，且恰好一个：
     * <ul>
     *   <li>请求号非 0：请求号为 0 的请求没法关联（旧 robot 的 {@code SendRequest} 发 0；回一个没有应答体的信封会被它的生成 handler
     *       解成全零应答、看起来像受理），维持不回；</li>
     *   <li>消息号在契约里、方法属于客户端协议服务：不认识的号无从判断应答类型，非客户端协议的号（如 96–117）客户端本就发不出来——
     *       gate 只转客户端协议的号，走到这里的是伪造帧或两端契约不一致，同 gate 对白名单外的号一样不回；</li>
     *   <li>应答类型不是 {@code Empty}：单向消息成功本就不回包，这里不能因为丢弃多出一个包。</li>
     * </ul>
     * 回执是信封错误 {@code MessageContent{message_id = 请求号, id = 请求 id, error_message{1003}}}、不带应答体，与 C++ gate 在 scene 早退时
     * 补回的、Java gate 转发失败回的（{@code SceneRequestLane}）同形。按转发帧自己的 (链路, 会话) 原路送回
     * （{@link SceneWorld#sendToSession}），不按 player_id 另找会话：只回给发出这条请求的那个 gate 会话，player_id 不符时也一样。
     * 丢弃点都在调处理器之前，处理器没有机会回包或转成延迟应答，所以不会与别的应答重复。
     */
    private void replyNotDispatched(SessionKey session, ClientForward forward) {
        long requestId = forward.getRequestId();
        if (requestId == 0) {
            return;
        }
        Optional<MessageMethod> found = registry.byId(forward.getMessageId());
        if (found.isEmpty() || !found.get().clientService() || !hasResponse(found.get())) {
            return;
        }
        world.sendToSession(session, MessageContent.newBuilder()
                .setMessageId(found.get().messageId())
                .setId(requestId)
                .setErrorMessage(tip(SERVICE_UNAVAILABLE))
                .build());
    }

    /** 方法有没有应答：应答类型是契约里的 {@code Empty} 的方法（Notify*、43、移动三条上行）不回包。 */
    private static boolean hasResponse(MessageMethod method) {
        return !(method.responsePrototype() instanceof Empty);
    }

    /** 不能处理的方法回 {@code kFeatureUnavailable}(1006)，形态见 {@link #replyError}。 */
    private void replyUnavailable(ScenePlayer player, MessageMethod method, long requestId) {
        log.debug("回 kFeatureUnavailable {} player={}", method.key(), player.playerId());
        replyError(player, method, requestId, FEATURE_UNAVAILABLE);
    }

    /**
     * 不进处理器、直接回一个拒绝码：应答里有 {@code TipInfoMessage error_message} 字段就写进去（与基线拒绝码的线上形态一致），
     * 否则放在信封的 {@code MessageContent.error_message}。
     */
    private void replyError(ScenePlayer player, MessageMethod method, long requestId, int tipId) {
        world.observeTip(method.serviceName(), method.methodName(), tipId);
        world.sendTo(player, errorContent(method, requestId, tipId));
    }

    /** {@link #replyError} 下发的那条应答信封。 */
    private static MessageContent errorContent(MessageMethod method, long requestId, int tipId) {
        Message prototype = method.responsePrototype();
        FieldDescriptor field = SceneMessageIds.tipField(prototype);
        if (field != null) {
            Message response = prototype.toBuilder().setField(field, tip(tipId)).build();
            return reply(method.messageId(), requestId, response);
        }
        return MessageContent.newBuilder()
                .setMessageId(method.messageId())
                .setId(requestId)
                .setErrorMessage(tip(tipId))
                .build();
    }
}
