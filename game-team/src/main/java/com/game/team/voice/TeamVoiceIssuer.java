package com.game.team.voice;

import com.game.proto.TipInfoMessage;
import com.game.proto.team.RequestTeamVoiceTokenResponse;
import com.game.proto.team.TeamVoiceDouyinCredentials;
import com.game.proto.team.TeamVoiceLiveKitCredentials;
import com.game.proto.team.TeamVoicePlatform;
import com.game.proto.team.TeamVoiceWechatCredentials;
import com.game.table.CommonErrorTip;
import com.game.team.rules.TeamTips;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 组队实时语音多端签发与撤权器（基线 go/match/internal/team/voice*.go，纯 JDK 21 零新增依赖）：
 * LiveKit HS256 JWT + Twirp RemoveParticipant/DeleteRoom / 微信小游戏 wx.joinVoIPChat HMAC-SHA256 / 抖音火山引擎 RTC 001 AccessToken。
 * 默认关闭（{@link #DISABLED}），未开启时 fail-closed 返回 {@code kFeatureUnavailable}；所有密钥只从环境变量读取、绝不打日志。
 */
public final class TeamVoiceIssuer {

    private static final Logger log = LoggerFactory.getLogger(TeamVoiceIssuer.class);

    public static final int VOLC_APP_ID_LEN = 24;
    public static final int VOLC_PRIV_PUBLISH_STREAM = 0;
    public static final int VOLC_PRIV_PUBLISH_AUDIO = 1;
    public static final int VOLC_PRIV_SUBSCRIBE_STREAM = 4;

    private static final long DEFAULT_TTL_SECONDS = 600L;
    private static final long MIN_TTL_SECONDS = 60L;
    private static final long MAX_TTL_SECONDS = 3600L;
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(2);
    private static final Pattern JSON_SESSION_KEY = Pattern.compile("\"session_key\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern JSON_ERRCODE = Pattern.compile("\"errcode\"\\s*:\\s*(-?\\d+)");

    private static final SecureRandom RNG = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    public record Config(
            boolean enabled,
            long tokenTtlSeconds,
            String roomPrefix,
            String roomSalt,
            String liveKitServerUrl,
            String liveKitHttpUrl,
            String liveKitApiKey,
            String liveKitApiSecret,
            String wechatAppId,
            String wechatAppSecret,
            String wechatApiBase,
            String douyinAppId,
            String douyinAppKey) {

        public static final Config DISABLED = new Config(false, DEFAULT_TTL_SECONDS, "tv", "", "", "", "", "", "", "", "", "", "");

        /** 兼容既有 11 参测试构造（自动从 liveKitServerUrl 派生 Twirp HTTP 地址，微信 API 默认官方域名）。 */
        public Config(
                boolean enabled,
                long tokenTtlSeconds,
                String roomPrefix,
                String roomSalt,
                String liveKitServerUrl,
                String liveKitApiKey,
                String liveKitApiSecret,
                String wechatAppId,
                String wechatAppSecret,
                String douyinAppId,
                String douyinAppKey) {
            this(enabled, tokenTtlSeconds, roomPrefix, roomSalt, liveKitServerUrl, "", liveKitApiKey, liveKitApiSecret,
                    wechatAppId, wechatAppSecret, "", douyinAppId, douyinAppKey);
        }

        public boolean liveKitUsable() {
            return notBlank(liveKitServerUrl) && notBlank(liveKitApiKey) && notBlank(liveKitApiSecret);
        }

        public boolean wechatUsable() {
            return notBlank(wechatAppId) && notBlank(wechatAppSecret);
        }

        public boolean douyinUsable() {
            return douyinAppId != null && douyinAppId.trim().length() == VOLC_APP_ID_LEN && notBlank(douyinAppKey);
        }

        public boolean anyProviderUsable() {
            return enabled && (liveKitUsable() || wechatUsable() || douyinUsable());
        }

        public long effectiveTtlSeconds() {
            return tokenTtlSeconds >= MIN_TTL_SECONDS && tokenTtlSeconds <= MAX_TTL_SECONDS
                    ? tokenTtlSeconds : DEFAULT_TTL_SECONDS;
        }

        public String effectiveLiveKitHttpUrl() {
            String raw = notBlank(liveKitHttpUrl) ? liveKitHttpUrl.trim() : deriveLiveKitHttpBase(liveKitServerUrl);
            while (raw.endsWith("/")) {
                raw = raw.substring(0, raw.length() - 1);
            }
            return raw;
        }

        public String effectiveWechatApiBase() {
            String raw = notBlank(wechatApiBase) ? wechatApiBase.trim() : "https://api.weixin.qq.com";
            while (raw.endsWith("/")) {
                raw = raw.substring(0, raw.length() - 1);
            }
            return raw;
        }
    }

    @FunctionalInterface
    public interface WechatSessionResolver {
        String resolveSessionKey(String appId, String appSecret, String code);
    }

    public static final TeamVoiceIssuer DISABLED = new TeamVoiceIssuer(Config.DISABLED, null, Clock.systemUTC(), null);

    private final Config cfg;
    private final WechatSessionResolver wechatResolver;
    private final Clock clock;
    private final HttpClient httpClient;

    public TeamVoiceIssuer(Config cfg, WechatSessionResolver wechatResolver, Clock clock) {
        this(cfg, wechatResolver, clock, null);
    }

    public TeamVoiceIssuer(Config cfg, WechatSessionResolver wechatResolver, Clock clock, HttpClient httpClient) {
        this.cfg = cfg == null ? Config.DISABLED : cfg;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.httpClient = httpClient != null ? httpClient
                : (this.cfg.anyProviderUsable() ? HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build() : null);
        this.wechatResolver = wechatResolver != null ? wechatResolver
                : (this.cfg.wechatUsable() ? this::exchangeWechatSessionKey : null);
    }

    /**
     * 从 Spring 属性与环境变量装配语音签发器；未显式开启时返回 {@link #DISABLED}。
     * 所有高敏密钥（RoomSalt / LiveKit ApiSecret / WeChat AppSecret / Douyin AppKey）强制仅从环境变量读取。
     */
    public static TeamVoiceIssuer fromEnvironment(Function<String, String> prop, Function<String, String> env) {
        Function<String, String> p = prop != null ? prop : k -> null;
        Function<String, String> e = env != null ? env : k -> null;
        boolean enabled = parseBool(firstNonBlank(p.apply("game.team.voice.enabled"), e.apply("TEAM_VOICE_ENABLED")));
        if (!enabled) {
            return DISABLED;
        }
        long ttl = parseLongOrDefault(
                firstNonBlank(p.apply("game.team.voice.token-ttl-seconds"), e.apply("TEAM_VOICE_TOKEN_TTL_SECONDS")),
                DEFAULT_TTL_SECONDS);
        if (ttl < MIN_TTL_SECONDS || ttl > MAX_TTL_SECONDS) {
            throw new IllegalArgumentException("game.team.voice.token-ttl-seconds must be in ["
                    + MIN_TTL_SECONDS + ", " + MAX_TTL_SECONDS + "], got " + ttl);
        }
        String roomPrefix = firstNonBlank(p.apply("game.team.voice.room-prefix"), e.apply("TEAM_VOICE_ROOM_PREFIX"), "tv");
        String roomSalt = safe(e.apply("TEAM_VOICE_ROOM_SALT"));
        String lkServerUrl = firstNonBlank(p.apply("game.team.voice.livekit.server-url"), e.apply("TEAM_VOICE_LIVEKIT_SERVER_URL"), "");
        String lkHttpUrl = firstNonBlank(p.apply("game.team.voice.livekit.http-url"), e.apply("TEAM_VOICE_LIVEKIT_HTTP_URL"), "");
        String lkApiKey = firstNonBlank(p.apply("game.team.voice.livekit.api-key"), e.apply("TEAM_VOICE_LIVEKIT_API_KEY"), "");
        String lkApiSecret = safe(e.apply("TEAM_VOICE_LIVEKIT_API_SECRET"));
        String wxAppId = firstNonBlank(p.apply("game.team.voice.wechat.app-id"), e.apply("TEAM_VOICE_WECHAT_APP_ID"), "");
        String wxAppSecret = safe(e.apply("TEAM_VOICE_WECHAT_APP_SECRET"));
        String wxApiBase = firstNonBlank(p.apply("game.team.voice.wechat.api-base"), e.apply("TEAM_VOICE_WECHAT_API_BASE"), "");
        String dyAppId = firstNonBlank(p.apply("game.team.voice.douyin.app-id"), e.apply("TEAM_VOICE_DOUYIN_RTC_APP_ID"), "");
        String dyAppKey = safe(e.apply("TEAM_VOICE_DOUYIN_RTC_APP_KEY"));
        Config cfg = new Config(true, ttl, roomPrefix, roomSalt, lkServerUrl, lkHttpUrl, lkApiKey, lkApiSecret,
                wxAppId, wxAppSecret, wxApiBase, dyAppId, dyAppKey);
        return cfg.anyProviderUsable() ? new TeamVoiceIssuer(cfg, null, Clock.systemUTC()) : DISABLED;
    }

    public boolean isSupported() {
        return cfg.anyProviderUsable();
    }

    public boolean canRevokeLiveKit() {
        return cfg.enabled() && cfg.liveKitUsable() && httpClient != null && notBlank(cfg.effectiveLiveKitHttpUrl());
    }

    public String roomName(long teamId) {
        return deriveRoomName(cfg.roomPrefix(), cfg.roomSalt(), teamId);
    }

    public RequestTeamVoiceTokenResponse issue(
            TeamVoicePlatform platform,
            long playerId,
            long teamId,
            long membershipEpoch,
            String displayName,
            String minigameLoginCode) {
        if (!isSupported()) {
            return error(CommonErrorTip.common_error.kFeatureUnavailable_VALUE);
        }
        long nowSec = clock.instant().getEpochSecond();
        long ttlSec = cfg.effectiveTtlSeconds();
        long expireAtMs = (nowSec + ttlSec) * 1000L;
        String room = roomName(teamId);
        String identity = participantIdentity(playerId);
        String name = notBlank(displayName) ? displayName.trim() : identity;

        switch (platform) {
            case TEAM_VOICE_PLATFORM_LIVEKIT -> {
                if (!cfg.liveKitUsable()) {
                    return error(CommonErrorTip.common_error.kFeatureUnavailable_VALUE);
                }
                String jwt = signLiveKitHs256Jwt(
                        cfg.liveKitApiKey().trim(),
                        cfg.liveKitApiSecret().trim(),
                        room,
                        identity,
                        name,
                        nowSec,
                        ttlSec);
                return RequestTeamVoiceTokenResponse.newBuilder()
                        .setPlatform(platform)
                        .setTeamId(teamId)
                        .setMembershipEpoch(membershipEpoch)
                        .setExpireAtMs(expireAtMs)
                        .setLivekit(TeamVoiceLiveKitCredentials.newBuilder()
                                .setServerUrl(cfg.liveKitServerUrl().trim())
                                .setRoomName(room)
                                .setParticipantIdentity(identity)
                                .setAccessToken(jwt))
                        .build();
            }
            case TEAM_VOICE_PLATFORM_WECHAT_MINIGAME -> {
                if (!cfg.wechatUsable()) {
                    return error(CommonErrorTip.common_error.kFeatureUnavailable_VALUE);
                }
                String code = minigameLoginCode == null ? "" : minigameLoginCode.trim();
                if (code.isEmpty() || code.length() > 256) {
                    return error(CommonErrorTip.common_error.kInvalidParameter_VALUE);
                }
                if (wechatResolver == null) {
                    return error(TeamTips.INTERNAL);
                }
                String sessionKey = wechatResolver.resolveSessionKey(cfg.wechatAppId().trim(), cfg.wechatAppSecret().trim(), code);
                if (!notBlank(sessionKey)) {
                    return error(CommonErrorTip.common_error.kInvalidParameter_VALUE);
                }
                String nonce = randomHex(16);
                String sig = signWechatVoipChat(cfg.wechatAppId().trim(), room, nonce, nowSec, sessionKey);
                return RequestTeamVoiceTokenResponse.newBuilder()
                        .setPlatform(platform)
                        .setTeamId(teamId)
                        .setMembershipEpoch(membershipEpoch)
                        .setExpireAtMs(expireAtMs)
                        .setWechat(TeamVoiceWechatCredentials.newBuilder()
                                .setGroupId(room)
                                .setNonceStr(nonce)
                                .setTimeStamp(nowSec)
                                .setSignature(sig))
                        .build();
            }
            case TEAM_VOICE_PLATFORM_DOUYIN_MINIGAME -> {
                if (!cfg.douyinUsable()) {
                    return error(CommonErrorTip.common_error.kFeatureUnavailable_VALUE);
                }
                int nonce = RNG.nextInt();
                String token = signVolcRtcToken001(
                        cfg.douyinAppId().trim(),
                        cfg.douyinAppKey().trim(),
                        room,
                        identity,
                        nonce,
                        (int) nowSec,
                        (int) (nowSec + ttlSec));
                return RequestTeamVoiceTokenResponse.newBuilder()
                        .setPlatform(platform)
                        .setTeamId(teamId)
                        .setMembershipEpoch(membershipEpoch)
                        .setExpireAtMs(expireAtMs)
                        .setDouyin(TeamVoiceDouyinCredentials.newBuilder()
                                .setAppId(cfg.douyinAppId().trim())
                                .setChannelId(room)
                                .setUserId(identity)
                                .setToken(token))
                        .build();
            }
            default -> {
                return error(CommonErrorTip.common_error.kInvalidParameter_VALUE);
            }
        }
    }

    /** 离队/被踢后异步通知 LiveKit 踢出成员（404 视为幂等成功，绝不抛异常影响组队主流程）。 */
    public boolean revokeLiveKitParticipant(long teamId, long playerId) {
        if (!canRevokeLiveKit() || teamId == 0 || playerId == 0) {
            return false;
        }
        String room = roomName(teamId);
        String identity = participantIdentity(playerId);
        String body = "{\"room\":\"" + escapeJson(room) + "\",\"identity\":\"" + escapeJson(identity) + "\"}";
        return callLiveKitTwirp("/twirp/livekit.RoomService/RemoveParticipant", room, body, true);
    }

    /** 解散队伍后异步通知 LiveKit 删除房间（404 视为幂等成功）。 */
    public boolean deleteLiveKitRoom(long teamId) {
        if (!canRevokeLiveKit() || teamId == 0) {
            return false;
        }
        String room = roomName(teamId);
        String body = "{\"room\":\"" + escapeJson(room) + "\"}";
        return callLiveKitTwirp("/twirp/livekit.RoomService/DeleteRoom", room, body, false);
    }

    private boolean callLiveKitTwirp(String path, String roomName, String jsonBody, boolean roomAdmin) {
        long nowSec = clock.instant().getEpochSecond();
        String adminToken = signLiveKitAdminJwt(cfg.liveKitApiKey().trim(), cfg.liveKitApiSecret().trim(), roomName, roomAdmin, nowSec);
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(cfg.effectiveLiveKitHttpUrl() + path))
                    .timeout(HTTP_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + adminToken)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = resp.statusCode();
            if (code == 200 || code == 404) {
                return true;
            }
            log.warn("livekit twirp revocation failed path={} room={} status={}", path, roomName, code);
            return false;
        } catch (IOException | RuntimeException e) {
            log.warn("livekit twirp revocation error path={} room={} err={}", path, roomName, e.toString());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("livekit twirp revocation interrupted path={} room={}", path, roomName);
            return false;
        }
    }

    private String exchangeWechatSessionKey(String appId, String appSecret, String code) {
        if (httpClient == null) {
            return "";
        }
        try {
            String url = cfg.effectiveWechatApiBase() + "/sns/jscode2session?appid="
                    + URLEncoder.encode(appId, StandardCharsets.UTF_8)
                    + "&secret=" + URLEncoder.encode(appSecret, StandardCharsets.UTF_8)
                    + "&js_code=" + URLEncoder.encode(code, StandardCharsets.UTF_8)
                    + "&grant_type=authorization_code";
            HttpRequest req = HttpRequest.newBuilder().uri(URI.create(url)).timeout(HTTP_TIMEOUT).GET().build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                log.warn("wechat jscode2session failed status={}", resp.statusCode());
                return "";
            }
            String body = resp.body();
            if (body == null) {
                return "";
            }
            Matcher errMatcher = JSON_ERRCODE.matcher(body);
            if (errMatcher.find() && !"0".equals(errMatcher.group(1))) {
                log.warn("wechat jscode2session rejected errcode={}", errMatcher.group(1));
                return "";
            }
            Matcher keyMatcher = JSON_SESSION_KEY.matcher(body);
            return keyMatcher.find() ? keyMatcher.group(1) : "";
        } catch (IOException | RuntimeException e) {
            log.warn("wechat jscode2session error={}", e.toString());
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    public static String participantIdentity(long playerId) {
        return "p_" + Long.toUnsignedString(playerId);
    }

    public static String deriveLiveKitHttpBase(String wsUrl) {
        String trimmed = safe(wsUrl);
        if (trimmed.startsWith("wss://")) {
            return "https://" + trimmed.substring("wss://".length());
        }
        if (trimmed.startsWith("ws://")) {
            return "http://" + trimmed.substring("ws://".length());
        }
        return trimmed;
    }

    public static String deriveRoomName(String prefix, String salt, long teamId) {
        StringBuilder clean = new StringBuilder();
        if (prefix != null) {
            String trimmed = prefix.trim();
            for (int i = 0; i < trimmed.length() && clean.length() < 16; i++) {
                char c = trimmed.charAt(i);
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                    clean.append(c);
                }
            }
        }
        String p = clean.isEmpty() ? "tv" : clean.toString();
        String tid = Long.toUnsignedString(teamId);
        String base = p + "_" + tid;
        if (!notBlank(salt)) {
            return base;
        }
        byte[] mac = hmacSha256(salt.trim().getBytes(StandardCharsets.UTF_8),
                ("team-voice-room:v1:" + tid).getBytes(StandardCharsets.UTF_8));
        return base + "_" + HEX.formatHex(mac).substring(0, 12);
    }

    public static String signWechatVoipChat(String appId, String groupId, String nonceStr, long timeStamp, String sessionKey) {
        String[] parts = new String[]{appId, groupId, nonceStr, Long.toString(timeStamp)};
        Arrays.sort(parts);
        String payload = parts[0] + parts[1] + parts[2] + parts[3];
        return HEX.formatHex(hmacSha256(
                sessionKey.getBytes(StandardCharsets.UTF_8),
                payload.getBytes(StandardCharsets.UTF_8)));
    }

    public static String signLiveKitHs256Jwt(
            String apiKey,
            String apiSecret,
            String roomName,
            String identity,
            String displayName,
            long nowSec,
            long ttlSec) {
        String json = "{"
                + "\"iss\":\"" + escapeJson(apiKey) + "\","
                + "\"sub\":\"" + escapeJson(identity) + "\","
                + "\"jti\":\"" + randomHex(12) + "\","
                + "\"nbf\":" + (nowSec - 5) + ","
                + "\"exp\":" + (nowSec + ttlSec) + ","
                + "\"name\":\"" + escapeJson(displayName) + "\","
                + "\"video\":{"
                + "\"room\":\"" + escapeJson(roomName) + "\","
                + "\"roomJoin\":true,"
                + "\"canPublish\":true,"
                + "\"canSubscribe\":true,"
                + "\"canPublishData\":false,"
                + "\"canPublishSources\":[\"microphone\"]"
                + "}}";
        return signHs256RawJson(json, apiSecret);
    }

    private static String signLiveKitAdminJwt(String apiKey, String apiSecret, String roomName, boolean roomAdmin, long nowSec) {
        String grant = roomAdmin
                ? "\"room\":\"" + escapeJson(roomName) + "\",\"roomAdmin\":true"
                : "\"room\":\"" + escapeJson(roomName) + "\",\"roomCreate\":true";
        String json = "{"
                + "\"iss\":\"" + escapeJson(apiKey) + "\","
                + "\"jti\":\"" + randomHex(8) + "\","
                + "\"nbf\":" + (nowSec - 5) + ","
                + "\"exp\":" + (nowSec + 60) + ","
                + "\"video\":{" + grant + "}}";
        return signHs256RawJson(json, apiSecret);
    }

    private static String signHs256RawJson(String json, String apiSecret) {
        Base64.Encoder urlEnc = Base64.getUrlEncoder().withoutPadding();
        String header = urlEnc.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = urlEnc.encodeToString(json.getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        String sig = urlEnc.encodeToString(hmacSha256(
                apiSecret.getBytes(StandardCharsets.UTF_8),
                signingInput.getBytes(StandardCharsets.US_ASCII)));
        return signingInput + "." + sig;
    }

    public static String signVolcRtcToken001(
            String appId,
            String appKey,
            String roomId,
            String userId,
            int nonce,
            int issuedAt,
            int expireAt) {
        if (appId == null || appId.length() != VOLC_APP_ID_LEN || !notBlank(appKey) || !notBlank(roomId) || !notBlank(userId)) {
            throw new IllegalArgumentException("invalid volc rtc token parameters");
        }
        byte[] roomBytes = roomId.getBytes(StandardCharsets.UTF_8);
        byte[] userBytes = userId.getBytes(StandardCharsets.UTF_8);
        Map<Integer, Integer> privileges = new TreeMap<>();
        privileges.put(VOLC_PRIV_PUBLISH_STREAM, expireAt);
        privileges.put(VOLC_PRIV_PUBLISH_AUDIO, expireAt);
        privileges.put(VOLC_PRIV_SUBSCRIBE_STREAM, expireAt);

        int msgLen = 4 + 4 + 4 + 2 + roomBytes.length + 2 + userBytes.length + 2 + privileges.size() * 6;
        ByteBuffer msg = ByteBuffer.allocate(msgLen).order(ByteOrder.LITTLE_ENDIAN);
        msg.putInt(nonce).putInt(issuedAt).putInt(expireAt);
        msg.putShort((short) roomBytes.length).put(roomBytes);
        msg.putShort((short) userBytes.length).put(userBytes);
        msg.putShort((short) privileges.size());
        for (Map.Entry<Integer, Integer> e : privileges.entrySet()) {
            msg.putShort(e.getKey().shortValue()).putInt(e.getValue());
        }
        byte[] rawMsg = msg.array();
        byte[] sig = hmacSha256(appKey.getBytes(StandardCharsets.UTF_8), rawMsg);
        ByteBuffer content = ByteBuffer.allocate(2 + rawMsg.length + 2 + sig.length).order(ByteOrder.LITTLE_ENDIAN);
        content.putShort((short) rawMsg.length).put(rawMsg);
        content.putShort((short) sig.length).put(sig);
        return "001" + appId + Base64.getEncoder().encodeToString(content.array());
    }

    private static RequestTeamVoiceTokenResponse error(int tipId) {
        return RequestTeamVoiceTokenResponse.newBuilder()
                .setErrorMessage(TipInfoMessage.newBuilder().setId(tipId))
                .build();
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static String randomHex(int numBytes) {
        byte[] buf = new byte[numBytes];
        RNG.nextBytes(buf);
        return HEX.formatHex(buf);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (notBlank(v)) {
                return v.trim();
            }
        }
        return "";
    }

    private static boolean parseBool(String value) {
        return "true".equalsIgnoreCase(safe(value)) || "1".equals(safe(value));
    }

    private static long parseLongOrDefault(String value, long fallback) {
        if (!notBlank(value)) {
            return fallback;
        }
        return Long.parseLong(value.trim());
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
