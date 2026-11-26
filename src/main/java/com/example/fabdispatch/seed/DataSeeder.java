package com.example.fabdispatch.seed;

import com.example.fabdispatch.auth.AuthService;
import com.example.fabdispatch.common.Ids;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/**
 * 首次启动写入虚构演示数据（幂等：已有 admin 账号则跳过）。
 */
@Component
public class DataSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DataSeeder.class);

    private final JdbcTemplate jdbc;
    private final AuthService authService;
    private final Ids ids;

    public DataSeeder(JdbcTemplate jdbc, AuthService authService, Ids ids) {
        this.jdbc = jdbc;
        this.authService = authService;
        this.ids = ids;
    }

    @Override
    public void run(String... args) {
        Long userCount = jdbc.queryForObject("SELECT count(*) FROM app_user", Long.class);
        if (userCount != null && userCount > 0) {
            log.info("种子数据已存在，跳过");
            return;
        }
        log.info("写入虚构种子数据 ...");

        // ---------------- 账号 ----------------
        createUser("scheduler", "scheduler123", "赵排程", "SCHEDULER", "ACT-SCHED");
        createUser("scheduler2", "scheduler123", "周调度", "SCHEDULER", "ACT-SCHED2");
        createUser("operator", "operator123", "钱炉管操作", "EQUIPMENT", "ACT-OP");
        createUser("quality", "quality123", "孙质量", "QUALITY", "ACT-QA");
        createUser("admin", "admin123", "系统管理员", "ADMIN", "ACT-ADMIN");

        // ---------------- 配方 ----------------
        recipe("OX20", "标准氧化配方", 20, "600℃ 干氧，标准 20 分钟炉次");
        recipe("ANN30", "退火配方", 30, "高温退火 30 分钟");
        recipe("DEP25", "CVD 沉积配方", 25, "氮化硅沉积 25 分钟");

        // ---------------- 炉管 + 支持配方 ----------------
        furnace("F-OX-25", "1号氧化炉管(25片)", 25, new String[]{"OX20"});
        furnace("F-OX-50", "3号氧化/退火炉管(50片)", 50, new String[]{"OX20", "ANN30"});
        furnace("F-ANN-75", "4号退火炉管(75片)", 75, new String[]{"ANN30"});
        furnace("F-DEP-50", "5号沉积炉管(50片)", 50, new String[]{"DEP25"});

        equipment("EQ-F-OX-25", "1号氧化炉操作终端", "F-OX-25");
        equipment("EQ-F-OX-50", "3号炉操作终端", "F-OX-50");
        equipment("EQ-F-ANN-75", "4号退火炉操作终端", "F-ANN-75");
        equipment("EQ-F-DEP-50", "5号沉积炉操作终端", "F-DEP-50");

        // ---------------- 工艺路线（含两个同名“氧化”工序，seq 不同） ----------------
        long routeId = createRoute("RT-LOGIC-01", "P-LOGIC-A", "逻辑芯片标准路线",
                new Object[][]{
                        {10, "OP-OX1", "氧化", "OX20", 480},
                        {20, "OP-ANN", "退火", "ANN30", 240},
                        {30, "OP-OX2", "氧化", "OX20", 240},
                });

        // ---------------- 小样例订单：A/B 各 10 片 ----------------
        long sampleOrder = createOrder("MO-SAMPLE-01", "P-LOGIC-A", "示例逻辑芯片(合炉样例)", 20);
        OffsetDateTime d0900 = OffsetDateTime.parse("2026-11-27T09:00:00+08:00");
        OffsetDateTime d0906 = OffsetDateTime.parse("2026-11-27T09:06:00+08:00");
        createLotWithHistory("LOT-A", sampleOrder, routeId, 10, 10, d0900, 8);
        createLotWithHistory("LOT-B", sampleOrder, routeId, 10, 10, d0906, 14);

        // ---------------- 跨日等候窗口样例 ----------------
        long nightOrder = createOrder("MO-NIGHT-01", "P-LOGIC-A", "跨日窗口样例订单", 20);
        createLotWithHistory("LOT-N1", nightOrder, routeId, 10, 10,
                OffsetDateTime.parse("2026-11-27T23:50:00+08:00"), 30);
        createLotWithHistory("LOT-N2", nightOrder, routeId, 10, 10,
                OffsetDateTime.parse("2026-11-27T23:58:00+08:00"), 40);

        // ---------------- 可手动走全流程的正常批次 ----------------
        long demoOrder = createOrder("MO-DEMO-01", "P-LOGIC-A", "全流程演示订单", 5);
        createLotWithHistory("LOT-DEMO-1", demoOrder, routeId, 5, 10,
                OffsetDateTime.parse("2026-11-27T08:30:00+08:00"), 120);

        // ---------------- 质量冻结样例 ----------------
        long qOrder = createOrder("MO-QA-01", "P-LOGIC-A", "质量冻结样例订单", 10);
        OffsetDateTime qReady = OffsetDateTime.parse("2026-11-27T10:00:00+08:00");
        long qLotId = createLotWithHistory("LOT-QA-FROZEN", qOrder, routeId, 10, 10, qReady, 60);
        jdbc.update("UPDATE lot SET quality_state='FROZEN', open_hold_count=1, qual_version=qual_version+1 WHERE id=?",
                qLotId);
        String holdNo = ids.next("QH");
        jdbc.update("INSERT INTO quality_hold(hold_no, lot_id, hold_type, reason, status, created_by) " +
                        "VALUES (?,?, 'PRE_START_FREEZE', ?, 'OPEN', '孙质量')",
                holdNo, qLotId, "来料晶圆圆周缺陷抽检异常，冻结待判");

        // ---------------- 维护窗样例 ----------------
        Long foxb = jdbc.queryForObject("SELECT id FROM furnace WHERE furnace_no='F-OX-25'", Long.class);
        String mtNo = ids.next("MT");
        jdbc.update("INSERT INTO maintenance_window(maint_no, furnace_id, start_at, end_at, reason, status, created_by) " +
                        "VALUES (?,?,?,?,?, 'SCHEDULED', 'ACT-ADMIN')",
                mtNo, foxb,
                OffsetDateTime.parse("2026-11-27T12:00:00+08:00"),
                OffsetDateTime.parse("2026-11-27T13:00:00+08:00"),
                "季度保养：更换密封圈、温控校准");

        log.info("种子数据完成。测试账号 scheduler/operator/quality/admin，密码均为 <角色>123");
    }

    private void createUser(String username, String rawPwd, String displayName, String role, String actorNo) {
        jdbc.update("INSERT INTO app_user(username, password_hash, display_name, role, actor_no) VALUES (?,?,?,?,?)",
                username, authService.encode(rawPwd), displayName, role, actorNo);
    }

    private void recipe(String code, String name, int duration, String desc) {
        jdbc.update("INSERT INTO recipe(recipe_code, name, duration_minutes, description) VALUES (?,?,?,?)",
                code, name, duration, desc);
    }

    private void furnace(String no, String name, int capacity, String[] recipes) {
        Long id = jdbc.queryForObject(
                "INSERT INTO furnace(furnace_no, name, capacity_wafers) VALUES (?,?,?) RETURNING id",
                Long.class, no, name, capacity);
        for (String rc : recipes) {
            jdbc.update("INSERT INTO furnace_recipe(furnace_id, recipe_id) " +
                            "SELECT ?, id FROM recipe WHERE recipe_code=?", id, rc);
        }
    }

    private void equipment(String no, String name, String furnaceNo) {
        jdbc.update("INSERT INTO equipment(equipment_no, name, furnace_id) " +
                        "SELECT ?, ?, id FROM furnace WHERE furnace_no=?", no, name, furnaceNo);
    }

    private long createOrder(String no, String product, String name, int wafers) {
        return jdbc.queryForObject(
                "INSERT INTO production_order(order_no, product_code, product_name, total_wafers) " +
                        "VALUES (?,?,?,?) RETURNING id",
                Long.class, no, product, name, wafers);
    }

    private long createRoute(String no, String product, String name, Object[][] steps) {
        Long routeId = jdbc.queryForObject(
                "INSERT INTO route(route_no, product_code, name) VALUES (?,?,?) RETURNING id",
                Long.class, no, product, name);
        for (Object[] s : steps) {
            jdbc.update("INSERT INTO route_step(route_id, seq, step_code, step_name, required_recipe_code, wait_limit_minutes) " +
                            "VALUES (?,?,?,?,?,?)",
                    routeId, s[0], s[1], s[2], s[3], s[4]);
        }
        return routeId;
    }

    private long createLotWithHistory(String lotNo, long orderId, long routeId, int wafers,
                                      int stepSeq, OffsetDateTime prevEnd, int waitMinutes) {
        Long lotId = jdbc.queryForObject(
                "INSERT INTO lot(lot_no, order_id, route_id, wafer_count, current_step_seq, " +
                        "prev_actual_end_at, wait_limit_minutes) VALUES (?,?,?,?,?,?,?) RETURNING id",
                Long.class, lotNo, orderId, routeId, wafers, stepSeq, prevEnd, waitMinutes);

        var step = jdbc.queryForMap("SELECT step_code, step_name FROM route_step WHERE route_id=? AND seq=?",
                routeId, stepSeq);
        String historyNo = ids.next("HIS");
        jdbc.update("INSERT INTO lot_history(history_no, lot_id, attempt_no, step_seq, step_code, step_name, " +
                        "rework, status) VALUES (?, ?, 1, ?, ?, ?, FALSE, 'ENTERED')",
                historyNo, lotId, stepSeq, step.get("step_code"), step.get("step_name"));
        return lotId;
    }
}
