#!/bin/bash
# 完整重建：clean + package，并验证 jar 比源码新
set -e

cd /mnt/e/idea/program/zhidu/backend-java || exit 1

echo "=== 停服务 ==="
pkill -f "zhidu-backend.*jar" 2>/dev/null || true
sleep 2

echo "=== clean package ==="
mvn -B -DskipTests -Dmaven.repo.local="$HOME/.m2/repository" clean package 2>&1 \
  | grep -E 'BUILD|ERROR|Building jar' | head -10

JAR=target/zhidu-backend-0.1.0-SNAPSHOT.jar
if [ ! -f "$JAR" ]; then
  echo "✗ jar 没生成"
  exit 1
fi

echo ""
echo "=== 时间戳校验 ==="
echo "jar:      $(date -r $JAR '+%H:%M:%S')"
NEWEST_SRC=$(find src -name '*.java' -printf '%T@ %p\n' | sort -rn | head -1)
echo "最新源码: $(echo "$NEWEST_SRC" | cut -d' ' -f2) $(date -d @$(echo "$NEWEST_SRC" | cut -d' ' -f1) '+%H:%M:%S')"

JAR_TS=$(stat -c %Y $JAR)
SRC_TS=$(echo "$NEWEST_SRC" | cut -d' ' -f1 | cut -d. -f1)
if [ "$JAR_TS" -ge "$SRC_TS" ]; then
  echo "✓ jar 比源码新，打包有效"
else
  echo "✗ jar 比源码旧，打包无效！"
  exit 1
fi
