#!/bin/bash
set -e

# ==========================================
# GX 订单系统 — 本地部署脚本（服务器上运行）
# 本次升级：sale_order 新增 order_type/reserve1~3，新增 user_pref 表
# 脚本会先停服务、备份、迁移数据库（只加不删、可重复执行），再换 JAR 启动
# ==========================================

JAR_NAME="GX_OrderSystem-0.0.1-SNAPSHOT.jar"
SHARE_DIR="/vol1/1000/share"
SERVER_DIR="/opt/gx-order"
SUDO_PASS="admin"
DB="$SERVER_DIR/gx_order.db"
TS=$(date +%Y%m%d%H%M%S)

echo "=== 1. 检查 JAR 包和迁移环境 ==="
if [ ! -f "$SHARE_DIR/$JAR_NAME" ]; then
    echo "错误: 找不到 $SHARE_DIR/$JAR_NAME"
    echo "请先将 JAR 包上传到此目录。"
    exit 1
fi
if ! command -v python3 >/dev/null 2>&1; then
    echo "错误: 服务器缺少 python3，无法迁移数据库，已中止（未停止服务）"
    exit 1
fi
echo "JAR 包已就绪: $SHARE_DIR/$JAR_NAME"

echo ""
echo "=== 2. 停止服务 ==="
echo "$SUDO_PASS" | sudo -S systemctl stop gx-order && echo '服务已停止'

echo ""
echo "=== 3. 备份旧 JAR 和数据库（带时间戳，迁移只能做一次，必须留可回退快照） ==="
mkdir -p "$SERVER_DIR/backup"

# 备份旧 JAR
if [ -f "$SERVER_DIR/$JAR_NAME" ]; then
    cp "$SERVER_DIR/$JAR_NAME" "$SERVER_DIR/backup/$JAR_NAME.$TS.bak"
    cp "$SERVER_DIR/$JAR_NAME" "$SERVER_DIR/backup/$JAR_NAME.bak"
    echo "旧 JAR 已备份: backup/$JAR_NAME.$TS.bak"
else
    echo '未找到旧 JAR，跳过备份'
fi

# 备份数据库
if [ -f "$DB" ]; then
    cp "$DB" "$SERVER_DIR/backup/gx_order.db.$TS.bak"
    cp "$DB" "$SERVER_DIR/backup/gx_order.db.bak"
    echo "数据库已备份: backup/gx_order.db.$TS.bak"
else
    echo "错误: 找不到数据库文件 $DB"
    exit 1
fi

echo ""
echo "=== 4. 数据库结构迁移（只加不删，重复执行会自动跳过） ==="
python3 - "$DB" <<'PY'
import sqlite3, sys

db = sys.argv[1]
con = sqlite3.connect(db)
cur = con.cursor()

def columns(table):
    return {row[1] for row in cur.execute(f"PRAGMA table_info({table})")}

before = cur.execute("SELECT COUNT(*) FROM sale_order").fetchone()[0]

try:
    cur.execute("BEGIN")
    cols = columns("sale_order")
    for name, ddl in [
        ("order_type", "ALTER TABLE sale_order ADD COLUMN order_type VARCHAR(20) DEFAULT '订单'"),
        ("reserve1",   "ALTER TABLE sale_order ADD COLUMN reserve1 VARCHAR(200)"),
        ("reserve2",   "ALTER TABLE sale_order ADD COLUMN reserve2 VARCHAR(200)"),
        ("reserve3",   "ALTER TABLE sale_order ADD COLUMN reserve3 VARCHAR(200)"),
    ]:
        if name not in cols:
            cur.execute(ddl)
            print("新增列:", name)
        else:
            print("已存在列:", name)

    # 历史数据回填：金额为负的即退单，其余为订单
    cur.execute("UPDATE sale_order SET order_type = '退单' WHERE (total_amount < 0 OR receivable_amount < 0) AND order_type <> '退单'")
    print("回填退单数:", cur.rowcount)
    cur.execute("UPDATE sale_order SET order_type = '订单' WHERE order_type IS NULL OR order_type = ''")

    cur.execute("""CREATE TABLE IF NOT EXISTS user_pref (
        id              INTEGER PRIMARY KEY AUTOINCREMENT,
        user_id         INTEGER NOT NULL,
        pref_key        VARCHAR(50) NOT NULL,
        pref_value      VARCHAR(2000),
        update_time     DATETIME DEFAULT (datetime('now', '+8 hours'))
    )""")
    cur.execute("CREATE UNIQUE INDEX IF NOT EXISTS uk_user_pref ON user_pref(user_id, pref_key)")
    con.commit()
except Exception as e:
    con.rollback()
    print("迁移失败:", e)
    sys.exit(1)

after = cur.execute("SELECT COUNT(*) FROM sale_order").fetchone()[0]
print("订单总数: 迁移前", before, "迁移后", after)
if before != after:
    print("警告: 订单数量不一致，请检查!")
    sys.exit(2)
missing = [c for c in ("order_type", "reserve1", "reserve2", "reserve3") if c not in columns("sale_order")]
if missing:
    print("缺少字段:", missing)
    sys.exit(3)
print("订单类型统计:", list(cur.execute("SELECT order_type, COUNT(*) FROM sale_order GROUP BY order_type")))
con.close()
PY

echo ""
echo "=== 5. 部署新 JAR 包 ==="
cp "$SHARE_DIR/$JAR_NAME" "$SERVER_DIR/"
echo "JAR 包已复制到 $SERVER_DIR"

echo ""
echo "=== 6. 启动服务 ==="
echo "$SUDO_PASS" | sudo -S systemctl start gx-order && echo '服务已启动'

echo ""
echo "=== 全部完成 ==="
echo "如启动后页面异常，回滚到升级前的数据（用本次备份）："
echo "  echo $SUDO_PASS | sudo -S systemctl stop gx-order"
echo "  cp $SERVER_DIR/backup/gx_order.db.$TS.bak $DB"
echo "  cp $SERVER_DIR/backup/$JAR_NAME.$TS.bak $SERVER_DIR/$JAR_NAME"
echo "  echo $SUDO_PASS | sudo -S systemctl start gx-order"
