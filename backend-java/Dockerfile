# ============================================================
# Java 主服务镜像（多阶段：Maven 构建 → JRE 运行）
# ============================================================
# 为什么用多阶段：
#   - 运行镜像只需要 JRE（不用带 Maven + 整个本地 repo）
#   - 镜像从 ~76MB jar + ~250MB JDK 降到 ~200MB 左右
#
# 构建参数：
#   Maven 依赖走自定义镜像源，国内服务器拉依赖不超时
# ============================================================

# ---------- 阶段 1：构建 ----------
FROM maven:3.9-eclipse-temurin-17 AS build

WORKDIR /build

# 构建用 Maven 配置：走阿里云镜像
# 实测直连 Maven Central 时，依赖下 900 秒都下不完（超时取消）；
# 阿里云镜像能把它压到 1 分钟级。
COPY docker/maven-settings.xml /root/.m2/settings.xml

# 先只拷 pom.xml 拉依赖 —— 这样改源码时不会重下依赖（层缓存命中）
COPY pom.xml ./
RUN mvn -B -q -s /root/.m2/settings.xml dependency:go-offline || true

# 再拷源码编译打包
COPY src ./src
RUN mvn -B -q -s /root/.m2/settings.xml -DskipTests package

# ---------- 阶段 2：运行 ----------
FROM eclipse-temurin:17-jre-jammy

# wget 用于 healthcheck（jammy 默认没装）
# tesseract-ocr 用于扫描版 PDF：文本层为空时渲染页面再做中文 OCR。
#   - 只装 chi_sim（简中）+ eng，不装全部语言包：全语言包 ~1.5GB，
#     我们只认中文讲义和英文术语，装两个省 1.4GB 镜像
#   - tesseract-ocr 主包 ~10MB，chi_sim 语言包 ~15MB，代价可接受
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        wget \
        tesseract-ocr \
        tesseract-ocr-chi-sim \
        tesseract-ocr-eng \
        fonts-wqy-microhei \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

# 只拷最终 jar（不会带 .original 与 target 里的其它东西）
COPY --from=build /build/target/zhidu-backend-0.1.0-SNAPSHOT.jar /app/app.jar

# 非 root 运行：容器逃逸后少一层权限
RUN useradd -r -u 10001 zhidu && chown -R zhidu:zhidu /app \
    && mkdir -p /data/files && chown -R zhidu:zhidu /data
USER zhidu

# JVM 参数：2C4G 下堆给 512m；SerialGC 省内存、少线程
# （容器里不需要并行 GC 的那套开销）
ENV JAVA_OPTS="-Xms256m -Xmx512m -XX:+UseSerialGC"
# 上传原文件 / 预览 PDF 缓存目录（compose 里挂 java-files 数据卷）
ENV ZHIDU_STORAGE_DIR=/data/files
# 时区：日志时间要跟宿舍/评委看的一致
ENV TZ=Asia/Shanghai

EXPOSE 8081

# 健康检查：/api/v1/health 是放行路径，不需要 token
HEALTHCHECK --interval=15s --timeout=5s --start-period=40s --retries=10 \
    CMD wget -qO- http://127.0.0.1:8081/api/v1/health || exit 1

# 用 sh -c 是为了让 $JAVA_OPTS 展开
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -Dfile.encoding=UTF-8 -jar /app/app.jar"]
