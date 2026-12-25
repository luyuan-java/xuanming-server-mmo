package com.game.chat.service;

import com.game.common.text.GoSpaces;
import com.game.localization.ServerTextIds;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import java.nio.charset.StandardCharsets;

/**
 * 系统公告的白名单模板（与 Go {@code chat/internal/authority/system_notice.go} 逐字一致）。
 *
 * <p>安全与过审红线：绝不接受自由文本；展示名清掉控制字符与零宽字符并限长，不合格就拒绝整条，不截断也不顶替；输出确定的
 * {@code @@i18n:} 多语言令牌，由客户端按玩家当前语种渲染，零暴力 / 辱骂 / 外链。
 */
public final class SystemWorldNoticeTemplates {

    private static final int MAX_NOTICE_ID_BYTES = 64;
    private static final int MAX_NAME_BYTES = 64;
    private static final int MAX_TEAM_SIZE = 5;
    private static final int MIN_STREAK = 3;

    private SystemWorldNoticeTemplates() {
    }

    /** @return 公告令牌；播报号、展示名、人数、连胜数或模板不合格为 null */
    public static String render(PublishSystemWorldNoticeRequest request) {
        String noticeId = GoSpaces.trim(request.getNoticeId());
        String a = displayName(request.getActorAName());
        String b = displayName(request.getActorBName());
        // 数值字段是 uint32：0 按 1 算，按无符号比较与显示
        int teamSize = Math.max(1, request.getTeamSize());
        if (noticeId.isEmpty() || utf8Length(noticeId) > MAX_NOTICE_ID_BYTES || a == null || b == null
                || Integer.compareUnsigned(request.getTeamSize(), MAX_TEAM_SIZE) > 0) {
            return null;
        }
        String team = Integer.toString(teamSize);
        String rounds = Integer.toUnsignedString(request.getTotalRounds() == 0 ? 1 : request.getTotalRounds());
        String streak = Integer.toUnsignedString(request.getStreakCount());
        boolean streakTooShort = Integer.compareUnsigned(request.getStreakCount(), MIN_STREAK) < 0;
        return switch (request.getTemplateId()) {
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_START_SILVER -> teamSize == 1
                    ? ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_START_SILVER_1V1, a, b)
                    : ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_START_SILVER_TEAM, a, b, team, team);
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_START_GOLD -> teamSize == 1
                    ? ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_START_GOLD_1V1, a, b)
                    : ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_START_GOLD_TEAM, a, b, team, team);
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_WIN_SILVER ->
                    ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_WIN_SILVER, a, rounds, b);
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_WIN_GOLD ->
                    ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_WIN_GOLD, a, rounds, b);
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_DRAW ->
                    ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_DRAW, a, b, rounds);
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_MILESTONE -> streakTooShort ? null
                    : ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_STREAK_MILESTONE, a, b, streak);
            case SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_BROKEN -> streakTooShort ? null
                    : ServerTextIds.encode(ServerTextIds.SERVER_NOTICE_JIANGHU_DUEL_STREAK_BROKEN, a, b, streak);
            default -> null;
        };
    }

    private static String displayName(String raw) {
        StringBuilder kept = new StringBuilder(raw.length());
        raw.codePoints().filter(c -> !Character.isISOControl(c) && c != 0x200B && c != 0xFEFF).forEach(kept::appendCodePoint);
        String name = GoSpaces.trim(kept.toString());
        return name.isEmpty() || utf8Length(name) > MAX_NAME_BYTES ? null : name;
    }

    private static int utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }
}
