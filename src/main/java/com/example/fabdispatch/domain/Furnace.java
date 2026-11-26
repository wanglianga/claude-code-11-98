package com.example.fabdispatch.domain;

import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.SQLException;

public record Furnace(
        long id,
        String furnaceNo,
        String name,
        int capacityWafers,
        boolean enabled,
        long qualVersion
) {

    public static final RowMapper<Furnace> MAPPER = new RowMapper<>() {
        @Override
        public Furnace mapRow(ResultSet rs, int rowNum) throws SQLException {
            return new Furnace(
                    rs.getLong("id"),
                    rs.getString("furnace_no"),
                    rs.getString("name"),
                    rs.getInt("capacity_wafers"),
                    rs.getBoolean("enabled"),
                    rs.getLong("qual_version")
            );
        }
    };
}
