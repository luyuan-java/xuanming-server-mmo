package com.game.mail;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.workshard.WorkShard;
import com.game.discovery.sql.AuthorityIds;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 邮件号源 {@link AuthorityIds}：按段领、进程内发，发出去的号打散。 */
class MailIdSourceTest {

    @Test
    void 两个副本各领各的段_号不重复_计数行一段只改一次_号散在全部64片() throws Exception {
        try (var db = new MailH2()) {
            var first = new AuthorityIds(db.jdbc, "mail_id_sequence");
            var second = new AuthorityIds(db.jdbc, "mail_id_sequence");
            Set<Long> issued = new HashSet<>();
            for (int i = 0; i < 3_000; i++) {
                assertThat(issued.add(first.next(MailH2.budget()))).isTrue();
                assertThat(issued.add(second.next(MailH2.budget()))).isTrue();
            }

            assertThat(db.count("SELECT next_value FROM mail_id_sequence WHERE sequence_key=1"))
                    .as("一段 1024 个，每个副本领了三段").isEqualTo(1 + 6 * 1024);
            assertThat(issued).allMatch(id -> id > 0);
            assertThat(issued).as("计数 1 与 1025（两个副本各自的第一个号）打散后的字面值，同 C++ / Go 的 MixID")
                    .contains(2558316640067307269L, 1056418047363918750L);
            assertThat(issued.stream().map(WorkShard::shardOf).distinct()).hasSize(64);
        }
    }
}
