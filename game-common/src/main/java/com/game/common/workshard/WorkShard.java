package com.game.common.workshard;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 后台工作按固定 64 片做最高随机权重哈希（HRW / Rendezvous）分工（对齐主仓 {@code go/shared/workshard/workshard.go}）。
 *
 * <p>分工只省重复劳动，不承担正确性：成员表为空或过期时回落为本副本承担全部 64 片（保活优先）；
 * 成员表非空但本副本不在其中（尚未注册或租约刚失效）时不承担任何片，交给成员表内的存活副本。
 * 写路径正确性仍由各业务 SQL 提交点的行锁、版本条件或租约保证。
 */
public final class WorkShard {

    /** 每类后台工作的固定片数，也是按片分区的表的哈希分区数。上线后不能改（docs/design/launch-irreversible-parameters.md）。 */
    public static final int SHARDS = 64;
    /** 成员表默认刷新间隔（5 秒）。 */
    public static final long DEFAULT_REFRESH_INTERVAL_MS = 5_000L;
    /** 成员表连续失联超 30 秒视作过期、回落到全片负责。 */
    public static final long DEFAULT_STALE_AFTER_MS = 30_000L;

    private WorkShard() {
    }

    /** 跨进程一致的 HRW 权重：SHA-256(member + 0x00 + key) 的前 8 字节大端无符号 uint64。 */
    static long weight(String member, String key) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(member.getBytes(StandardCharsets.UTF_8));
            sha.update((byte) 0);
            sha.update(key.getBytes(StandardCharsets.UTF_8));
            byte[] digest = sha.digest();
            return ByteBuffer.wrap(digest, 0, 8).getLong();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** 返回 key 的负责成员；没有非空成员返回空串。结果只取决于成员集合，与输入顺序无关。 */
    public static String owner(String key, Collection<String> members) {
        if (key == null || members == null || members.isEmpty()) {
            return "";
        }
        String bestOwner = "";
        long bestScore = 0L;
        for (String member : members) {
            if (member == null || member.isEmpty()) {
                continue;
            }
            long score = weight(member, key);
            if (bestOwner.isEmpty()
                    || Long.compareUnsigned(score, bestScore) > 0
                    || (score == bestScore && member.compareTo(bestOwner) < 0)) {
                bestOwner = member;
                bestScore = score;
            }
        }
        return bestOwner;
    }

    /** 报告 self 是否负责 key；self 为空或不在 members 中返回 false。 */
    public static boolean owns(String self, String key, Collection<String> members) {
        return self != null && !self.isEmpty() && self.equals(owner(key, members));
    }

    /** kind 类工作第 shard 片的归属键。 */
    public static String shardKey(String kind, int shard) {
        return kind + ":" + shard;
    }

    /** 实体 id 所属片号（与 SQL {@code MOD(column, 64)} 同算法，无符号取模）。 */
    public static int shardOf(long entityId) {
        return (int) Long.remainderUnsigned(entityId, SHARDS);
    }

    /** SQL WHERE 过滤片段与对应绑定参数。 */
    public record SqlFilter(String sql, List<Object> args) {
        public static final SqlFilter ALL = new SqlFilter("1=1", List.of());
        public static final SqlFilter NONE = new SqlFilter("1=0", List.of());

        public SqlFilter {
            sql = (sql == null || sql.isEmpty()) ? "1=1" : sql;
            args = args == null ? List.of() : List.copyOf(args);
        }

        public boolean isAll() {
            return "1=1".equals(sql) && args.isEmpty();
        }

        public boolean isNone() {
            return "1=0".equals(sql);
        }

        /** 条件写在 WHERE 最前的语句的全部实参：本条件的在前，语句其余的在后。 */
        public Object[] argsThen(Object... rest) {
            return Stream.concat(args.stream(), Arrays.stream(rest)).toArray();
        }

