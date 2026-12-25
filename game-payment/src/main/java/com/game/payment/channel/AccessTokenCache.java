package com.game.payment.channel;

import com.game.common.deadline.Deadline;
import com.game.payment.channel.ChannelTypes.ChannelException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/** 渠道接口访问令牌的缓存：到期前 5 分钟换新，并发的换新合并成一次。线程安全。 */
final class AccessTokenCache {

    private static final Duration RENEW_BEFORE_EXPIRY = Duration.ofMinutes(5);
    private static final Token NONE = new Token("", Instant.EPOCH);

    record Token(String value, Instant expiry) {}

    private final SharedFetch<Token> fetches = new SharedFetch<>();
    private final SharedFetch.Fetch<Token> source;
    private final Clock clock;
    private volatile Token cached = NONE;

    /** @param source 向渠道换一个新令牌（只管换，缓存由本类写） */
    AccessTokenCache(SharedFetch.Fetch<Token> source, Clock clock) {
        this.source = source;
        this.clock = clock;
    }

    String get(Deadline deadline) throws ChannelException {
        Token current = cached;
        return (usable(current) ? current : fetches.get(this::renew, deadline)).value();
    }

    /** 渠道说这个令牌失效了：清掉它，下一次 {@link #get} 换新。缓存里已经是别的令牌时不动。 */
    void invalidate(String rejected) {
        if (cached.value().equals(rejected)) {
            cached = NONE;
        }
    }

    private Token renew(Deadline deadline) throws ChannelException {
        Token current = cached;
        if (usable(current)) {
            return current;
        }
        Token fresh = source.run(deadline);
        cached = fresh;
        return fresh;
    }

    private boolean usable(Token token) {
        return !token.value().isEmpty() && clock.instant().isBefore(token.expiry().minus(RENEW_BEFORE_EXPIRY));
    }
}
