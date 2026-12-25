package com.game.gm;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** 每次给一个建好流水两张表的内存库。 */
final class GmTestDatabase {

    private GmTestDatabase() {
    }

    static DataSource open() throws IOException {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:gm_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (InputStream in = GmTestDatabase.class.getResourceAsStream("/db/gm-schema.sql")) {
            JdbcTemplate jdbc = new JdbcTemplate(source);
            for (String statement : new String(in.readAllBytes(), StandardCharsets.UTF_8).split(";")) {
                if (!statement.isBlank()) {
                    jdbc.execute(statement.strip());
                }
            }
        }
        return source;
    }
}