        /**
         * 扫 {@code table} 的语句写在 FROM（或 UPDATE、DELETE FROM）后面的来源：只读本副本负责的分区，别名接在返回值后面。
         * 归属仍只由 {@link #sql()} 决定、条件照写；这里只为少读：TiDB 从等值与 IN 推分区、不从 MOD 推，不写就把 64 个分区各读一遍。
         * 分区号 = 片号的前提是条件取模的列就是分区列，对不上时照片号列分区会漏行（而且只在 TiDB 上漏），所以读整张表。
         *
         * @param partitioned 库里这张表是否真的分了区（TiDB 才有；MySQL、H2 为 false）
         */
        public String from(String table, String partitionColumn, boolean partitioned) {
            Matcher modulo = MODULO.matcher(sql);
            if (!partitioned || !modulo.find() || !modulo.group(1).equals(partitionColumn)) {
                return table;
            }
            return args.stream().map(shard -> "p" + shard).collect(Collectors.joining(",", table + " PARTITION (", ")"));
        }
    }

    /** {@link #sqlFilter} 拼出的条件；捕获取模的列，去掉表别名。 */
    private static final Pattern MODULO = Pattern.compile("^MOD\\((?:\\w+\\.)?(\\w+)," + SHARDS + "\\) IN\\(");

    /**
     * 构造放在 {@code LIMIT} 之前的 SQL 分片过滤条件：全部 64 片返回 {@link SqlFilter#ALL}，
     * 0 片返回 {@link SqlFilter#NONE}，其余返回 {@code MOD(<column>,64) IN(?,?,...)}。
     */
    public static SqlFilter sqlFilter(Predicate<String> owns, String kind, String column) {
        Objects.requireNonNull(column, "column");
        List<Object> shards = ownedShards(owns, kind);
        if (shards.size() == SHARDS) {
            return SqlFilter.ALL;
        }
        return in("MOD(" + column + "," + SHARDS + ")", shards);
    }

    /**
     * 存着片号的列的条件 {@code <shardColumn> IN(?,…)}，给「片号列打头的索引」用：表里存一列片号（建行时写 {@link #shardOf}），
     * 索引把它放最前，「取值少的列 + 时间」的写入末尾就从一个变成 64 个。与 {@link #sqlFilter} 的差别：全部片都归本副本时照样
     * 逐个列出 64 个片号（省掉的话索引首列没有等值，整条索引用不上）；条件是索引边界，别的副本的片根本不读。
     */
    public static SqlFilter shardColumnFilter(Predicate<String> owns, String kind, String shardColumn) {
        Objects.requireNonNull(shardColumn, "shardColumn");
        return in(shardColumn, ownedShards(owns, kind));
    }

    /** 列出全部片号的片号列条件：不按片分工、但同样要走片号列打头的索引的读用（看整张表的保险读、人工处置的列表）。 */
    public static SqlFilter allShardsColumnFilter(String shardColumn) {
        return shardColumnFilter(null, "", shardColumn);
    }

    /**
     * 全部片号从随机一片起排成一圈的片号列条件，在 63 → 0 处断开成片号各自升序的至多两段。给不按片分工的到点扫描用：
     * 依次拿每段配 {@code ORDER BY <片号列>,… LIMIT <还差的行数>}，取满就停。
     *
     * <p>不给全部片按时刻排总序：要排就得把到点的行全读出来再取前几行，而积压时正是最不该多读的时候。起点随机，
     * 各副本同一拍不去抢同一批行；固定从第 0 片起的话，积压时排在后面的片永远轮不到。
     * 片号逐个列出而不用 BETWEEN：范围条件之后的列用不上索引边界，会把整段片都读进来再过滤。
     */
    public static List<SqlFilter> shardColumnRing(String shardColumn) {
        return shardColumnRing(shardColumn, ThreadLocalRandom.current().nextInt(SHARDS));
    }

    static List<SqlFilter> shardColumnRing(String shardColumn, int first) {
        Objects.requireNonNull(shardColumn, "shardColumn");
        List<Object> all = ownedShards(null, "");
        SqlFilter head = in(shardColumn, all.subList(first, SHARDS));
        return first == 0 ? List.of(head) : List.of(head, in(shardColumn, all.subList(0, first)));
    }

