#!/bin/bash
# 本地启动后端：加载 backend-java/.env 再起 jar
# Windows 上 Spring Boot 不会自动读 .env，必须显式 export
set -u
DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$DIR/backend-java" || exit 1

if [ -f .env ]; then
  set -a
  # shellcheck disable=SC1091
  . ./.env
  set +a
  echo "已加载 .env（MYSQL_PORT=$MYSQL_PORT）"
else
  echo "⚠ 缺 .env，将用默认配置（MYSQL_PORT=13306，与本地 13307 不符）"
fi

exec java -Dfile.encoding=UTF-8 -jar target/zhidu-backend-0.1.0-SNAPSHOT.jar
