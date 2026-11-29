package com.game.guild.dispatch;

import com.game.guild.activity.GuildActivityService;
import com.game.proto.guild.GetGuildActivitiesRequest;
import com.game.proto.guild.LightGuildLanternRequest;
import com.game.proto.guild.ClaimGuildReunionRequest;
import com.game.proto.guild.StartGuildTrialRequest;
import com.game.proto.guild.RespondGuildTrialInviteRequest;

import com.game.api.proto.ClientCall;
import com.game.api.proto.ClientReply;
import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.contract.MessageIdRegistry;
import com.game.contract.MessageMethod;
import com.game.guild.jianghu.GuildJianghuGrudgeService;
import com.game.guild.metrics.GuildMetrics;
import com.game.guild.metrics.GuildMetrics.RequestResult;
import com.game.guild.rules.GuildTip;
import com.game.guild.rules.GuildTips;
import com.game.guild.service.GuildEconomyService;
import com.game.guild.service.GuildManageService;
import com.game.guild.service.GuildRankService;
import com.game.guild.service.GuildService;
import com.game.guild.war.GuildWarService;
import com.game.proto.Empty;
import com.game.proto.TipInfoMessage;
import com.game.proto.guild.ApplyJoinGuildRequest;
import com.game.proto.guild.BuyGuildShopGoodsRequest;
import com.game.proto.guild.CancelGuildApplicationRequest;
import com.game.proto.guild.ClaimGuildWarDividendRequest;
import com.game.proto.guild.ClaimGuildWarMilestoneRequest;
import com.game.proto.guild.CreateGuildRequest;
import com.game.proto.guild.DisbandGuildRequest;
import com.game.proto.guild.DonateToGuildRequest;
import com.game.proto.guild.EquipGuildEmblemRequest;
import com.game.proto.guild.GetGuildDonateOptionsRequest;
import com.game.proto.guild.GetGuildJianghuGrudgeWallRequest;
import com.game.proto.guild.GetGuildShopRequest;
import com.game.proto.guild.GetGuildWarBattleResultRequest;
import com.game.proto.guild.GetGuildWarOverviewRequest;
import com.game.proto.guild.InspectFieldWarTargetsRequest;
import com.game.proto.guild.IssueGuildWarFeudRequest;
import com.game.proto.guild.PostGuildWarBountyRequest;
import com.game.proto.guild.RegisterGuildWarGarrisonRequest;
import com.game.proto.guild.RespondGuildWarFeudRequest;
import com.game.proto.guild.SetGuildWarStanceRequest;
import com.game.proto.guild.StartGuildWarBattleRequest;
import com.game.proto.guild.TrackGuildWarBountyRequest;
import com.game.proto.guild.UnlockGuildEmblemRequest;
import com.game.proto.guild.UpgradeGuildRequest;
import com.game.proto.guild.GetGuildRankByGuildRequest;
import com.game.proto.guild.GetGuildRankRequest;
import com.game.proto.guild.GetGuildRequest;
import com.game.proto.guild.GetPlayerGuildRequest;
import com.game.proto.guild.KickGuildMemberRequest;
import com.game.proto.guild.LeaveGuildRequest;
import com.game.proto.guild.ListGuildApplicationsRequest;
import com.game.proto.guild.ListMyGuildApplicationsRequest;
import com.game.proto.guild.RenameGuildRequest;
import com.game.proto.guild.ReviewGuildApplicationRequest;
import com.game.proto.guild.SetAnnouncementRequest;
import com.game.proto.guild.SetGuildMemberRoleRequest;
import com.game.proto.guild.TransferGuildLeaderRequest;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.micrometer.core.instrument.Timer;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 按消息号把 {@link ClientCall} 派发给帮会服务（guild-spec §7.3；基线 guild_server.go 零分支委托 + 拦截器链 guild.go:454-498 +
 * 会话白名单 session.go）。
 *
 * <p>准入（顺序即代码顺序；基线 gRPC 的解码发生在拦截器之前，所以<b>解析先于身份检查</b>）：
 * <ol>
 *   <li>不认识的号 → 信封 1013（契约里没有）/ 1006（契约里有、不归 guild）；gate 只把 GuildService 的号路由过来，正常走不到；</li>
 *   <li>解析请求体（含 proto3 非法 UTF-8）：失败 → 信封 1003，计 bad_request；</li>
 *   <li>会话没有绑定玩家（{@code player_id == 0}）→ 信封 1003，打 ERROR（基线 Unauthenticated；<b>与 team 不同</b>，同 friend）；</li>
 *   <li>上行 8 UpdateGuildScore / 220 NotifyGuildChanged → 信封 1003，计 forbidden（基线会话白名单 PermissionDenied；220 的应答是 Empty，
 *       但 tip ≠ 0 时 gate 照样回信封）；</li>
 *   <li>生产装配的 5 个活动号与 5 个经济号均进入真实处理器；旧基础夹具未注入活动依赖时保留 in-band 1006 兼容路径；</li>
 *   <li>投递到 {@code guild-worker} 有界池。队列满、或排队已超预算 → <b>in-band 14021「guild service overloaded」</b>（已拍板，代替 D11 的信封：
 *       瞬时过载不该让客户端停用帮会模块）；处理器抛异常（依赖故障、配表缺行、双存储矛盾、存储内部错误）→ <b>信封 1003</b>、记 ERROR
 *       （基线 gRPC error → 路由服信封 1003；与 friend 的 in-band 1003 不同，客户端随之进隔离）。</li>
 * </ol>
 * 捐献 / 兑换是<b>异步处理器</b>：前置与预留事务在 guild-worker 上同步做完，之后返回 future（同步投递不占工作线程，Q5），future 完成时才回包、
 * 才计 {@code game.guild.requests} 的耗时；future 异常完成（只可能是实现 bug）按处理器异常回信封 1003。经济号不在派发层查归属区（economy_logic.go:8-11）。
 * 信封一律不带 parameters（同路由服 rejected，forwardlogic.go:225-232）；in-band tip 带基线英文原因串。
 *
 * <p>每个请求以 min(受理时刻 + 预算（缺省 3500 ms）, 调用方截止) 为截止时刻（含排队；调用方截止见 {@link #dispatch(ClientCall, Optional)}）；
 * Dubbo 线程只做解析、身份检查与投递，处理全在工作线程上执行
 * （AGENTS.md §3）。返回的 future 永不异常完成。启动时校验 28 个方法都在 {@code message_id.txt} 里、契约里的 GuildService 没有本类不认识的方法、
 * 21 个处理器的请求类型与契约一致、除 220 外每个应答都有 {@code error_message} 字段、220 的应答是 Empty；不符即启动失败。
 */
public final class GuildDispatcher {

    private static final Logger log = LoggerFactory.getLogger(GuildDispatcher.class);

    static final String ERROR_MESSAGE_FIELD = "error_message";

    @FunctionalInterface
    interface Handler<Q extends Message> {
        Message handle(SessionContext session, Q request, Deadline deadline);
    }

    /** 异步处理器：同步部分在工作线程上跑（可以抛异常 = 故障），返回的 future 完成时才回包。 */
    @FunctionalInterface
    interface AsyncHandler<Q extends Message> {
        CompletableFuture<? extends Message> handle(SessionContext session, Q request, Deadline deadline);
    }

    /** 一个号的契约与处置。{@code handler} 只在 {@link Kind#CLIENT} 上非空。 */
    private record Route(String method, Kind kind, Message requestPrototype, Message responsePrototype,
                         AsyncHandler<Message> handler) {

        /** in-band 应答体：只设置 error_message（每个帮会应答的字段 1）。 */
        ClientReply inBand(TipInfoMessage tip) {
            Message.Builder builder = responsePrototype.newBuilderForType();
            FieldDescriptor field = builder.getDescriptorForType().findFieldByName(ERROR_MESSAGE_FIELD);
            builder.setField(field, tip);
            return ClientReply.newBuilder().setBody(builder.build().toByteString()).build();
        }
    }

    private enum Kind {
        /** 4.4 的 16 个 C2S 与 4.5 的 5 个经济号：进工作线程池。 */
        CLIENT,
        /** 8 / 220：客户端不得上行，信封 1003。 */
        FORBIDDEN,
        /** 仅基础夹具的兼容装配：没有活动依赖时回 in-band 1006；生产注册真实处理器。 */
        PLACEHOLDER
    }

    private final MessageIdRegistry registry;
    private final Map<Integer, Route> routes;
    private final Executor executor;
    private final GuildMetrics metrics;
    private final long budgetMillis;
    private volatile com.game.common.player.PlayerSessionAuthority.ReadOnlyOwnerCheck ownerCheck;

    /** 帮会私有只读方法（公开帮会信息与排行榜不核）。 */
    private static final Set<String> PRIVATE_READ_METHODS = Set.of(
            GuildMethods.GET_PLAYER_GUILD,
            GuildMethods.LIST_MY_GUILD_APPLICATIONS,
            GuildMethods.LIST_GUILD_APPLICATIONS,
            GuildMethods.GET_GUILD_DONATE_OPTIONS,
            GuildMethods.GET_GUILD_SHOP
    );

    /** 挂载只读角色归属核对器：角色过户/删除后拒读调用者私有帮会信息，冻结期间仍允许读。 */
    public GuildDispatcher withReadOnlyOwnerCheck(
            com.game.common.player.PlayerSessionAuthority.ReadOnlyOwnerCheck ownerCheck) {
        this.ownerCheck = ownerCheck;
        return this;
    }

    /**
     * @param executor     {@code guild-worker} 工作池（测试可传同步执行器）
     * @param budgetMillis 整请求预算（{@code game.guild.request-budget}，已校验在 [500, 3500] ms 内）
     * @throws IllegalStateException 方法在 message_id.txt 里缺号、契约里多出不认识的方法、或类型与契约不符（同步产物与代码脱节）
     */
    public GuildDispatcher(MessageIdRegistry registry, GuildService guilds, GuildManageService manage,
                           GuildRankService ranks, GuildEconomyService economy, Executor executor, GuildMetrics metrics,
                           long budgetMillis) {
        this(registry,guilds,manage,ranks,economy,null,executor,metrics,budgetMillis);
    }

    public GuildDispatcher(MessageIdRegistry registry, GuildService guilds, GuildManageService manage,
                           GuildRankService ranks, GuildEconomyService economy, GuildActivityService activities,
                           Executor executor, GuildMetrics metrics, long budgetMillis) {
        this(registry, guilds, manage, ranks, economy, activities, null, executor, metrics, budgetMillis);
    }

    public GuildDispatcher(MessageIdRegistry registry, GuildService guilds, GuildManageService manage,
                           GuildRankService ranks, GuildEconomyService economy, GuildActivityService activities,
                           GuildWarService war, Executor executor, GuildMetrics metrics, long budgetMillis) {
        this(registry, guilds, manage, ranks, economy, activities, war, null, executor, metrics, budgetMillis);
    }

    public GuildDispatcher(MessageIdRegistry registry, GuildService guilds, GuildManageService manage,
                           GuildRankService ranks, GuildEconomyService economy, GuildActivityService activities,
                           GuildWarService war, GuildJianghuGrudgeService jianghuGrudge,
                           Executor executor, GuildMetrics metrics, long budgetMillis) {
        this.registry = registry;
        this.executor = executor;
        this.metrics = metrics;
        this.budgetMillis = budgetMillis;
        Map<Integer, Route> byId = new HashMap<>();
        client(byId, GuildMethods.CREATE_GUILD, CreateGuildRequest.class, (session, request, deadline) -> guilds.forActor(session).createGuild(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.GET_GUILD, GetGuildRequest.class, (session, request, deadline) -> guilds.forActor(session).getGuild(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.GET_PLAYER_GUILD, GetPlayerGuildRequest.class, (session, request, deadline) -> guilds.forActor(session).getPlayerGuild(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.LEAVE_GUILD, LeaveGuildRequest.class, (session, request, deadline) -> guilds.forActor(session).leaveGuild(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.DISBAND_GUILD, DisbandGuildRequest.class, (session, request, deadline) -> guilds.forActor(session).disbandGuild(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.SET_ANNOUNCEMENT, SetAnnouncementRequest.class, (session, request, deadline) -> guilds.forActor(session).setAnnouncement(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.RENAME_GUILD, RenameGuildRequest.class, (session, request, deadline) -> guilds.forActor(session).renameGuild(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.SET_GUILD_MEMBER_ROLE, SetGuildMemberRoleRequest.class, (session, request, deadline) -> manage.forActor(session).setGuildMemberRole(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.KICK_GUILD_MEMBER, KickGuildMemberRequest.class, (session, request, deadline) -> manage.forActor(session).kickGuildMember(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.TRANSFER_GUILD_LEADER, TransferGuildLeaderRequest.class, (session, request, deadline) -> manage.forActor(session).transferGuildLeader(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.APPLY_JOIN_GUILD, ApplyJoinGuildRequest.class, (session, request, deadline) -> manage.forActor(session).applyJoinGuild(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.CANCEL_GUILD_APPLICATION, CancelGuildApplicationRequest.class,
                (session, request, deadline) -> manage.forActor(session).cancelGuildApplication(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.LIST_MY_GUILD_APPLICATIONS, ListMyGuildApplicationsRequest.class,
                (session, request, deadline) -> manage.forActor(session).listMyGuildApplications(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.LIST_GUILD_APPLICATIONS, ListGuildApplicationsRequest.class,
                (session, request, deadline) -> manage.forActor(session).listGuildApplications(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.REVIEW_GUILD_APPLICATION, ReviewGuildApplicationRequest.class,
                (session, request, deadline) -> manage.forActor(session).reviewGuildApplication(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.GET_GUILD_RANK, GetGuildRankRequest.class, (session, request, deadline) -> ranks.getGuildRank(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.GET_GUILD_RANK_BY_GUILD, GetGuildRankByGuildRequest.class, (session, request, deadline) -> ranks.getGuildRankByGuild(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.GET_GUILD_DONATE_OPTIONS, GetGuildDonateOptionsRequest.class,
                (session, request, deadline) -> economy.forActor(session).getGuildDonateOptions(session.getPlayerId(), request, deadline));
        clientAsync(byId, GuildMethods.DONATE_TO_GUILD, DonateToGuildRequest.class, (session, request, deadline) -> economy.forActor(session).donateToGuild(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.UPGRADE_GUILD, UpgradeGuildRequest.class, (session, request, deadline) -> economy.forActor(session).upgradeGuild(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.GET_GUILD_SHOP, GetGuildShopRequest.class, (session, request, deadline) -> economy.forActor(session).getGuildShop(session.getPlayerId(), request, deadline));
        clientAsync(byId, GuildMethods.BUY_GUILD_SHOP_GOODS, BuyGuildShopGoodsRequest.class, (session, request, deadline) -> economy.forActor(session).buyGuildShopGoods(session.getPlayerId(), request, deadline));
        clientAsync(byId, GuildMethods.UNLOCK_GUILD_EMBLEM, UnlockGuildEmblemRequest.class, (session, request, deadline) -> economy.forActor(session).unlockGuildEmblem(session.getPlayerId(), request, deadline));
        client(byId, GuildMethods.EQUIP_GUILD_EMBLEM, EquipGuildEmblemRequest.class, (session, request, deadline) -> economy.forActor(session).equipGuildEmblem(session.getPlayerId(), request, deadline));
        for (String method : GuildMethods.FORBIDDEN) {
            other(byId, method, Kind.FORBIDDEN);
        }
        if (war == null) {
            for (String method : GuildMethods.GUILD_WAR_PLACEHOLDERS) {
                other(byId, method, Kind.PLACEHOLDER);
            }
        } else {
            client(byId, GuildMethods.GET_GUILD_WAR_OVERVIEW, GetGuildWarOverviewRequest.class, (s, r, d) -> war.getGuildWarOverview(s.getPlayerId(), r, d));
            client(byId, GuildMethods.SET_GUILD_WAR_STANCE, SetGuildWarStanceRequest.class, (s, r, d) -> war.setGuildWarStance(s.getPlayerId(), r, d));
            client(byId, GuildMethods.REGISTER_GUILD_WAR_GARRISON, RegisterGuildWarGarrisonRequest.class, (s, r, d) -> war.registerGuildWarGarrison(s.getPlayerId(), r, d));
            client(byId, GuildMethods.START_GUILD_WAR_BATTLE, StartGuildWarBattleRequest.class, (s, r, d) -> war.startGuildWarBattle(s.getPlayerId(), r, d));
            client(byId, GuildMethods.CLAIM_GUILD_WAR_MILESTONE, ClaimGuildWarMilestoneRequest.class, (s, r, d) -> war.claimGuildWarMilestone(s.getPlayerId(), r, d));
            client(byId, GuildMethods.CLAIM_GUILD_WAR_DIVIDEND, ClaimGuildWarDividendRequest.class, (s, r, d) -> war.claimGuildWarDividend(s.getPlayerId(), r, d));
            client(byId, GuildMethods.POST_GUILD_WAR_BOUNTY, PostGuildWarBountyRequest.class, (s, r, d) -> war.postGuildWarBounty(s.getPlayerId(), r, d));
            client(byId, GuildMethods.TRACK_GUILD_WAR_BOUNTY, TrackGuildWarBountyRequest.class, (s, r, d) -> war.trackGuildWarBounty(s.getPlayerId(), r, d));
            client(byId, GuildMethods.GET_GUILD_WAR_BATTLE_RESULT, GetGuildWarBattleResultRequest.class, (s, r, d) -> war.getGuildWarBattleResult(s.getPlayerId(), r, d));
            client(byId, GuildMethods.INSPECT_FIELD_WAR_TARGETS, InspectFieldWarTargetsRequest.class, (s, r, d) -> war.inspectFieldWarTargets(s.getPlayerId(), r, d));
            client(byId, GuildMethods.ISSUE_GUILD_WAR_FEUD, IssueGuildWarFeudRequest.class, (s, r, d) -> war.issueGuildWarFeud(s.getPlayerId(), r, d));
            client(byId, GuildMethods.RESPOND_GUILD_WAR_FEUD, RespondGuildWarFeudRequest.class, (s, r, d) -> war.respondGuildWarFeud(s.getPlayerId(), r, d));
        }
        if (jianghuGrudge == null) {
            for (String method : GuildMethods.JIANGHU_PLACEHOLDERS) {
                other(byId, method, Kind.PLACEHOLDER);
            }
        } else {
            client(byId, GuildMethods.GET_GUILD_JIANGHU_GRUDGE_WALL, GetGuildJianghuGrudgeWallRequest.class,
                    (s, r, d) -> jianghuGrudge.getWallForPlayer(s.getPlayerId(), d));
        }
        if(activities==null){
            // 旧切片构造器兼容；生产装配必须显式注入完整活动服务。
            for (String method : GuildMethods.PLACEHOLDERS) other(byId, method, Kind.PLACEHOLDER);
        }else{
            client(byId,GuildMethods.GET_GUILD_ACTIVITIES,GetGuildActivitiesRequest.class,(session, request, deadline) -> activities.forActor(session).list(session.getPlayerId(), request, deadline));
            client(byId,GuildMethods.LIGHT_GUILD_LANTERN,LightGuildLanternRequest.class,(session, request, deadline) -> activities.forActor(session).lantern(session.getPlayerId(), request, deadline));
            client(byId,GuildMethods.CLAIM_GUILD_REUNION,ClaimGuildReunionRequest.class,(session, request, deadline) -> activities.forActor(session).reunion(session.getPlayerId(), request, deadline));
            client(byId,GuildMethods.START_GUILD_TRIAL,StartGuildTrialRequest.class,(session, request, deadline) -> activities.forActor(session).start(session.getPlayerId(), request, deadline));
            client(byId,GuildMethods.RESPOND_GUILD_TRIAL_INVITE,RespondGuildTrialInviteRequest.class,(session, request, deadline) -> activities.forActor(session).respond(session.getPlayerId(), request, deadline));
        }
        Set<String> handled = new HashSet<>();
        byId.values().forEach(r -> handled.add(r.method()));
        if (!handled.containsAll(GuildMethods.CLIENT_REQUESTS) || !handled.containsAll(GuildMethods.ECONOMY_REQUESTS)
                || byId.size() != GuildMethods.all().size()) {
            throw new IllegalStateException("帮会方法没有全部登记: " + GuildMethods.all() + " 已登记 " + handled);
        }
        Set<String> unknown = new TreeSet<>();
        for (MessageMethod m : registry.all()) {
            if (GuildMethods.SERVICE.equals(m.serviceName()) && !handled.contains(m.methodName())) {
                unknown.add(m.methodName());
            }
        }
        if (!unknown.isEmpty()) {
            throw new IllegalStateException("契约里的 " + GuildMethods.SERVICE + " 有派发器不认识的方法（先在 GuildMethods 登记处置）: "
                    + unknown);
        }
        this.routes = Collections.unmodifiableMap(byId);
    }

    private <Q extends Message> void client(Map<Integer, Route> byId, String method, Class<Q> requestType, Handler<Q> handler) {
        clientAsync(byId, method, requestType,
                (me, request, deadline) -> CompletableFuture.completedFuture(handler.handle(me, request, deadline)));
    }

    private <Q extends Message> void clientAsync(Map<Integer, Route> byId, String method, Class<Q> requestType,
                                                 AsyncHandler<Q> handler) {
        MessageMethod contract = contractOf(method);
        if (contract.requestPrototype().getClass() != requestType) {
            throw new IllegalStateException("处理器类型与契约不符: " + contract.key() + " 契约="
                    + contract.requestPrototype().getClass().getName() + " 处理器=" + requestType.getName());
        }
        requireErrorMessage(contract);
        AsyncHandler<Message> erased = (me, request, deadline) -> handler.handle(me, requestType.cast(request), deadline);
        byId.put(contract.messageId(), new Route(method, Kind.CLIENT, contract.requestPrototype(),
                contract.responsePrototype(), erased));
    }

    private void other(Map<Integer, Route> byId, String method, Kind kind) {
        MessageMethod contract = contractOf(method);
        if (GuildMethods.NOTIFY_GUILD_CHANGED.equals(method) || GuildMethods.NOTIFY_GUILD_WAR_ALERT.equals(method)) {
            if (contract.responsePrototype().getClass() != Empty.class) {
                throw new IllegalStateException("推送占位的应答类型不是 Empty: " + contract.key());
            }
        } else {
            requireErrorMessage(contract);
        }
        byId.put(contract.messageId(), new Route(method, kind, contract.requestPrototype(), contract.responsePrototype(),
                null));
    }

    private MessageMethod contractOf(String method) {
        int id = registry.requireId(GuildMethods.SERVICE, method);
        return registry.byId(id).orElseThrow(() -> new IllegalStateException("契约里找不到 " + GuildMethods.SERVICE + method));
    }

    private static void requireErrorMessage(MessageMethod contract) {
        if (contract.responsePrototype().getDescriptorForType().findFieldByName(ERROR_MESSAGE_FIELD) == null) {
            throw new IllegalStateException("应答类型没有 error_message 字段: " + contract.key());
        }
    }

    /** 已登记的 28 个消息号（测试与启动日志用）。 */
    public Set<Integer> routedMessageIds() {
        return routes.keySet();
    }

    /** 某一组的消息号（启动日志用）。 */
    public Set<Integer> messageIdsOf(List<String> methods) {
        Set<Integer> ids = new TreeSet<>();
        routes.forEach((id, r) -> {
            if (methods.contains(r.method())) {
                ids.add(id);
            }
        });
        return ids;
    }

    /** 没有调用方截止的派发（单测、进程内直调）：截止只看本地预算。 */
    public CompletableFuture<ClientReply> dispatch(ClientCall call) {
        return dispatch(call, Optional.empty());
    }

    /**
     * @param caller 调用方（gate）的截止：{@code ClientMessageService#handle} 入口在 Dubbo 线程上用 {@code CallerDeadline.fromRpcContext()} 读出，
     *               gate 过了它就放行同一会话的下一条请求（mmorpg client-request-ordering.md §6.1）；为空时只看本地预算
     */
    public CompletableFuture<ClientReply> dispatch(ClientCall call, Optional<Deadline> caller) {
        Timer.Sample sample = metrics.startTimer();
        Route route = routes.get(call.getMessageId());
        if (route == null) {
            metrics.requestCompleted(sample, GuildMetrics.UNROUTED, RequestResult.UNSUPPORTED);
            return CompletableFuture.completedFuture(unsupported(call));
        }
        Message request = parse(route, call);
        if (request == null) {
            metrics.requestCompleted(sample, route.method(), RequestResult.BAD_REQUEST);
            return CompletableFuture.completedFuture(envelope(GuildTips.SERVICE_UNAVAILABLE));
        }
        long me = call.hasSession() ? call.getSession().getPlayerId() : 0;
        if (me == 0) {
            log.error("[guild] 会话没有绑定玩家（未进游戏）method={} {}", route.method(), describe(call.getSession()));
            metrics.requestCompleted(sample, route.method(), RequestResult.UNAUTHENTICATED);
            return CompletableFuture.completedFuture(envelope(GuildTips.SERVICE_UNAVAILABLE));
        }
        switch (route.kind()) {
            case FORBIDDEN -> {
                log.warn("[guild] 客户端上行了不开放给客户端的方法 {}（message_id={}）{}", route.method(), call.getMessageId(),
                        describe(call.getSession()));
                metrics.requestCompleted(sample, route.method(), RequestResult.FORBIDDEN);
                return CompletableFuture.completedFuture(envelope(GuildTips.SERVICE_UNAVAILABLE));
            }
            case PLACEHOLDER -> {
                metrics.requestCompleted(sample, route.method(), RequestResult.UNSUPPORTED);
                return CompletableFuture.completedFuture(route.inBand(GuildTip.FEATURE_UNAVAILABLE.proto()));
            }
            case CLIENT -> {
                // 往下走
            }
        }
        Deadline deadline = Deadline.within(budgetMillis, caller);
        CompletableFuture<ClientReply> reply = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try {
                    handle(route, me, request, deadline, sample, call.getSession(), reply);
                } catch (Throwable t) { // handle 已兜住 RuntimeException；这里只防 Error 让 future 永不完成
                    reply.complete(envelope(GuildTips.SERVICE_UNAVAILABLE));
                    throw t;
                }
            });
        } catch (RejectedExecutionException e) {
            log.warn("[guild] 工作队列已满，拒绝请求 method={} {}", route.method(), describe(call.getSession()));
            metrics.requestCompleted(sample, route.method(), RequestResult.OVERLOADED);
            reply.complete(route.inBand(GuildTip.OVERLOADED.proto()));
        }
        return reply;
    }

    /** 工作线程上：跑处理器的同步部分；应答 future 完成时（同步处理器立即）写回包与指标。{@code reply} 一定会被完成。 */
    private void handle(Route route, long me, Message request, Deadline deadline, Timer.Sample sample,
                        SessionContext session, CompletableFuture<ClientReply> reply) {
        if (deadline.expired()) {
            log.warn("[guild] 请求在工作队列里等过了预算 method={} {}", route.method(), describe(session));
            metrics.requestCompleted(sample, route.method(), RequestResult.OVERLOADED);
            reply.complete(route.inBand(GuildTip.OVERLOADED.proto()));
            return;
        }
        var check = this.ownerCheck;
        if (check != null && PRIVATE_READ_METHODS.contains(route.method())) {
            try {
                if (session == null || !check.isCurrentOwner(me, session.getAccount(), session.getOwnerRevision())) {
                    log.warn("[guild] 私有只读接口角色归属已失效 method={} {}", route.method(), describe(session));
                    metrics.requestCompleted(sample, route.method(), RequestResult.UNAUTHENTICATED);
                    reply.complete(envelope(GuildTips.SERVICE_UNAVAILABLE));
                    return;
                }
            } catch (java.sql.SQLException e) {
                log.error("[guild] 私有只读接口归属查询失败 method={} {}", route.method(), describe(session), e);
                metrics.requestCompleted(sample, route.method(), RequestResult.INTERNAL_ERROR);
                reply.complete(envelope(GuildTips.SERVICE_UNAVAILABLE));
                return;
            }
        }
        CompletableFuture<? extends Message> response;
        try {
            response = route.handler().handle(session, request, deadline);
            if (response == null) {
                throw new IllegalStateException("处理器返回了空的 future");
            }
        } catch (RuntimeException e) {
            log.error("[guild] {} 处理失败（回信封 1003）{}", route.method(), describe(session), e);
            metrics.requestCompleted(sample, route.method(), RequestResult.INTERNAL_ERROR);
            reply.complete(envelope(GuildTips.SERVICE_UNAVAILABLE));
            return;
        }
        response.whenComplete((body, error) -> {
            try {
                if (error != null || body == null) {
                    log.error("[guild] {} 异步处理失败（回信封 1003）{}", route.method(), describe(session), error);
                    metrics.requestCompleted(sample, route.method(), RequestResult.INTERNAL_ERROR);
                    reply.complete(envelope(GuildTips.SERVICE_UNAVAILABLE));
                    return;
                }
                metrics.requestCompleted(sample, route.method(), resultOf(body));
                reply.complete(ClientReply.newBuilder().setBody(body.toByteString()).build());
            } catch (RuntimeException e) {
                log.error("[guild] {} 回包出错（回信封 1003）{}", route.method(), describe(session), e);
                reply.complete(envelope(GuildTips.SERVICE_UNAVAILABLE));
            }
        });
    }

    /** 应答体的结果分类：没有 error_message（或 id 为 0）→ ok；14008（帮会段唯一的 in-band 故障码）→ fault；其余 → business_error。 */
    static RequestResult resultOf(Message response) {
        FieldDescriptor field = response.getDescriptorForType().findFieldByName(ERROR_MESSAGE_FIELD);
        if (field == null || !response.hasField(field)) {
            return RequestResult.OK;
        }
        TipInfoMessage tip = (TipInfoMessage) response.getField(field);
        if (tip.getId() == GuildTips.OK) {
            return RequestResult.OK;
        }
        return GuildTips.isFault(tip.getId()) ? RequestResult.FAULT : RequestResult.BUSINESS_ERROR;
    }

    private static Message parse(Route route, ClientCall call) {
        try {
            return route.requestPrototype().getParserForType().parseFrom(call.getBody());
        } catch (InvalidProtocolBufferException e) {
            log.warn("[guild] 请求体解析失败 method={} {}: {}", route.method(), describe(call.getSession()), e.getMessage());
            return null;
        }
    }

    private ClientReply unsupported(ClientCall call) {
        Optional<MessageMethod> known = registry.byId(call.getMessageId());
        int tip = known.isPresent() ? GuildTips.FEATURE_UNAVAILABLE : GuildTips.MESSAGE_ID_NOT_FOUND;
        log.warn("[guild] 不处理的消息号 message_id={} 方法={} {}", call.getMessageId(),
                known.map(MessageMethod::key).orElse("<未知>"), describe(call.getSession()));
        return envelope(tip);
    }

    private static ClientReply envelope(int tipId) {
        return ClientReply.newBuilder().setTipId(tipId).build();
    }

    static String describe(SessionContext session) {
        return "gate=" + session.getGateNodeId() + " session=" + session.getSessionId()
                + " player=" + Long.toUnsignedString(session.getPlayerId());
    }
}
