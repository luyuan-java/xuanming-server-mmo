package com.game.data.tools;

import com.alibaba.druid.pool.DruidDataSource;
import com.game.common.NamespaceDatabaseCheck;
import com.game.common.sql.AuthorityDataSource;
import com.game.data.merge.ZoneMergeStore;
import com.game.discovery.namespace.GameNamespaceBinder;
import com.game.discovery.sql.StrongTiDbConnectionPolicy;
import java.io.PrintStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * 不停服合服的命令行（同 mmorpg {@code tools/merge_zone}；步骤见 {@code docs/design/live-zone-merge.md}）：
 *
 * <pre>
 * merge   --source &lt;区&gt; --target &lt;区&gt; [--dry-run]   记下「源区 → 目标区」
 * unmerge --source &lt;区&gt; --target &lt;区&gt; [--dry-run]   删掉这一行
 * audit                                             只读，列出映射、最终区与合服历史
 * </pre>
 *
 * <p>退出码：0 完成（含本来就是这样）；1 拒绝，什么都没写；2 没做成或结局未知，重跑同一条命令是安全的。
 */
public final class MergeZone {

    static final int DONE = 0;
    static final int REFUSED = 1;
    static final int FAILED = 2;

    private MergeZone() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        try {
            execute(args, env, out);
            return DONE;
        } catch (IllegalArgumentException | ZoneMergeStore.Refused refused) {
            err.println("ERROR: " + refused.getMessage());
            return REFUSED;
        } catch (Exception failed) {
            err.println("ERROR: " + failed + "; re-running the same command is safe");
            return FAILED;
        }
    }

    private static void execute(String[] args, Map<String, String> env, PrintStream out) throws Exception {
        String command = args.length == 0 ? "" : args[0];
        if (!Set.of("merge", "unmerge", "audit").contains(command)) {
            throw new IllegalArgumentException("usage: <merge|unmerge> --source <zone> --target <zone> [--dry-run], or audit;"
                    + " optional --expect-database <name>");
        }
        boolean audit = command.equals("audit");
        boolean dryRun = false;
        Map<String, String> values = new HashMap<>();
        for (int i = 1; i < args.length; i++) {
            String name = args[i];
            if (name.equals("--dry-run") && !audit && !dryRun) {
                dryRun = true;
            } else if ((name.equals("--expect-database") || !audit && (name.equals("--source") || name.equals("--target")))
                    && i + 1 < args.length && values.putIfAbsent(name, args[i + 1]) == null) {
                i++;
            } else { // 审计看的是整张表，收区号会让人以为结果按它过滤过；不回显内容：写错位置的可能是口令
                throw new IllegalArgumentException("argument " + i + " is unknown, repeated, has no value or does not apply to " + command);
            }
        }
        int source = audit ? 0 : zone(values, "--source");
        int target = audit ? 0 : zone(values, "--target");

        String url = required(env, "GAME_ZONE_MERGE_JDBC");
        if (url.matches("(?is).*[?&](user|password|token)=.*")) {
            throw new IllegalArgumentException("GAME_ZONE_MERGE_JDBC must not carry credentials");
        }
        AuthorityDataSource.validateUrl(url);
        var namespace = GameNamespaceBinder.bind(System.getProperties(), env).namespace();
        try (var pool = new DruidDataSource()) {
            pool.setUrl(url);
            pool.setUsername(required(env, "MMORPG_SQL_OPERATOR_USER"));
            pool.setPassword(env.get("MMORPG_SQL_OPERATOR_PASSWORD"));
            pool.setMaxActive(1);
            pool.setMaxWait(3000);
            new StrongTiDbConnectionPolicy("zone merge", true).postProcessBeforeInitialization(pool, "zoneMerge");
            pool.init();
            try (var connection = pool.getConnection()) {
                StrongTiDbConnectionPolicy.verify(connection, true);
                String mismatch = NamespaceDatabaseCheck.verify(connection, values.get("--expect-database"), namespace, "--expect-database <name>");
                if (mismatch != null) {
                    throw new IllegalArgumentException(mismatch);
                }
            }
            var store = new ZoneMergeStore(pool, env.get("MMORPG_SQL_OPERATOR_PRINCIPAL"));
            switch (command) {
                case "merge" -> out.println(store.merge(source, target, dryRun));
                case "unmerge" -> out.println(store.unmerge(source, target, dryRun));
                default -> store.audit(out);
            }
        }
    }

    private static int zone(Map<String, String> values, String name) {
        try {
            return Integer.parseInt(required(values, name));
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException(name + " must be a zone number");
        }
    }

    private static String required(Map<String, String> values, String name) {
        String value = values.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }
}
