package com.example.fabdispatch.common;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 业务单号生成：统一序列 + 前缀。
 */
@Component
public class Ids {

    private final JdbcTemplate jdbc;

    public Ids(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public String next(String prefix) {
        Long n = jdbc.queryForObject("SELECT nextval('biz_no_seq')", Long.class);
        return prefix + String.format("%06d", n);
    }
}
