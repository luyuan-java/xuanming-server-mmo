package com.game.data.tools;

import com.google.protobuf.ByteString;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** 用例读写者名册的行数：{@code writer_slot} 应当恒为 ACTIVE 写者数 × 64。 */
final class WriterSlotRows {

    private WriterSlotRows() {
    }

    static long activeWriters(Connection c, String schema) throws SQLException {
        return count(c, "`" + schema + "`.writer_registry WHERE state=1", null);
    }

    static long slots(Connection c, String schema) throws SQLException {
        return count(c, "`" + schema + "`.writer_slot", null);
    }

    static long slotsOf(Connection c, String schema, ByteString writerKey) throws SQLException {
        return count(c, "`" + schema + "`.writer_slot WHERE writer_key=?", writerKey);
    }

    private static long count(Connection c, String from, ByteString key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM " + from)) {
            if (key != null) {
                ps.setBytes(1, key.toByteArray());
            }
            try (ResultSet r = ps.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }
}
