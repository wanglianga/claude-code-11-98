#!/usr/bin/env bash
# 一键端到端验证：默认访问 http://127.0.0.1:8080
# 用法：先启动服务（docker compose up --build 或 mvn spring-boot:run），再执行 ./verify.sh
set -euo pipefail
cd "$(dirname "$0")"
export FAB_BASE="${FAB_BASE:-http://127.0.0.1:8080}"

for i in $(seq 1 30); do
  if curl -fsS -m 2 -X POST "$FAB_BASE/api/auth/login" \
      -H 'Content-Type: application/json' \
      -d '{"username":"scheduler","password":"scheduler123"}' >/dev/null 2>&1; then
    echo "服务可用：$FAB_BASE"
    break
  fi
  echo "等待服务启动... ($i/30)"
  sleep 2
done

python3 e2e-verify.py "$@"
