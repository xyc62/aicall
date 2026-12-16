# Multi-stage build for AICall Java Control Plane (JDK 17 + Spring Boot 3.3)
FROM maven:3.9.9-eclipse-temurin-17 AS builder
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -DskipTests package

FROM eclipse-temurin:17-jre-alpine
WORKDIR /app
RUN addgroup -S aicall && adduser -S aicall -G aicall
COPY --from=builder /build/target/aicall-backend-1.0.0-SNAPSHOT.jar /app/app.jar
RUN chown -R aicall:aicall /app
USER aicall
EXPOSE 8080
ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
