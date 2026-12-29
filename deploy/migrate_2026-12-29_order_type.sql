-- ============================================================
-- 线上数据库升级脚本（旧结构 -> 新结构）
-- 执行前请先停程序并备份 gx_order.db
-- 执行方式: sqlite3 gx_order.db < deploy/migrate_2026-12-29_order_type.sql
-- 说明: 只新增字段/表，不删除、不改旧字段，历史数据全部保留
-- ============================================================
BEGIN;

-- 1. sale_order 新增订单类型和 3 个预留字段
ALTER TABLE sale_order ADD COLUMN order_type VARCHAR(20) DEFAULT '订单';
ALTER TABLE sale_order ADD COLUMN reserve1   VARCHAR(200);
ALTER TABLE sale_order ADD COLUMN reserve2   VARCHAR(200);
ALTER TABLE sale_order ADD COLUMN reserve3   VARCHAR(200);

-- 2. 历史数据回填：金额为负的即退单，其余保持默认「订单」
UPDATE sale_order SET order_type = '退单' WHERE total_amount < 0 OR receivable_amount < 0;
UPDATE sale_order SET order_type = '订单' WHERE order_type IS NULL OR order_type = '';

-- 3. 用户偏好表（新程序启动时 init.sql 也会自动建，这里提前建好）
CREATE TABLE IF NOT EXISTS user_pref (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id         INTEGER NOT NULL,
    pref_key        VARCHAR(50) NOT NULL,
    pref_value      VARCHAR(2000),
    update_time     DATETIME DEFAULT (datetime('now', '+8 hours'))
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_user_pref ON user_pref(user_id, pref_key);

COMMIT;
