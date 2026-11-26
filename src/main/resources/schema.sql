-- ============================================================================
-- 晶圆批次派工与开炉执行服务 - PostgreSQL 14+ schema
-- 所有时间列使用 timestamptz，接口一律 ISO-8601（可带偏移，支持跨日窗口）。
-- 并发安全不依赖 btree_gist（部分发行版未附带），而由：
--   1) furnace / lot 行级 SELECT ... FOR UPDATE
--   2) 事务内时间区间重叠校验
--   3) 活跃批次绑定的部分唯一索引
-- 共同保证。
-- ============================================================================

-- 业务单号统一序列（前缀在应用层拼接）
CREATE SEQUENCE IF NOT EXISTS biz_no_seq START 1000;

-- ----------------------------------------------------------------------------
-- 账号 / 会话（轻量 Token，角色：SCHEDULER / EQUIPMENT / QUALITY / ADMIN）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS app_user (
    id            BIGSERIAL PRIMARY KEY,
    username      VARCHAR(64)  NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    display_name  VARCHAR(128) NOT NULL,
    role          VARCHAR(32)  NOT NULL,
    actor_no      VARCHAR(64)  NOT NULL UNIQUE,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS user_session (
    token        VARCHAR(128) PRIMARY KEY,
    username     VARCHAR(64) NOT NULL,
    display_name VARCHAR(128),
    role         VARCHAR(32) NOT NULL,
    actor_no     VARCHAR(64) NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at   TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_session_expires ON user_session (expires_at);

-- ----------------------------------------------------------------------------
-- 配方 / 炉管 / 炉管支持配方 / 设备
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS recipe (
    id               BIGSERIAL PRIMARY KEY,
    recipe_code      VARCHAR(64)  NOT NULL UNIQUE,
    name             VARCHAR(128) NOT NULL,
    duration_minutes INTEGER      NOT NULL CHECK (duration_minutes > 0),
    description      VARCHAR(500),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS furnace (
    id               BIGSERIAL PRIMARY KEY,
    furnace_no       VARCHAR(64)  NOT NULL UNIQUE,
    name             VARCHAR(128) NOT NULL,
    capacity_wafers  INTEGER      NOT NULL CHECK (capacity_wafers > 0),
    enabled          BOOLEAN      NOT NULL DEFAULT TRUE,
    -- 资格版本：维护窗等“炉管侧资格”每次变化 +1，用于旧确认指令失效判定
    qual_version     BIGINT       NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS furnace_recipe (
    furnace_id BIGINT NOT NULL REFERENCES furnace (id),
    recipe_id  BIGINT NOT NULL REFERENCES recipe (id),
    PRIMARY KEY (furnace_id, recipe_id)
);

CREATE TABLE IF NOT EXISTS equipment (
    id           BIGSERIAL PRIMARY KEY,
    equipment_no VARCHAR(64)  NOT NULL UNIQUE,
    name         VARCHAR(128) NOT NULL,
    furnace_id   BIGINT       REFERENCES furnace (id),
    enabled      BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ----------------------------------------------------------------------------
-- 生产订单 / 工艺路线 / 工序
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS production_order (
    id           BIGSERIAL PRIMARY KEY,
    order_no     VARCHAR(64)  NOT NULL UNIQUE,
    product_code VARCHAR(64)  NOT NULL,
    product_name VARCHAR(255),
    total_wafers INTEGER      NOT NULL DEFAULT 0,
    -- RELEASED / IN_PROGRESS / COMPLETED
    status       VARCHAR(24)  NOT NULL DEFAULT 'RELEASED',
    due_at       TIMESTAMPTZ,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS route (
    id           BIGSERIAL PRIMARY KEY,
    route_no     VARCHAR(64)  NOT NULL UNIQUE,
    product_code VARCHAR(64),
    name         VARCHAR(255) NOT NULL,
    version      INTEGER      NOT NULL DEFAULT 1,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS route_step (
    id                   BIGSERIAL PRIMARY KEY,
    route_id             BIGINT       NOT NULL REFERENCES route (id),
    seq                  INTEGER      NOT NULL,
    step_code            VARCHAR(64)  NOT NULL,
    step_name            VARCHAR(128) NOT NULL,
    -- 该工序要求的炉管配方；派工合炉以相同配方为前提
    required_recipe_code VARCHAR(64),
    -- 从上工序实际结束到本工序最晚实际开工允许的等候时长（分钟）
    wait_limit_minutes   INTEGER      NOT NULL DEFAULT 1440,
    UNIQUE (route_id, seq)
);

-- ----------------------------------------------------------------------------
-- 批次（晶圆批 / Lot）
--   prev_actual_end_at + wait_limit_minutes => 当前工序最晚实际开工时刻
--   dispatch_status 与 quality_state 是两条互相独立的状态轴
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS lot (
    id                   BIGSERIAL PRIMARY KEY,
    lot_no               VARCHAR(64)  NOT NULL UNIQUE,
    order_id             BIGINT       REFERENCES production_order (id),
    route_id             BIGINT       REFERENCES route (id),
    wafer_count          INTEGER      NOT NULL CHECK (wafer_count > 0),
    current_step_seq     INTEGER      NOT NULL,
    -- 前序实际结束时刻；首工序取就绪/释放时刻
    prev_actual_end_at   TIMESTAMPTZ  NOT NULL,
    -- 当前工序允许等候时长（分钟）
    wait_limit_minutes   INTEGER      NOT NULL,
    -- READY / CONFIRMED / IN_RUN / PAUSED_HELD / COMPLETED / SCRAPPED
    dispatch_status      VARCHAR(24)  NOT NULL DEFAULT 'READY',
    -- OK / FROZEN（质量冻结是独立状态，不覆盖派工状态）
    quality_state        VARCHAR(16)  NOT NULL DEFAULT 'OK',
    qual_version         BIGINT       NOT NULL DEFAULT 0,
    open_hold_count      INTEGER      NOT NULL DEFAULT 0,
    rework_count         INTEGER      NOT NULL DEFAULT 0,
    completed_at         TIMESTAMPTZ,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_lot_dispatch_status ON lot (dispatch_status);
CREATE INDEX IF NOT EXISTS idx_lot_order ON lot (order_id);

-- ----------------------------------------------------------------------------
-- 批次工序履历：每次“进入工序”（含同名返工）都新建一行，history_no 独立
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS lot_history (
    id                  BIGSERIAL PRIMARY KEY,
    history_no          VARCHAR(40)  NOT NULL UNIQUE,
    lot_id              BIGINT       NOT NULL REFERENCES lot (id),
    attempt_no          INTEGER      NOT NULL DEFAULT 1,
    step_seq            INTEGER      NOT NULL,
    step_code           VARCHAR(64),
    step_name           VARCHAR(128) NOT NULL,
    rework              BOOLEAN      NOT NULL DEFAULT FALSE,
    -- ENTERED / IN_PROCESS / COMPLETED
    status              VARCHAR(24)  NOT NULL,
    furnace_run_no      VARCHAR(64),
    planned_start_at    TIMESTAMPTZ,
    actual_start_at     TIMESTAMPTZ,
    actual_end_at       TIMESTAMPTZ,
    start_receipt_no    VARCHAR(80),
    complete_receipt_no VARCHAR(80),
    result_note         VARCHAR(500),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_lot_history_lot ON lot_history (lot_id, id);

-- ----------------------------------------------------------------------------
-- 炉次（Furnace Run）：一次确认/执行的一炉
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS furnace_run (
    id                   BIGSERIAL PRIMARY KEY,
    run_no               VARCHAR(64)  NOT NULL UNIQUE,
    furnace_id           BIGINT       NOT NULL REFERENCES furnace (id),
    recipe_code          VARCHAR(64)  NOT NULL,
    planned_start        TIMESTAMPTZ  NOT NULL,
    planned_end          TIMESTAMPTZ  NOT NULL,
    actual_start         TIMESTAMPTZ,
    actual_end           TIMESTAMPTZ,
    -- CONFIRMED / CLAIMED / RUNNING / COMPLETED / CANCELLED / RESCHEDULED / INVALIDATED
    status               VARCHAR(24)  NOT NULL,
    -- IMMEDIATE / WAIT_COMPATIBLE / MANUAL
    strategy             VARCHAR(32),
    scheduler_actor_no   VARCHAR(64),
    scheduler_name       VARCHAR(128),
    confirmed_at         TIMESTAMPTZ,
    equipment_id         BIGINT       REFERENCES equipment (id),
    equipment_no         VARCHAR(64),
    claimed_by           VARCHAR(128),
    claimed_at           TIMESTAMPTZ,
    started_by           VARCHAR(128),
    start_receipt_no     VARCHAR(80)  UNIQUE,
    started_at           TIMESTAMPTZ,
    completed_by         VARCHAR(128),
    complete_receipt_no  VARCHAR(80)  UNIQUE,
    completed_at         TIMESTAMPTZ,
    -- 确认时刻的资格指纹；开工前任一资格变化 => 指纹不符 => 拒绝旧指令
    qual_token           VARCHAR(128),
    replaced_by_run_no   VARCHAR(64),
    invalid_reason       VARCHAR(1000),
    note                 VARCHAR(500),
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    version              BIGINT       NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_run_furnace ON furnace_run (furnace_id, planned_start);
CREATE INDEX IF NOT EXISTS idx_run_status ON furnace_run (status);

-- ----------------------------------------------------------------------------
-- 炉次-批次组成
-- binding_active=TRUE 表示该批次仍被这一炉占用（已确认/在炉/暂停在炉）。
-- 部分唯一索引从数据库层杜绝“一个批次同时装进两炉”。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS furnace_run_lot (
    id                 BIGSERIAL PRIMARY KEY,
    run_id             BIGINT       NOT NULL REFERENCES furnace_run (id),
    lot_id             BIGINT       NOT NULL REFERENCES lot (id),
    wafer_count        INTEGER      NOT NULL,
    lot_deadline       TIMESTAMPTZ  NOT NULL,
    -- 相对计划开工还剩多少等候余量（分钟，deadline - planned_start）
    wait_margin_minutes BIGINT      NOT NULL,
    -- BOUND / PROCESSING / PAUSED_HELD / COMPLETED / RELEASED
    status             VARCHAR(24)  NOT NULL,
    -- 质量处置决定：RELEASE / CONCESSION / REWORK / SCRAP
    disposition        VARCHAR(24),
    binding_active     BOOLEAN      NOT NULL DEFAULT TRUE,
    UNIQUE (run_id, lot_id)
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_active_lot_binding
    ON furnace_run_lot (lot_id) WHERE binding_active;
CREATE INDEX IF NOT EXISTS idx_run_lot_lot ON furnace_run_lot (lot_id);

-- ----------------------------------------------------------------------------
-- 机台维护窗（独立状态：SCHEDULED / IN_PROGRESS / COMPLETED / CANCELLED）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS maintenance_window (
    id          BIGSERIAL PRIMARY KEY,
    maint_no    VARCHAR(64)  NOT NULL UNIQUE,
    furnace_id  BIGINT       NOT NULL REFERENCES furnace (id),
    start_at    TIMESTAMPTZ  NOT NULL,
    end_at      TIMESTAMPTZ  NOT NULL,
    reason      VARCHAR(500),
    status      VARCHAR(24)  NOT NULL DEFAULT 'SCHEDULED',
    created_by  VARCHAR(128),
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_maint_furnace_time
    ON maintenance_window (furnace_id, start_at);

-- ----------------------------------------------------------------------------
-- 质量处置单：冻结（开工前）/ 炉内暂停（运行中），独立状态流
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS quality_hold (
    id               BIGSERIAL PRIMARY KEY,
    hold_no          VARCHAR(64)  NOT NULL UNIQUE,
    lot_id           BIGINT       NOT NULL REFERENCES lot (id),
    run_id           BIGINT       REFERENCES furnace_run (id),
    run_lot_id       BIGINT       REFERENCES furnace_run_lot (id),
    -- PRE_START_FREEZE / IN_RUN_PAUSE
    hold_type        VARCHAR(24)  NOT NULL,
    reason           VARCHAR(500) NOT NULL,
    -- OPEN / RESOLVED
    status           VARCHAR(16)  NOT NULL DEFAULT 'OPEN',
    -- RELEASE / CONCESSION / REWORK / SCRAP
    disposition      VARCHAR(24),
    created_by       VARCHAR(128),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    resolved_by      VARCHAR(128),
    resolved_at      TIMESTAMPTZ,
    resolution_note  VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_hold_lot ON quality_hold (lot_id, status);

-- ----------------------------------------------------------------------------
-- 异常待办（争抢冲突、重复装炉、旧指令失效、质量阻塞等）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS exception_todo (
    id              BIGSERIAL PRIMARY KEY,
    todo_no         VARCHAR(64)  NOT NULL UNIQUE,
    type            VARCHAR(48)  NOT NULL,
    severity        VARCHAR(16)  NOT NULL DEFAULT 'ERROR',
    title           VARCHAR(255) NOT NULL,
    detail          VARCHAR(2000),
    ref_type        VARCHAR(24),
    ref_no          VARCHAR(64),
    -- OPEN / RESOLVED
    status          VARCHAR(16)  NOT NULL DEFAULT 'OPEN',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    resolved_at     TIMESTAMPTZ,
    resolved_by     VARCHAR(128),
    resolution_note VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_todo_status ON exception_todo (status, created_at);

-- ----------------------------------------------------------------------------
-- 试排留痕（请求/结果 JSON 全量保存，便于解释与再确认）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS schedule_trial (
    id                 BIGSERIAL PRIMARY KEY,
    trial_no           VARCHAR(64)  NOT NULL UNIQUE,
    scheduler_actor_no VARCHAR(64),
    mode               VARCHAR(32),
    request_json       TEXT,
    result_json        TEXT,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ----------------------------------------------------------------------------
-- 人工改排记录（旧炉次 -> 新炉次，独立留痕）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS reschedule_record (
    id                BIGSERIAL PRIMARY KEY,
    change_no         VARCHAR(64)  NOT NULL UNIQUE,
    old_run_no        VARCHAR(64)  NOT NULL,
    new_run_no        VARCHAR(64),
    furnace_no        VARCHAR(64),
    change_detail     VARCHAR(2000),
    reason            VARCHAR(500),
    created_by        VARCHAR(128),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now()
);
