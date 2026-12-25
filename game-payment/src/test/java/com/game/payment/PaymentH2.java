package com.game.payment;

import com.game.pbmysql.SchemaMigration;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 支付用例的数据库：每次一个新的 H2（MySQL 模式），按生产的建表脚本建表。 */
public final class PaymentH2 {

    private PaymentH2() {
    }

    /** 生产的建表脚本，去掉注释行。 */
    public static String schema() throws IOException {
        try (InputStream in = PaymentH2.class.getResourceAsStream("/db/payment-authority.sql")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^--.*$", "");
        }
    }

    public static DataSource open() throws IOException, SQLException {
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:h2:mem:pay_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            for (String statement : schema().split(";")) {
                if (!statement.isBlank()) {
                    st.execute(statement.strip());
                }
            }
        }
        SchemaMigration.verify("game-payment", ds, List.of(), PaymentConfiguration.TABLES);
        return ds;
    }
}
