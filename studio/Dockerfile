# HDSL Studio 一体化镜像：前端 → jar → 运行时，三段式。
# 目标机只需 Docker；产物就一个镜像，数据全在 /data 卷里（docs/studio.md §8 备份）。

# --- 前端 ------------------------------------------------------------------
FROM node:26-alpine AS web
WORKDIR /build/web
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY web/ ./
RUN npm run build

# --- 后端（Gradle Wrapper Neo 自带 9.7.1；web/dist 已就位，buildWeb 自动跳过） ---
FROM eclipse-temurin:21-jdk AS jar
WORKDIR /build
COPY . .
COPY --from=web /build/web/dist ./web/dist
RUN ./gradlew jar --console=plain

# --- 运行时 -----------------------------------------------------------------
FROM eclipse-temurin:21-jre
COPY --from=jar /build/build/libs/studio.jar /app/studio.jar

EXPOSE 3080
VOLUME /data

# 默认独立部署：自签 TLS 首启生成。要纯 HTTP 试跑：
#   docker run -e HDSL_STUDIO_NO_TLS=1 …（见 README）
# 面板托管由面板传 --mode managed --launch-token，不经此 ENTRYPOINT 默认值。
ENTRYPOINT ["java", "-jar", "/app/studio.jar", "--data", "/data"]
CMD ["--port", "3080"]
