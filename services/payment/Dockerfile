FROM maven:3.9-eclipse-temurin-21-alpine AS build

WORKDIR /build
COPY pom.xml ./
RUN mvn -B -q dependency:go-offline
COPY src ./src
# The tests run outside the image build: they need Docker for Testcontainers.
RUN mvn -B -q package -DskipTests

FROM eclipse-temurin:21-jre-alpine

RUN addgroup -S app && adduser -S app -G app
WORKDIR /app
COPY --from=build /build/target/payment.jar ./payment.jar

USER app
# 8080 : API · 8081 : actuator (santé, métriques Prometheus)
EXPOSE 8080 8081
# networkaddress.cache.ttl: Docker DNS changes when replicas come and go (SAD section 4).
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-Dsun.net.inetaddr.ttl=5", "-jar", "payment.jar"]
