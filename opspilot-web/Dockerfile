# syntax=docker/dockerfile:1
# ============================================================
# OpsPilot Web 前端多阶段构建（在仓库根目录作为构建上下文）：
#   docker build -f opspilot-web/Dockerfile -t opspilot-web .
# 由 docker-compose.yml 的 opspilot-web 服务自动调用，无需宿主机预先 npm run build。
# ============================================================
FROM node:22-alpine AS builder
WORKDIR /build

# 先安装依赖以利用镜像层缓存（package-lock.json 精确锁定）
COPY opspilot-web/package.json opspilot-web/package-lock.json ./
RUN npm ci --no-audit --no-fund

COPY opspilot-web/ ./
RUN npm run build

FROM nginx:1.27-alpine AS runtime
COPY docker/nginx/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=builder /build/dist /usr/share/nginx/html
EXPOSE 80
HEALTHCHECK --interval=15s --timeout=3s --retries=5 \
    CMD wget -qO- http://127.0.0.1/ >/dev/null 2>&1 || exit 1