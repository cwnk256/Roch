# syntax=docker/dockerfile:1
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY rag/pom.xml .
COPY rag/src/main/ src/main/
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp package -Dmaven.test.skip=true && cp target/*.jar /roch.jar

FROM eclipse-temurin:21-jre-alpine
RUN apk add --no-cache fontconfig font-dejavu \
    && adduser -D -H -u 10001 roch \
    && mkdir -p /app/data /app/logs \
    && chown -R roch:roch /app
WORKDIR /app
COPY --from=build /roch.jar .
USER roch
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/roch.jar"]
