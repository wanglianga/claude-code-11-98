# syntax=docker/dockerfile:1

# -------- build stage --------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
# 使用阿里云 Maven 镜像加速依赖下载（海外网络可删除此行与 settings-docker.xml）
COPY settings-docker.xml /root/.m2/settings.xml
COPY pom.xml .
COPY src ./src
RUN mvn -B -q clean package -DskipTests

# -------- runtime stage --------
FROM eclipse-temurin:21-jre
WORKDIR /app
ENV TZ=Asia/Shanghai \
    JAVA_OPTS="-XX:MaxRAMPercentage=75.0"
COPY --from=build /build/target/fab-dispatch-1.0.0.jar /app/app.jar
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar /app/app.jar"]
