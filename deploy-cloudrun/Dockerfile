# CloudBase 云托管部署镜像
# 使用本地已构建好的 jar，避免云端重新执行 Maven 构建（依赖下载慢且易受网络影响）。
# 构建前先在项目根目录执行：./mvnw package -DskipTests
FROM amazoncorretto:21

WORKDIR /app
COPY yu-ai-agent.jar /app/app.jar

# 与 application-cloudbase.yml 的 server.port 及 tcb cloudrun deploy --port 保持一致
EXPOSE 8123

# 必须显式启用 cloudbase profile：application.yml 默认是 local（走教程的百炼配置）
# 两个 API Key 由 tcb cloudrun deploy --env-params 注入，容器内不需要 .env 文件
ENTRYPOINT ["java", "-jar", "/app/app.jar", "--spring.profiles.active=cloudbase"]
