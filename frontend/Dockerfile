# ============================================================
# 前端镜像（Vite 构建 → nginx 托管 + 反代 /api /ws 到 java）
# ============================================================
# 多阶段：build 阶段用 node 装依赖 + vite build；
# 运行阶段只有 nginx + dist，不带 node_modules。
#
# 为什么用 nginx 而不是「让 Java 托管 dist」：
#   - WebSocket 升级、SSE 不缓冲、history 回落这些 nginx 几行就够，
#     让 Java 自己搞要多写一堆配置还容易踩坑
#   - 静态资源长缓存（带 contenthash）是 nginx 的强项
# ============================================================

# ---------- 阶段 1：构建 ----------
FROM node:22-alpine AS build

WORKDIR /build

# 用 pnpm（仓库约定，见 frontend/pnpm-lock.yaml）
# corepack 在 node 22 里自带，不用额外装
RUN corepack enable

# 先拷依赖清单，利用层缓存
COPY package.json pnpm-lock.yaml pnpm-workspace.yaml ./
RUN pnpm install --frozen-lockfile

# 再拷源码构建
COPY . .
RUN pnpm build

# ---------- 阶段 2：运行 ----------
FROM nginx:1.27-alpine

# 用我们的 nginx 配置（反代 + history 回落 + 长缓存）
COPY nginx.conf /etc/nginx/conf.d/default.conf

# 只拷 dist，不带 node_modules
COPY --from=build /build/dist /usr/share/nginx/html

EXPOSE 80

# nginx 自带 /docker-entrypoint.d 健康检查脚本；这里用 conf 里的 /healthz
HEALTHCHECK --interval=15s --timeout=3s --start-period=5s --retries=5 \
    CMD wget -qO- http://127.0.0.1/healthz || exit 1
