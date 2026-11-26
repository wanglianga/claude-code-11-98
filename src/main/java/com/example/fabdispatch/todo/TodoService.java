package com.example.fabdispatch.todo;

import com.example.fabdispatch.common.Ids;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

@Service
public class TodoService {

    private final JdbcTemplate jdbc;
    private final Ids ids;

    public TodoService(JdbcTemplate jdbc, Ids ids) {
        this.jdbc = jdbc;
        this.ids = ids;
    }

    /**
     * 冲突/异常发生时，外层事务通常会回滚；用 REQUIRES_NEW 独立提交待办，
     * 保证“操作被拒绝但异常待办留痕”。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public String record(String type, String severity, String title, String detail,
                         String refType, String refNo) {
        String todoNo = ids.next("TODO");
        jdbc.update("INSERT INTO exception_todo(todo_no, type, severity, title, detail, ref_type, ref_no) " +
                        "VALUES (?,?,?,?,?,?,?)",
                todoNo, type, severity == null ? "ERROR" : severity, title,
                detail == null ? null : abbreviate(detail, 1900), refType, refNo);
        return todoNo;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void resolveOpenByRef(String refType, String refNo, String resolvedBy, String note) {
        jdbc.update("UPDATE exception_todo SET status='RESOLVED', resolved_at=now(), " +
                        "resolved_by=?, resolution_note=? " +
                        "WHERE ref_type=? AND ref_no=? AND status='OPEN'",
                resolvedBy, note, refType, refNo);
    }

    public List<Map<String, Object>> list(String status) {
        String cols = "todo_no AS \"todoNo\", type, severity, title, detail, " +
                "ref_type AS \"refType\", ref_no AS \"refNo\", status, " +
                "created_at AS \"createdAt\", resolved_at AS \"resolvedAt\", " +
                "resolved_by AS \"resolvedBy\", resolution_note AS \"resolutionNote\"";
        if (status == null || status.isBlank() || "ALL".equalsIgnoreCase(status)) {
            return jdbc.queryForList("SELECT " + cols + " FROM exception_todo ORDER BY id DESC LIMIT 200");
        }
        return jdbc.queryForList(
                "SELECT " + cols + " FROM exception_todo WHERE status=? ORDER BY id DESC LIMIT 200",
                status.toUpperCase());
    }

    @Transactional
    public Map<String, Object> resolve(String todoNo, String by, String note) {
        int n = jdbc.update("UPDATE exception_todo SET status='RESOLVED', resolved_at=now(), " +
                        "resolved_by=?, resolution_note=? WHERE todo_no=? AND status='OPEN'",
                by, note, todoNo);
        if (n == 0) {
            throw com.example.fabdispatch.common.ApiException.badRequest("TODO_NOT_OPEN",
                    "待办不存在或已处理: " + todoNo);
        }
        return jdbc.queryForMap("SELECT * FROM exception_todo WHERE todo_no=?", todoNo);
    }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
