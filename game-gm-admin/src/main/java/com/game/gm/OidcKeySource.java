package com.game.gm;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 身份提供方的验签公钥（JWKS）：一小时内复用；过期或碰到不认识的 kid 才重取，一分钟最多取一次。
 * 取不到时接着用手上这份，至多一天；从没取到过、或手上的太旧，一律 503，不放行。
 */
final class OidcKeySource {

    private static final Logger log = LoggerFactory.getLogger(OidcKeySource.class);
    private static final long FRESH_NANOS = TimeUnit.HOURS.toNanos(1);
    private static final long USABLE_NANOS = TimeUnit.HOURS.toNanos(24);
    private static final long REFETCH_NANOS = TimeUnit.MINUTES.toNanos(1);

    private record Keys(Map<String, PublicKey> byKid, long fetchedAtNanos) {

        /** 令牌可以不写 kid，但只有公钥集恰好一把时才认。 */
        PublicKey find(String kid) {
            return kid.isEmpty() && byKid.size() == 1 ? byKid.values().iterator().next() : byKid.get(kid);
        }

        boolean olderThan(long limitNanos, long nowNanos) {
            return nowNanos - fetchedAtNanos >= limitNanos;
        }
    }

    private final ObjectMapper json;
    private final Callable<byte[]> fetch;
    private final LongSupplier nanoClock;
    private volatile Keys keys;
    private boolean attempted;
    private long attemptedAtNanos;

    OidcKeySource(ObjectMapper json, Callable<byte[]> fetch, LongSupplier nanoClock) {
        this.json = json;
        this.fetch = fetch;
        this.nanoClock = nanoClock;
    }

    /** 这个 kid 的公钥；身份提供方没有这把时为空。 */
    PublicKey find(String kid) {
        long now = nanoClock.getAsLong();
        Keys current = keys;
        if (current == null || current.olderThan(FRESH_NANOS, now) || current.find(kid) == null) {
            current = refetch(now);
        }
        if (current == null || current.olderThan(USABLE_NANOS, now)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "身份提供方的公钥暂时取不到，请稍后再试");
        }
        return current.find(kid);
    }

    /** 同时来的请求等第一个取完，再一起用它的结果。 */
    private synchronized Keys refetch(long now) {
        if (attempted && now - attemptedAtNanos < REFETCH_NANOS) {
            return keys;
        }
        attempted = true;
        attemptedAtNanos = now;
        try {
            keys = new Keys(OidcJwtVerifier.parseJwks(json, new String(fetch.call(), StandardCharsets.UTF_8)), now);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("OIDC signing keys fetch failed, keeping the previous set", e);
        }
        return keys;
    }
}
