# ============================================================
# Python Agent 镜像
# ============================================================
# 只装运行时依赖（不装 pytest / python-pptx 这些 dev 依赖）——
# 评测环境跑的是服务，不是测试。
#
# 用 python:3.12-slim：3.10 是语法下限，3.12 有完整 wheel，
# 比 3.14 稳（本地 3.14 是为了用新特性，线上没必要冒险）。
# ============================================================

FROM python:3.12-slim

# curl 用于 healthcheck；slim 镜像默认没有
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

# 先拷依赖清单，利用层缓存
COPY requirements.txt ./
# pip 走国内镜像：实测直连 pypi.org 时 600 秒都装不完（apt 也慢）
RUN pip install --no-cache-dir -i https://pypi.tuna.tsinghua.edu.cn/simple \
        --trusted-host pypi.tuna.tsinghua.edu.cn -r requirements.txt

# 再拷应用代码
COPY app ./app
COPY pyproject.toml ./

# 说明：不拷 scripts/ —— 那是本地验证/抽查脚本（qa_spotcheck.py 等），
# 运行时不需要；.dockerignore 里已排除。曾因 Dockerfile 里 COPY scripts
# 与 .dockerignore 冲突导致构建失败（"scripts: not found"）。

# 非 root 运行
RUN useradd -r -u 10002 zhidu && chown -R zhidu:zhidu /app
USER zhidu

ENV TZ=Asia/Shanghai
# 关掉 Python 的字节码缓存 + 输出不缓冲（日志能立刻看到）
ENV PYTHONDONTWRITEBYTECODE=1
ENV PYTHONUNBUFFERED=1

EXPOSE 8090

# 单 worker：agent 内部有 asyncio 并发，多 worker 会让 run_registry 内存态分裂
HEALTHCHECK --interval=15s --timeout=5s --start-period=20s --retries=10 \
    CMD curl -fsS http://127.0.0.1:8090/api/v1/agent/health || exit 1

CMD ["python", "-m", "uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8090"]
