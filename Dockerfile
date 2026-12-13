# syntax=docker/dockerfile:1
FROM maven:3.9.9-eclipse-temurin-17-alpine AS builder
WORKDIR /workspace

ARG MODULE=scheduler-core

COPY pom.xml .
COPY scheduler-common/pom.xml scheduler-common/pom.xml
COPY scheduler-api/pom.xml scheduler-api/pom.xml
COPY scheduler-core/pom.xml scheduler-core/pom.xml
COPY scheduler-worker/pom.xml scheduler-worker/pom.xml
COPY scheduler-admin/pom.xml scheduler-admin/pom.xml

RUN mvn -B -q dependency:go-offline

COPY scheduler-common/src scheduler-common/src
COPY scheduler-api/src scheduler-api/src
COPY scheduler-core/src scheduler-core/src
COPY scheduler-worker/src scheduler-worker/src
COPY scheduler-admin/src scheduler-admin/src

RUN mvn -B -pl ${MODULE} -am -DskipTests package \
    && find ${MODULE}/target -maxdepth 1 -name "${MODULE}-*.jar" ! -name "*.original" -exec cp {} /workspace/app.jar \;

FROM eclipse-temurin:17-jre-alpine
WORKDIR /app

RUN addgroup -S scheduler && adduser -S scheduler -G scheduler \
    && apk add --no-cache curl
COPY --from=builder /workspace/app.jar /app/app.jar
RUN chown scheduler:scheduler /app/app.jar

USER scheduler
ENV JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0 -Djava.security.egd=file:/dev/./urandom"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
