package com.game.chat.service;

import com.game.localization.ServerTextIds;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.SystemWorldNoticeTemplate;

/**
 * 天墉生死状一期系统世界频道白名单模板渲染器（与 Go {@code chat/internal/authority/system_notice.go} 严格逐字一致）。
 *
 * <p>安全与过审红线：绝不接受客户端自由文本；所有展示名清除控制字符并限长；输出确定性 {@code @@i18n:} 多语言令牌，
 * 由客户端按玩家当前语种实时渲染，零暴力/辱骂/外链。
 */
public final class SystemWorldNoticeTemplates {

    private static final int MAX_NAME_CODEPOINTS = 24;

    private SystemWorldNoticeTemplates() {
    }

    public static String sanitizeActorName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "无名道友";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        int count = 0;
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isISOControl(cp) || cp == '\u200B' || cp == '\uFEFF') {
                continue;
            }
            sb.appendCodePoint(cp);
            if (++count >= MAX_NAME_CODEPOINTS) {
                break;
            }
        }
        String trimmed = sb.toString().trim();
        return trimmed.isEmpty() ? "无名道友" : trimmed;
    }

    /** 按严格白名单枚举生成跨语种世界公告令牌；非法枚举返回 null。 */
    public static String render(PublishSystemWorldNoticeRequest req) {
        if (req == null || req.getNoticeId().isBlank()) {
            return null;
        }
        String a = sanitizeActorName(req.getActorAName());
        String b = sanitizeActorName(req.getActorBName());
        int teamSize = req.getTeamSize() <= 0 ? 1 : req.getTeamSize();
        if (teamSize > 5) {
            return null;
        }
        int rounds = Math.max(1, req.getTotalRounds());
        int streak = Math.max(0, req.getStreakCount());
        String ts = Integer.toString(teamSize);
        SystemWorldNoticeTemplate tmpl = req.getTemplateId();
        return switch (tmpl) {
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_START_SILVER -> teamSize <= 1
                    ? ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_START_SILVER_1V1, a, b)
                    : ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_START_SILVER_TEAM, a, b, ts, ts);
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_START_GOLD -> teamSize <= 1
                    ? ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_START_GOLD_1V1, a, b)
                    : ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_START_GOLD_TEAM, a, b, ts, ts);
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_WIN_SILVER ->
                    ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_WIN_SILVER, a, Integer.toString(rounds), b);
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_WIN_GOLD ->
                    ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_WIN_GOLD, a, Integer.toString(rounds), b);
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_DRAW ->
                    ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_DRAW, a, b, Integer.toString(rounds));
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_MILESTONE -> streak < 3 ? null
                    : ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_STREAK_MILESTONE, a, b, Integer.toString(streak));
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_BROKEN -> streak < 3 ? null
                    : ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_STREAK_BROKEN, a, b, Integer.toString(streak));
            default -> null;
        };
    }
}
