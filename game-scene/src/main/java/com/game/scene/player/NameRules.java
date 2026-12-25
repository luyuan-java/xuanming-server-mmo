package com.game.scene.player;

import com.game.localization.ServerTextIds;

/**
 * 宝宝名的校验（同基线 player_pet.cpp；加点、战法、装备方案名走 {@code SkillLoadoutRules.validateSchemeName}，另有底线词表与尖括号两条）：
 * 非空、码点数不超上限、不含控制字符（U+0000–U+001F、U+007F）、至少一个可见码点
 * （全空格 / 零宽空格 / U+3000 / U+FEFF 之类不算，与客户端 IsNullOrWhiteSpace 对齐）。
 * 非法 UTF-8 在协议解析层就被拒（请求整条丢弃），到不了这里。
 */
public final class NameRules {

    private NameRules() {
    }

    public static boolean hasReservedTokenPrefix(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        if (name.startsWith(ServerTextIds.WIRE_TOKEN_PREFIX)) {
            return true;
        }
        int pos = 0;
        while (pos < name.length() && (name.charAt(pos) == ' ' || name.charAt(pos) == '\t')) {
            pos++;
        }
        return name.startsWith(ServerTextIds.WIRE_TOKEN_PREFIX, pos);
    }

    /** @param maxCodePoints 码点数上限（uint32，long 承载） */
    public static boolean isValidDisplayName(String name, long maxCodePoints) {
        if (name.isEmpty() || hasReservedTokenPrefix(name)) {
            return false;
        }
        long codePoints = 0;
        boolean visible = false;
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            if (cp < 0x20 || cp == 0x7F) {
                return false;
            }
            i += Character.charCount(cp);
            codePoints++;
            if (!isInvisible(cp)) {
                visible = true;
            }
        }
        return visible && codePoints <= maxCodePoints;
    }

    private static boolean isInvisible(int cp) {
        return cp == 0x20 || cp == 0xA0 || (cp >= 0x2000 && cp <= 0x200F) || cp == 0x2028 || cp == 0x2029
                || cp == 0x202F || cp == 0x205F || cp == 0x2060 || cp == 0x3000 || cp == 0xFEFF;
    }
}
