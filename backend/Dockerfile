FROM maven:3.9-eclipse-temurin-17 AS builder

WORKDIR /app

# 走国内镜像。理由和 automation/Dockerfile 里 pip 用国内镜像一样，那边早就做了，这边漏了。
COPY settings.xml /root/.m2/settings.xml

# pom 单独占一层：只有依赖清单变了才重新解析，改 src 不再连带触发。
COPY pom.xml .
# 缓存挂在 repository 子目录、而不是 /root/.m2 —— 挂在上层会把刚 COPY 进去的
# settings.xml 一起遮掉，镜像配置静默失效，退回去直连 central 还不报错。
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn -B -DskipTests dependency:go-offline

COPY src ./src
# -B 关掉逐条进度输出：不加的话一次构建能刷出八千多行 "Progress (3): 189/268 kB"，
# 真出错的那几行被埋在里面找不到。
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn -B -DskipTests clean package

FROM eclipse-temurin:17-jre

WORKDIR /app

# 为「策略回测实验室」安装隔离沙箱所需的轻量 Python 3 与 NumPy。
# 放在 COPY app.jar 之前以命中 Docker 层缓存；优先替换国内镜像源加速腾讯云构建，失败时回退官方源。
RUN cp -a /etc/apt /tmp/apt-bak \
    && (sed -i 's@http://archive.ubuntu.com@http://mirrors.cloud.tencent.com@g; s@http://security.ubuntu.com@http://mirrors.cloud.tencent.com@g' \
          /etc/apt/sources.list /etc/apt/sources.list.d/ubuntu.sources 2>/dev/null || true) \
    && (apt-get update || (rm -rf /etc/apt && mv /tmp/apt-bak /etc/apt && apt-get update)) \
    && rm -rf /tmp/apt-bak \
    && apt-get install -y --no-install-recommends python3 python3-numpy \
    && rm -rf /var/lib/apt/lists/*

COPY --from=builder /app/target/*.jar app.jar

# 固定 UTF-8 与北京时间：避免容器默认 UTC 导致 LocalDate.now()、@PastOrPresent 与 MySQL 时区错位。
ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8

EXPOSE 8081

# 编码与时区 flag 直接进 ENTRYPOINT：用 JAVA_TOOL_OPTIONS 会多出 "Picked up JAVA_TOOL_OPTIONS:" 噪音行。
ENTRYPOINT ["java", \
    "-Duser.timezone=Asia/Shanghai", \
    "-XX:MaxRAMPercentage=75.0", \
    "-Dfile.encoding=UTF-8", \
    "-Dsun.stdout.encoding=UTF-8", \
    "-Dsun.stderr.encoding=UTF-8", \
    "-jar", "app.jar"]
