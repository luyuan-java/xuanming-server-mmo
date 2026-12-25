package com.game.ops;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 命令行参数：{@code --key value} 与开关 {@code --flag}。没登记的、写了两遍的、缺值的一律按用法错误退出，不猜。
 * 秘密不从这里进来：参数会留在进程列表与 shell 历史里。
 */
final class Args {

    private final Map<String, String> values = new LinkedHashMap<>();
    private final Set<String> flags = new HashSet<>();

    /**
     * @param options 带值的参数名，空格分隔；{@code !} 结尾的必填
     * @param switches 开关名，空格分隔
     */
    static Args parse(List<String> args, String options, String switches) {
        Set<String> known = new HashSet<>();
        Set<String> required = new HashSet<>();
        for (String option : words(options)) {
            String name = option.endsWith("!") ? option.substring(0, option.length() - 1) : option;
            known.add(name);
            if (option.endsWith("!")) {
                required.add(name);
            }
        }
        Set<String> knownFlags = Set.copyOf(words(switches));
        Args parsed = new Args();
        for (int i = 0; i < args.size(); i++) {
            String token = args.get(i);
            String name = token.startsWith("--") ? token.substring(2) : "";
            boolean fresh;
            if (knownFlags.contains(name)) {
                fresh = parsed.flags.add(name);
            } else if (known.contains(name)) {
                if (i + 1 == args.size() || args.get(i + 1).startsWith("--")) {
                    throw OpsFailure.unusable("missing value for --" + name);
                }
                fresh = parsed.values.put(name, args.get(++i)) == null;
            } else {
                throw OpsFailure.unusable("unknown argument " + token);
            }
            if (!fresh) {
                throw OpsFailure.unusable("--" + name + " is given twice");
            }
        }
        for (String name : required) {
            if (!parsed.values.containsKey(name)) {
                throw OpsFailure.unusable("missing --" + name);
            }
        }
        return parsed;
    }

    boolean has(String flag) {
        return flags.contains(flag);
    }

    /** 没给返回 null。 */
    String get(String name) {
        return values.get(name);
    }

    String get(String name, String fallback) {
        return values.getOrDefault(name, fallback);
    }

    /** 逗号分隔的列表；没给返回空列表。 */
    List<String> list(String name) {
        return Arrays.stream(get(name, "").split(",")).map(String::strip).filter(v -> !v.isEmpty()).toList();
    }

    long number(String name, long fallback, long min, long max) {
        String text = get(name);
        return text == null ? fallback : number("--" + name, text, min, max);
    }

    static long number(String what, String text, long min, long max) {
        try {
            long value = Long.parseLong(text);
            if (value >= min && value <= max) {
                return value;
            }
        } catch (NumberFormatException e) {
            // 落到下面同一句
        }
        throw OpsFailure.unusable(what + " must be a number between " + min + " and " + max + ", got " + text);
    }

    private static List<String> words(String text) {
        return Arrays.stream(text.split(" ")).filter(w -> !w.isEmpty()).toList();
    }
}
