package com.game.pbmysql.testing;

import com.game.pbmysql.PbMysql;
import com.game.pbmysql.TableSchema;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 「TiDB 上按 ID 哈希分区」的表用的源码检查（只给单测用：读源码，不连库；Go 版 {@code workshardtest.CheckStatementsReadOnePartition}）。
 *
 * <p>TiDB 只从等值和 IN 推出该读哪个分区，别的条件（范围、MOD、别的列）会把全部分区各读一遍。所以碰分区表的每一条语句，要么每处都带
 * 分区列的等值条件，要么登记原因。放在主代码是因为各服务模块的测试都要用（同 {@code AuthoritySqlFixture}），生产代码不引用。
 */
public final class PartitionedStatements {

    /** 不归这里判的：引用别处写好的一条（在写它的地方判）；只读本副本那几片的；按主键读一行的（分区列必在主键里）。 */
    private static final Set<String> NOT_JUDGED = Set.of(SourceSql.CONSTANT, "findAllInShards", "findOneByPk", "findOneByPkForUpdate");

    private PartitionedStatements() {
    }

    /**
     * 扫仓库里所有 {@code game-*} 模块的主代码（别的服务直接读这些表也管得到）；从模块根跑，也就是 surefire 的工作目录。
     *
     * <p>两类语句不归这里管：插入（一行落哪个分区由值决定）；来源由 {@code WorkShard.SqlFilter.from} 拼的后台扫描（表名不直接跟在
     * FROM 后面）和 {@link PbMysql#findAllInShards}，它们只读本副本负责的分区。{@code PbMysql} 按行类读的其它方法只写条件，
     * 表名按登记补上再查。
     *
     * @param registries     这个服务登记的表；分区表与分区列从登记里取，以后新声明的自动管到
     * @param multiPartition 有意读多个分区的语句：语句里够认出它的一段（去掉反引号、空白并成一个空格）→ 原因
     * @param minStatements  至少该认出多少条碰分区表的语句；更少说明 SQL 的写法变了，这项检查已经不起作用
     * @return 问题，一条一句；空 = 通过
     */
    public static List<String> violations(List<PbMysql> registries, Map<String, String> multiPartition, int minStatements)
            throws IOException {
        return violations(Path.of(".."), registries, multiPartition, minStatements);
    }

    static List<String> violations(Path repository, List<PbMysql> registries, Map<String, String> multiPartition, int minStatements)
            throws IOException {
        Map<String, List<String>> tablesByColumn = new TreeMap<>();
        Map<String, String> tableByRowClass = new TreeMap<>();
        for (PbMysql registry : registries) {
            for (TableSchema table : registry.tables()) {
                if (!table.tidbPartitionColumn().isEmpty()) {
                    tablesByColumn.computeIfAbsent(table.tidbPartitionColumn(), column -> new ArrayList<>()).add(table.tableName());
                    tableByRowClass.put(table.prototype().getClass().getSimpleName(), table.tableName());
                }
            }
        }
        List<SourceSql.Statement> statements = SourceSql.read(repository, tableByRowClass).statements.stream()
                .filter(statement -> !NOT_JUDGED.contains(statement.via())).toList();
        List<String> problems = new ArrayList<>();
        Set<String> used = new HashSet<>();
        Set<SourceSql.Statement> recognized = new HashSet<>();
        tablesByColumn.forEach((column, tables) -> {
            Pattern tableUse = Pattern.compile("\\b(?:FROM|JOIN|UPDATE) (?:" + String.join("|", tables) + ")\\b");
            Pattern columnEquals = Pattern.compile("\\b" + column + " ?(?:=|IN ?\\()");
            for (SourceSql.Statement s : statements) {
                long uses = tableUse.matcher(s.text()).results().count();
                if (uses == 0) {
                    continue;
                }
                recognized.add(s);
                if (columnEquals.matcher(s.text()).results().count() >= uses) {
                    continue;
                }
                List<String> registered = multiPartition.keySet().stream().filter(s.text()::contains).toList();
                used.addAll(registered);
                if (registered.isEmpty()) {
                    problems.add(s.position() + ": statement on a hash-partitioned table lacks `" + column + " = ?` / `" + column
                            + " IN (...)` at every use and is not registered as a multi-partition read: " + s.text());
                }
            }
        });
        if (recognized.size() < minStatements) {
            problems.add("recognized only " + recognized.size() + " statement(s) on the partitioned tables, expected at least "
                    + minStatements + ": the way SQL is written has changed and this check no longer covers it");
        }
        multiPartition.forEach((fragment, reason) -> {
            if (!used.contains(fragment)) {
                problems.add("registered multi-partition statement is no longer in the source, remove the entry: \"" + fragment
                        + "\" (" + reason + ")");
            }
        });
        return problems;
    }
}
