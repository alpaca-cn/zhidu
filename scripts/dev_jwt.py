# -*- coding: utf-8 -*-
"""
手签一个 JWT，用于本地联调时绕过图形验证码。

为什么需要：/auth/login 强制要求图片验证码（2026-12-18 补的），
命令行拿不到图片里的字。这里用已知的 JWT_SECRET 直接按 HS256 签一个，
字段与 JwtService.issue() 完全一致
（iss / sub / uid / username / role / name / jti / iat / exp）。

⚠️ 这是一个**能伪造任意账号 token** 的工具，只允许在本地开发环境使用。
它没有引入新的泄露面：用的 secret 就是 application.yml 里那个明文默认值
（JwtService 检测到它时会打一条显眼的 WARN）。
但只要生产环境忘了设 JWT_SECRET 环境变量，就会用同一个默认值——
那时这个脚本可以直接签出管理员 token。所以：

  1. 上线前必须设置 JWT_SECRET（≥32 字节，`openssl rand -base64 48`）；
  2. Java 与 Python Agent 两侧必须一致；
  3. 该变量设好后，本脚本签出的 token 会被服务端拒绝。

用法：python scripts/dev_jwt.py <userId> <username> <role>
例：  python scripts/dev_jwt.py 1 teacher01 TEACHER
"""
import base64
import hashlib
import hmac
import json
import sys
import time
import uuid

SECRET = "zhidu-local-dev-secret-please-change-in-prod-32bytes"


def b64(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def sign(user_id: int, username: str, role: str, name: str, ttl_hours: int = 12) -> str:
    now = int(time.time())
    header = {"alg": "HS256", "typ": "JWT"}
    payload = {
        "iss": "zhidu",
        "sub": str(user_id),
        "uid": user_id,
        "username": username,
        "role": role,
        "name": name,
        "jti": uuid.uuid4().hex,
        "iat": now,
        "exp": now + ttl_hours * 3600,
    }
    seg = b64(json.dumps(header, separators=(",", ":")).encode()) + "." + \
          b64(json.dumps(payload, separators=(",", ":")).encode())
    sig = hmac.new(SECRET.encode(), seg.encode(), hashlib.sha256).digest()
    return seg + "." + b64(sig)


if __name__ == "__main__":
    uid = int(sys.argv[1]) if len(sys.argv) > 1 else 1
    uname = sys.argv[2] if len(sys.argv) > 2 else "teacher01"
    role = sys.argv[3] if len(sys.argv) > 3 else "TEACHER"
    print(sign(uid, uname, role, uname))
