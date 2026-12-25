package com.game.match.reissue;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.dispatch.MatchMethods;
import com.game.match.global.GlobalMatchService;
import com.game.match.spectate.SpectateExecutor;
import com.game.match.support.MatchTip;
import com.game.match.support.MatchTips;
import com.game.proto.RequestBattleTicketRequest;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * 179 {@code MatchService.RequestBattleTicket} 的入口处理器（match-spec §8.1 的 179 一行）。要读库、要直拨 battle：和 163 一样每个请求
 * 一条虚拟线程、有在途上限，不占 {@code match-worker}——一个连得上却不应答的战斗节点不能把排队、取消与组队开战一起拖住。应答规则：
 * <ul>
 *   <li>请求体解析失败 → 信封 1003（让异常抛给派发器）；</li>
 *   <li>会话没绑定玩家、依赖故障、战斗不存在、battle 暂不可用 → 都是 in-band（应答体自己的 {@code error_message}），见 {@link GlobalMatchService#reissue}；</li>
 *   <li>在途已满 → in-band 16004「服务器繁忙,请稍后再试」（M29）。</li>
 * </ul>
 * <b>1005 只用于「这局确实没了」</b>：客户端只把 1005 判为战斗已不存在并永久放弃本局，其它失败都退避重试，所以拿不准的一律回别的码。
 *
 * <p>身份只取 {@code session.player_id}（请求体只有 battle_id）。线程安全。
 */
public final class ReissueHandler implements MatchMethodHandler {

    private static final Reply OVERLOADED = Reply.body(MatchTips.reissueRejected(MatchTip.BUSY));

    /** 同时在途的补签上限：战斗节点大面积不应答时最多压着这么多，再来的当场回稍后再试。 */
    private static final int MAX_INFLIGHT = 128;

    private final GlobalMatchService service;
    private final SpectateExecutor executor = new SpectateExecutor(MAX_INFLIGHT, "match-reissue-");

    public ReissueHandler(GlobalMatchService service) {
        this.service = Objects.requireNonNull(service, "service");
    }

    @Override
    public String method() {
        return MatchMethods.REQUEST_BATTLE_TICKET;
    }

    @Override
    public Reply handle(SessionContext session, ByteString body, Deadline deadline) throws InvalidProtocolBufferException {
        RequestBattleTicketRequest request = RequestBattleTicketRequest.parseFrom(body);
        return Reply.body(service.reissue(session, request.getBattleId(), deadline));
    }

    @Override
    public Executor executor() {
        return executor;
    }

    /** 停机时等在途的补签结束。@return false = 到点还有没结束的 */
    public boolean awaitIdle(Duration timeout) {
        return executor.awaitIdle(timeout);
    }

    @Override
    public Reply onOverload() {
        return OVERLOADED;
    }
}
