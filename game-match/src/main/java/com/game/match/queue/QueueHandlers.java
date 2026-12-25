package com.game.match.queue;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.dispatch.MatchMethods;
import com.game.match.global.GlobalMatchService;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MatchMetrics.JoinOutcome;
import com.game.match.support.MatchTip;
import com.game.match.support.MatchTips;
import com.game.proto.match.CancelQueueRequest;
import com.game.proto.match.GetQueueStatusRequest;
import com.game.proto.match.GetQueueStatusResponse;
import com.game.proto.match.JoinQueueRequest;
import com.game.proto.match.QueueState;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 排队三个号的处理器（match-spec §8.1 的应答规则）：解析请求体、带上会话调 {@link GlobalMatchService}、把结果装成应答。
 *
 * <table>
 *   <caption>§8.1 里归这三个号的各列</caption>
 *   <tr><th>号</th><th>正常</th><th>会话没绑定玩家</th><th>请求体解析失败</th><th>依赖故障</th><th>过载</th></tr>
 *   <tr><td>157</td><td>应答体</td><td>in-band 16004「缺少玩家身份」</td><td>信封 1003</td><td>in-band 16004「服务器繁忙,请稍后再试」</td>
 *       <td>in-band 16004「服务器繁忙,请稍后再试」</td></tr>
 *   <tr><td>148</td><td>Empty（gate 不回包）</td><td>Empty</td><td>信封 1003</td><td>信封 1003</td><td>信封 1003</td></tr>
 *   <tr><td>153</td><td>应答体</td><td>{@code {state = 5}}</td><td>信封 1003</td><td>信封 1003</td><td>信封 1003</td></tr>
 * </table>
 * 解析在身份检查之前：请求体坏了一律是信封 1003（解析失败的异常直接抛给派发器）。三个处理器都进工作池（要等数据库）。无状态，线程安全。
 */
public final class QueueHandlers {

    private static final Logger log = LoggerFactory.getLogger(QueueHandlers.class);

    private QueueHandlers() {
    }

    /** 依赖故障的一行描述：带上底层原因，不打整个栈——数据库故障期间每个请求都会走到这里。 */
    private static String why(Deadline.DependencyException e) {
        return e.getCause() == null ? e.getMessage() : e.getMessage() + " <- " + e.getCause();
    }

    /** 157 JoinQueue。 */
    public static final class Join implements MatchMethodHandler {

        private final GlobalMatchService service;
        private final MatchMetrics metrics;

        public Join(GlobalMatchService service, MatchMetrics metrics) {
            this.service = Objects.requireNonNull(service, "service");
            this.metrics = Objects.requireNonNull(metrics, "metrics");
        }

        @Override
        public String method() {
            return MatchMethods.JOIN_QUEUE;
        }

        @Override
        public Reply handle(SessionContext session, ByteString body, Deadline deadline) throws InvalidProtocolBufferException {
            JoinQueueRequest request = JoinQueueRequest.parseFrom(body);
            if (session.getPlayerId() == 0) {
                return Reply.body(MatchTips.joinRejected(MatchTip.NO_IDENTITY));
            }
            // 带上发起会话的身份：服务据此挡住重连之后旧会话迟到的 157（mmorpg client-request-ordering.md §6.3 / O13）
            return Reply.body(service.join(session, request, deadline));
        }

        /** 过载时请求体没有解析过，模式未知：指标的 mode 记 unknown。 */
        @Override
        public Reply onOverload() {
            metrics.joinQueue(-1, JoinOutcome.OVERLOADED);
            return Reply.body(MatchTips.joinRejected(MatchTip.BUSY));
        }
    }

    /** 148 CancelQueue：应答类型是 Empty，成功回 0 字节的应答体（gate 不回包）。 */
    public static final class Cancel implements MatchMethodHandler {

        private final GlobalMatchService service;

        public Cancel(GlobalMatchService service) {
            this.service = Objects.requireNonNull(service, "service");
        }

        @Override
        public String method() {
            return MatchMethods.CANCEL_QUEUE;
        }

        @Override
        public Reply handle(SessionContext session, ByteString body, Deadline deadline) throws InvalidProtocolBufferException {
            CancelQueueRequest request = CancelQueueRequest.parseFrom(body);
            if (session.getPlayerId() == 0) {
                return Reply.empty();
            }
            if (deadline.expired()) {
                return Reply.envelope(MatchTips.SERVICE_UNAVAILABLE);
            }
            try {
                // 取消太迟、票号不符对客户端都是静默成功
                service.store().cancel(session, request.getQueueTicket(), request.getRequestId());
            } catch (IllegalArgumentException e) {
                return Reply.envelope(MatchTips.INVALID_PARAMETER);
            } catch (Deadline.DependencyException e) {
                log.error("[match] CancelQueue failed player={}: {}", Long.toUnsignedString(session.getPlayerId()), why(e));
                return Reply.envelope(MatchTips.SERVICE_UNAVAILABLE);
            }
            return Reply.empty();
        }

        @Override
        public Reply onOverload() {
            return Reply.envelope(MatchTips.SERVICE_UNAVAILABLE);
        }
    }

    /** 153 GetQueueStatus。 */
    public static final class Status implements MatchMethodHandler {

        private final GlobalMatchService service;

        public Status(GlobalMatchService service) {
            this.service = Objects.requireNonNull(service, "service");
        }

        @Override
        public String method() {
            return MatchMethods.GET_QUEUE_STATUS;
        }

        @Override
        public Reply handle(SessionContext session, ByteString body, Deadline deadline) throws InvalidProtocolBufferException {
            GetQueueStatusRequest request = GetQueueStatusRequest.parseFrom(body); // 身份只取会话；请求号仅查询撤销证据
            if (session.getPlayerId() == 0) {
                return Reply.body(GetQueueStatusResponse.newBuilder().setState(QueueState.QUEUE_STATE_NOT_QUEUED).build());
            }
            if (deadline.expired()) {
                return Reply.envelope(MatchTips.SERVICE_UNAVAILABLE);
            }
            try {
                return Reply.body(service.status(session, request.getRequestId()));
            } catch (IllegalArgumentException e) {
                return Reply.envelope(MatchTips.INVALID_PARAMETER);
            } catch (Deadline.DependencyException e) {
                log.error("[match] GetQueueStatus failed player={}: {}", Long.toUnsignedString(session.getPlayerId()), why(e));
                return Reply.envelope(MatchTips.SERVICE_UNAVAILABLE);
            }
        }

        @Override
        public Reply onOverload() {
            return Reply.envelope(MatchTips.SERVICE_UNAVAILABLE);
        }
    }
}
