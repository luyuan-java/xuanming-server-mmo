package com.game.data.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** fresh-schema 的脚本解析：TiDB 布局写在注释里，剥掉或放行错都会悄悄建出上线后改不了的坏表。 */
class FreshSchemaStatementsTest {

    @Test
    void 正式建表脚本的聚簇与分区注释原样保留_说明注释剥掉() throws Exception {
        String script;
        try (var in = FreshSchemaStatementsTest.class.getResourceAsStream("/db/game-route-authority-schema.sql")) {
            script = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        List<String> statements = InitializeRouteAuthority.ddlStatements(script);
        assertThat(statements).hasSize(9).allSatisfy(sql -> assertThat(sql).startsWith("CREATE TABLE").doesNotContain("--")
                .contains(") /*T![clustered_index] CLUSTERED */"));
        assertThat(statements).filteredOn(sql -> sql.contains("PARTITION BY")).singleElement().asString()
                .startsWith("CREATE TABLE writer_slot").endsWith("/*T! PARTITION BY HASH(slot) PARTITIONS 64 */");
    }

    @Test
    void 没审过的可执行注释一律拒绝() {
        for (String comment : List.of("/*T! SHARD_ROW_ID_BITS=4 */", "/*T! PARTITION BY HASH(slot) PARTITIONS 16 */",
                "/*T![clustered_index] NONCLUSTERED */", "/*T! PARTITION BY HASH(slot)", "/*!40101 SET x=1 */", "/*+ hint */")) {
            assertThatThrownBy(() -> InitializeRouteAuthority.ddlStatements("CREATE TABLE t(a INT PRIMARY KEY) " + comment + ";"))
                    .as(comment).isInstanceOf(SQLException.class);
        }
    }
}
