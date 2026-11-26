package com.example.fabdispatch.common;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * JdbcTemplate queryForList 默认把 timestamptz 映射成 java.sql.Timestamp，
 * 而 RowMapper 显式 getObject(col, OffsetDateTime.class) 才得到 OffsetDateTime。
 * 所有从 Map 中取时间字段的强转统一走这里；比较均基于 instant，偏移不影响正确性。
 */
public final class Times {

    private Times() {
    }

    public static OffsetDateTime odt(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof OffsetDateTime z) {
            return z;
        }
        if (o instanceof Timestamp t) {
            return t.toInstant().atOffset(ZoneOffset.UTC);
        }
        if (o instanceof java.util.Date d) {
            return d.toInstant().atOffset(ZoneOffset.UTC);
        }
        if (o instanceof LocalDateTime ldt) {
            return ldt.atOffset(ZoneOffset.UTC);
        }
        if (o instanceof String s) {
            return OffsetDateTime.parse(s);
        }
        throw new IllegalArgumentException("无法转换为 OffsetDateTime: " + o.getClass());
    }
}
