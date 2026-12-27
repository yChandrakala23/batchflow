# syntax=docker/dockerfile:1
FROM node:24-alpine AS console
WORKDIR /build/web
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-fund --no-audit
COPY web ./
RUN npm run build

FROM eclipse-temurin:17-jdk AS build
WORKDIR /build
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY src src
COPY --from=console /build/src/main/resources/static src/main/resources/static
RUN --mount=type=cache,target=/root/.m2 sed -i 's/\r$//' mvnw && sh mvnw -q -B package -DskipTests

FROM eclipse-temurin:17-jre-alpine
RUN adduser -D batchflow
USER batchflow
WORKDIR /app
COPY --from=build /build/target/batchflow-*.jar app.jar
EXPOSE 8080 8081
HEALTHCHECK --interval=5s --start-period=60s --retries=6 CMD wget -qO- http://127.0.0.1:8081/actuator/health || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=60", "-jar", "app.jar"]
