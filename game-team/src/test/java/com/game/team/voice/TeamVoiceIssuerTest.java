package com.game.team.voice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.game.proto.team.RequestTeamVoiceTokenResponse;
import com.game.proto.team.TeamVoicePlatform;
import com.game.table.CommonErrorTip;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

final class TeamVoiceIssuerTest {

    @Test
    void wechatSignatureMatchesOfficialVector() {
        String sig = TeamVoiceIssuer.signWechatVoipChat(
                "wx20afc706a711eefc",
                "1559129713_672975982",
                "8AP6DT9ybtniUJfb",
                1559129714L,
                "gDyVgzwa0mFz9uUP7M6GQQ==");
        assertEquals("b002b824688dd8593a6079e11d8c5e8734fbcb39a6d5906eb347bfbcad79c617", sig);
    }

    @Test
    void disabledByDefaultFailsClosed() {
        assertFalse(TeamVoiceIssuer.DISABLED.isSupported());
        RequestTeamVoiceTokenResponse resp = TeamVoiceIssuer.DISABLED.issue(
                TeamVoicePlatform.TEAM_VOICE_PLATFORM_LIVEKIT, 1001L, 500L, 1L, "清风", "");
        assertEquals(CommonErrorTip.common_error.kFeatureUnavailable_VALUE, resp.getErrorMessage().getId());
    }

    @Test
    void issuesLiveKitWechatAndDouyinCredentials() {
        Clock fixed = Clock.fixed(Instant.ofEpochSecond(1_760_000_000L), ZoneOffset.UTC);
        TeamVoiceIssuer issuer = new TeamVoiceIssuer(
                new TeamVoiceIssuer.Config(
                        true,
                        600L,
                        "tv",
                        "salt-0123456789abcdef",
                        "wss://voice.example.com",
                        "LK_KEY",
                        "LK_SECRET_0123456789",
                        "wx20afc706a711eefc",
                        "wx-secret",
                        "65ab12cd34ef567890abcdef",
                        "volc-key-0123456789"),
                (appId, secret, code) -> "wx-ok".equals(code) ? "gDyVgzwa0mFz9uUP7M6GQQ==" : "",
                fixed);
        assertTrue(issuer.isSupported());

        RequestTeamVoiceTokenResponse lk = issuer.issue(
                TeamVoicePlatform.TEAM_VOICE_PLATFORM_LIVEKIT, 1001L, 777L, 3L, "清风", "");
        assertEquals(0, lk.getErrorMessage().getId());
        assertEquals(3, lk.getLivekit().getAccessToken().split("\\.").length);
        assertEquals("p_1001", lk.getLivekit().getParticipantIdentity());

        RequestTeamVoiceTokenResponse wx = issuer.issue(
                TeamVoicePlatform.TEAM_VOICE_PLATFORM_WECHAT_MINIGAME, 1001L, 777L, 3L, "清风", "wx-ok");
        assertEquals(0, wx.getErrorMessage().getId());
        assertEquals(
                TeamVoiceIssuer.signWechatVoipChat(
                        "wx20afc706a711eefc",
                        wx.getWechat().getGroupId(),
                        wx.getWechat().getNonceStr(),
                        wx.getWechat().getTimeStamp(),
                        "gDyVgzwa0mFz9uUP7M6GQQ=="),
                wx.getWechat().getSignature());

        RequestTeamVoiceTokenResponse dy = issuer.issue(
                TeamVoicePlatform.TEAM_VOICE_PLATFORM_DOUYIN_MINIGAME, 1001L, 777L, 3L, "清风", "");
        assertEquals(0, dy.getErrorMessage().getId());
        assertTrue(dy.getDouyin().getToken().startsWith("00165ab12cd34ef567890abcdef"));
    }

    @Test
    void fromEnvironmentReadsSecretsOnlyFromEnvAndValidatesTtl() {
        assertFalse(TeamVoiceIssuer.fromEnvironment(k -> null, k -> null).isSupported());

        Map<String, String> props = Map.of(
                "game.team.voice.enabled", "true",
                "game.team.voice.livekit.server-url", "wss://voice.example.com",
                "game.team.voice.livekit.api-key", "LK_KEY");
        Map<String, String> env = Map.of(
                "TEAM_VOICE_ROOM_SALT", "salt-0123456789abcdef",
                "TEAM_VOICE_LIVEKIT_API_SECRET", "LK_SECRET_0123456789");
        TeamVoiceIssuer issuer = TeamVoiceIssuer.fromEnvironment(props::get, env::get);
        assertTrue(issuer.isSupported());
        assertTrue(issuer.canRevokeLiveKit());
        assertTrue(issuer.roomName(88L).startsWith("tv_88_"));

        Map<String, String> badTtl = Map.of("game.team.voice.enabled", "true", "game.team.voice.token-ttl-seconds", "10");
        assertThrows(IllegalArgumentException.class, () -> TeamVoiceIssuer.fromEnvironment(badTtl::get, k -> null));
    }

    @Test
    void liveKitRevocationAndWechatHttpExchangeWorkEndToEnd() throws Exception {
        List<String> paths = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/twirp/livekit.RoomService/RemoveParticipant", ex -> {
                paths.add(ex.getRequestURI().getPath());
                assertTrue(ex.getRequestHeaders().getFirst("Authorization").startsWith("Bearer "));
                byte[] ok = "{}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, ok.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(ok);
                }
            });
            server.createContext("/twirp/livekit.RoomService/DeleteRoom", ex -> {
                paths.add(ex.getRequestURI().getPath());
                ex.sendResponseHeaders(404, -1);
                ex.close();
            });
            server.createContext("/sns/jscode2session", ex -> {
                paths.add(ex.getRequestURI().getPath());
                byte[] resp = "{\"session_key\":\"gDyVgzwa0mFz9uUP7M6GQQ==\",\"openid\":\"o_1\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, resp.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(resp);
                }
            });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            TeamVoiceIssuer issuer = new TeamVoiceIssuer(
                    new TeamVoiceIssuer.Config(
                            true, 600L, "tv", "salt-0123456789abcdef",
                            "ws://127.0.0.1:" + server.getAddress().getPort(), base, "LK_KEY", "LK_SECRET_0123456789",
                            "wx20afc706a711eefc", "wx-secret", base, "", ""),
                    null,
                    Clock.fixed(Instant.ofEpochSecond(1_760_000_000L), ZoneOffset.UTC));

            assertTrue(issuer.revokeLiveKitParticipant(99L, 1002L));
            assertTrue(issuer.deleteLiveKitRoom(99L));

            RequestTeamVoiceTokenResponse wx = issuer.issue(
                    TeamVoicePlatform.TEAM_VOICE_PLATFORM_WECHAT_MINIGAME, 1002L, 99L, 2L, "清风", "live-code");
            assertEquals(0, wx.getErrorMessage().getId());
            assertFalse(wx.getWechat().getSignature().isEmpty());
            assertTrue(paths.contains("/twirp/livekit.RoomService/RemoveParticipant"));
            assertTrue(paths.contains("/twirp/livekit.RoomService/DeleteRoom"));
            assertTrue(paths.contains("/sns/jscode2session"));
        } finally {
            server.stop(0);
        }
    }
}
