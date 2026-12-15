#!/bin/bash
# 启动 Java 服务：正确加载 .env
#
# 关键点：Spring Boot 不会自动读 .env 文件，
# 必须显式用 --spring.config.import 或把它转成环境变量。
# 这里用 `set -a; source .env; set +a` 把 .env 全部导出为环境变量，
# 因为 application.yml 里写的是 ${EMBEDDING_API_KEY:} 这种占位符。
set -u

REPO=/mnt/e/idea/program/zhidu/backend-java
JAR="$REPO/target/zhidu-backend-0.1.0-SNAPSHOT.jar"
ENVFILE="$REPO/.env"
LOG="$HOME/zhidu-java.log"
PIDFILE="$HOME/zhidu-java.pid"

if [ ! -f "$JAR" ]; then
  echo "jar 不存在，先打包：mvn package -DskipTests"
  exit 1
fi

if [ ! -f "$ENVFILE" ]; then
  echo "⚠ $ENVFILE 不存在，服务将用默认配置启动（embedding key 会为空）"
else
  echo "=== 加载 .env ==="
  # set -a 让 source 的变量自动 export
  set -a
  # shellcheck disable=SC1090
  . "$ENVFILE"
  set +a
  if [ -n "${EMBEDDING_API_KEY:-}" ]; then
    echo "  EMBEDDING_API_KEY: 长度 ${#EMBEDDING_API_KEY}"
  else
    echo "  ⚠ EMBEDDING_API_KEY 为空"
  fi
fi

echo "=== 清理旧进程 ==="
if [ -f "$PIDFILE" ]; then
  OLD=$(cat "$PIDFILE")
  kill "$OLD" 2>/dev/null && echo "  已停止 $OLD"
  sleep 2
fi
pkill -f "zhidu-backend.*jar" 2>/dev/null

echo "=== 启动 ==="
setsid java -Xms256m -Xmx512m -Dfile.encoding=UTF-8 \
  -jar "$JAR" \
  > "$LOG" 2>&1 < /dev/null &
NEWPID=$!
echo "$NEWPID" > "$PIDFILE"
echo "  PID=$NEWPID  日志=$LOG"

echo "=== 等待就绪 ==="
for i in $(seq 1 40); do
  if curl -s -o /dev/null -w '%{http_code}' --max-time 2 http://127.0.0.1:8081/api/v1/health 2>/dev/null | grep -q 200; then
    echo "  ✓ 就绪（第 ${i} 次）"
    echo "=== 确认 embedding 配置 ==="
    grep -i 'BailianEmbeddingClient' "$LOG" | tail -2
    exit 0
  fi
  sleep 2
done

echo "  ✗ 超时，日志尾部："
tail -20 "$LOG"
exit 1
