#!/bin/bash
# 启动 Java 服务（可执行 jar，比 mvn spring-boot:run 可靠）
# 用法: ./start-java.sh
set -u

JAR=/mnt/e/idea/program/zhidu/backend-java/target/zhidu-backend-0.1.0-SNAPSHOT.jar
LOG="$HOME/zhidu-java.log"
PIDFILE="$HOME/zhidu-java.pid"

if [ ! -f "$JAR" ]; then
  echo "jar 不存在，先打包：mvn package -DskipTests"
  exit 1
fi

echo "=== 清理旧进程 ==="
if [ -f "$PIDFILE" ]; then
  OLD=$(cat "$PIDFILE")
  kill "$OLD" 2>/dev/null && echo "  已停止旧进程 $OLD"
  sleep 2
fi
pkill -f "zhidu-backend.*jar" 2>/dev/null

echo "=== 启动 ==="
# Ollama 在宿主机 127.0.0.1:11434；百炼走外网
setsid java -Xms256m -Xmx512m \
  -Dfile.encoding=UTF-8 \
  -jar "$JAR" \
  > "$LOG" 2>&1 < /dev/null &
NEWPID=$!
echo "$NEWPID" > "$PIDFILE"
echo "  PID=$NEWPID"
echo "  日志=$LOG"

echo "=== 等待就绪 ==="
for i in $(seq 1 30); do
  if curl -s -o /dev/null -w '%{http_code}' --max-time 2 http://127.0.0.1:8081/api/v1/health 2>/dev/null | grep -q 200; then
    echo "  ✓ 就绪（第 ${i} 次检查）"
    curl -s http://127.0.0.1:8081/api/v1/health
    echo ""
    exit 0
  fi
  sleep 2
done

echo "  ✗ 超时，最后 15 行日志："
tail -15 "$LOG"
exit 1
