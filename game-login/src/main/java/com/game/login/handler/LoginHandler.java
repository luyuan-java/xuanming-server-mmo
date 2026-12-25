package com.game.login.handler;

import com.game.api.proto.BindAccount;
import com.game.api.proto.SessionContext;
import com.game.api.proto.SessionDirective;
import com.game.login.account.AccountLogin;
import com.game.login.dispatch.ClientMessageHandler;
import com.game.login.dispatch.HandlerReply;
import com.game.login.dispatch.Tips;
import com.game.proto.TipInfoMessage;
import com.game.proto.login.LoginRequest;
import com.game.proto.login.LoginResponse;
import com.game.table.LoginErrorTip;
import com.google.protobuf.Message;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

/**
 * Login（48）：流程在 {@link AccountLogin}（TCP 路径：带会话、查设备数），成功后让 gate 把账号绑到会话上。
 *
 * <p>客户端可见契约（mmorpg 登录契约 §4）：
 * <ul>
 *   <li>任何认证失败 → 2000 kLoginAccountNotFound（不区分原因）；同一账号已有 Login 在途 → 2005；设备数超限 → 2024；</li>
 *   <li>成功：{@code players} 按建角先后排列，新账号为空列表不报错；不设置 {@code error_message}；
 *       口令登录签一对令牌（字段 3–6），access token 登录不签（字段 3–6 为空）；</li>
 *   <li>同一连接上允许再次 Login（机器人 access_token 失败后会回退口令登录），新的 BindAccount 覆盖旧账号。</li>
 * </ul>
 * 请求预算 {@link #DEFAULT_LOGIN_BUDGET} 从分发器受理这条请求开始算（含工作队列排队），用完就放弃、回 1003
 * （{@link AccountLogin#loginOnSession}）。
 */
public final class LoginHandler implements ClientMessageHandler<LoginRequest> {

    /** 同 mmorpg login.yaml 的 Timeout 4000；比 gate 调 login 的 Dubbo 超时少 1 s，留给最后一次看截止之后的签令牌、绑定与回包。 */
    static final Duration DEFAULT_LOGIN_BUDGET = Duration.ofSeconds(4);

    private final AccountLogin accountLogin;
    private final LongSupplier nanoClock;

    public LoginHandler(AccountLogin accountLogin) {
        this(accountLogin, System::nanoTime);
    }

    /** 同上；单调时钟可注入（测试用），只用于请求预算的截止判断。 */
    LoginHandler(AccountLogin accountLogin, LongSupplier nanoClock) {
        this.accountLogin = accountLogin;
        this.nanoClock = nanoClock;
    }

    @Override
    public String methodName() {
        return "Login";
    }

    @Override
    public Class<LoginRequest> requestType() {
        return LoginRequest.class;
    }

    @Override
    public Class<LoginResponse> responseType() {
        return LoginResponse.class;
    }

    /** 没有经过分发器的调用（测试）：按此刻受理、没有排队、没有调用方截止。 */
    @Override
    public CompletableFuture<HandlerReply> handle(SessionContext session, LoginRequest request) {
        return handle(session, request, 0, NO_CALLER_DEADLINE);
    }

    @Override
    public CompletableFuture<HandlerReply> handle(SessionContext session, LoginRequest request, long queuedNanos,
                                                  long callerRemainingNanos) {
        // 已进游戏角色必须先 LeaveGame 解绑，禁止同连接重登覆盖账号并绕过未成年人防沉迷计时。
        if (session.getPlayerId() != 0) {
            return CompletableFuture.completedFuture(HandlerReply.of(LoginResponse.newBuilder()
                    .setErrorMessage(Tips.of(LoginErrorTip.login_error.kLoginSessionNotFound_VALUE))
                    .build()));
        }
        long deadline = ClientMessageHandler.deadlineNanos(nanoClock.getAsLong(), DEFAULT_LOGIN_BUDGET, queuedNanos, callerRemainingNanos);
        AccountLogin.Outcome outcome = accountLogin.loginOnSession(session, request, () -> deadline - nanoClock.getAsLong() <= 0);
        if (!outcome.succeeded()) {
            return CompletableFuture.completedFuture(HandlerReply.of(outcome.response()));
        }
        BindAccount.Builder bind = BindAccount.newBuilder().setAccount(outcome.account());
        if (outcome.playDeadlineMs() > 0) {
            bind.setPlayDeadlineMs(outcome.playDeadlineMs());
        }
        return CompletableFuture.completedFuture(HandlerReply.of(outcome.response(), SessionDirective.newBuilder()
                .setBindAccount(bind)
                .build()));
    }

    @Override
    public Optional<Message> failureBody(TipInfoMessage tip) {
        return Optional.of(LoginResponse.newBuilder().setErrorMessage(tip).build());
    }
}
