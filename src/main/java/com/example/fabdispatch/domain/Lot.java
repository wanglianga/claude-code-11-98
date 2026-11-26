package com.example.fabdispatch.domain;

import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;

/**
 * 批次。deadline = 前序实际结束 + 允许等候时长，即当前工序最晚实际开工时刻。
 */
public record Lot(
        long id,
        String lotNo,
        Long orderId,
        Long routeId,
        int waferCount,
        int currentStepSeq,
        OffsetDateTime prevActualEndAt,
        int waitLimitMinutes,
        String dispatchStatus,
        String qualityState,
        long qualVersion,
        int openHoldCount,
        int reworkCount,
        OffsetDateTime completedAt
) {

    public OffsetDateTime deadline() {
        return prevActualEndAt.plusMinutes(waitLimitMinutes);
    }

    public boolean dispatchable() {
        return "READY".equals(dispatchStatus);
    }

    public static final RowMapper<Lot> MAPPER = new RowMapper<>() {
        @Override
        public Lot mapRow(ResultSet rs, int rowNum) throws SQLException {
            return new Lot(
                    rs.getLong("id"),
                    rs.getString("lot_no"),
                    (Long) rs.getObject("order_id"),
                    (Long) rs.getObject("route_id"),
                    rs.getInt("wafer_count"),
                    rs.getInt("current_step_seq"),
                    rs.getObject("prev_actual_end_at", OffsetDateTime.class),
                    rs.getInt("wait_limit_minutes"),
                    rs.getString("dispatch_status"),
                    rs.getString("quality_state"),
                    rs.getLong("qual_version"),
                    rs.getInt("open_hold_count"),
                    rs.getInt("rework_count"),
                    rs.getObject("completed_at", OffsetDateTime.class)
            );
        }
    };
}