    private static List<Object> ownedShards(Predicate<String> owns, String kind) {
        Objects.requireNonNull(kind, "kind");
        List<Object> shards = new ArrayList<>(SHARDS);
        for (int s = 0; s < SHARDS; s++) {
            if (owns == null || owns.test(shardKey(kind, s))) {
                shards.add(s);
            }
        }
        return shards;
    }

    private static SqlFilter in(String expression, List<Object> shards) {
        return shards.isEmpty() ? SqlFilter.NONE
                : new SqlFilter(expression + " IN(" + String.join(",", Collections.nCopies(shards.size(), "?")) + ")", shards);
    }

    /**
     * 一类后台工作的活跃 stable 成员表快照（canary 不纳入成员表，防未跑后台的灰度副本占片）。
     * 读路径无锁、线程安全。
     */
    public static final class Membership {
        private final long staleAfterMs;
        private final LongSupplier clockMs;
        private final AtomicReference<String> self = new AtomicReference<>("");
        private final AtomicReference<List<String>> members = new AtomicReference<>();
        private final AtomicLong listedAtMs = new AtomicLong();
        private volatile boolean ownsNothing;

        public Membership() {
            this(DEFAULT_STALE_AFTER_MS, System::currentTimeMillis);
        }

        public Membership(long staleAfterMs, LongSupplier clockMs) {
            this.staleAfterMs = staleAfterMs;
            this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        }

        public void setSelf(String nodeUuid) {
            self.set(nodeUuid == null ? "" : nodeUuid.strip());
        }

        public String selfId() {
            return self.get();
        }

        /** 本副本不承担任何分工（金丝雀副本），成员表为空或过期时也不回落成全做。 */
        public void ownNothing() {
            ownsNothing = true;
        }

        /** 更新活跃 stable 成员表（自动去重升序）；canary 由调用方过滤不入表。 */
        public void updateMembers(Collection<String> stableNodeUuids) {
            TreeSet<String> sorted = new TreeSet<>();
            if (stableNodeUuids != null) {
                for (String id : stableNodeUuids) {
                    if (id != null && !id.isBlank()) {
                        sorted.add(id.strip());
                    }
                }
            }
            members.set(List.copyOf(sorted));
            listedAtMs.set(clockMs.getAsLong());
        }

        /** 返回当前未过期的成员列表；未读到或已过期返回空列表。 */
        public List<String> members() {
            List<String> cur = members.get();
            if (cur == null) {
                return List.of();
            }
            if (staleAfterMs >= 0 && clockMs.getAsLong() - listedAtMs.get() > staleAfterMs) {
                return List.of();
            }
            return cur;
        }

        /** 成员表非空且未过期时返回 true（晚做一轮无妨的活，未就绪时整轮跳过，免得各副本都把全量做一遍；如收件箱清空到期载荷）。 */
        public boolean hasActiveMembers() {
            return !members().isEmpty();
        }

        /** 本副本是否已在当前活跃成员表中注册（canary 不入表故恒返回 false）。 */
        public boolean isSelfRegistered() {
            String s = self.get();
            return !s.isEmpty() && members().contains(s);
        }

        /** 成员表为空或已过期 -> true（全片保活）；本副本不在非空表内 -> false；否则按 HRW 判。 */
        public boolean owns(String key) {
            if (ownsNothing) {
                return false;
            }
            List<String> cur = members();
            if (cur.isEmpty()) {
                return true;
            }
            return WorkShard.owns(self.get(), key, cur);
        }

        /** 返回本副本对 kind 负责的片数（0..64），供缺片告警（各副本求和应等于 64）暴露指标。 */
        public int ownedCount(String kind) {
            int count = 0;
            for (int s = 0; s < SHARDS; s++) {
                if (owns(WorkShard.shardKey(kind, s))) {
                    count++;
                }
            }
            return count;
        }

        public SqlFilter sqlFilter(String kind, String column) {
            return WorkShard.sqlFilter(this::owns, kind, column);
        }

        public SqlFilter shardColumnFilter(String kind, String shardColumn) {
            return WorkShard.shardColumnFilter(this::owns, kind, shardColumn);
        }
    }
}
