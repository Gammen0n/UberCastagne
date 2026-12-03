FROM maven:3.9-eclipse-temurin-21-alpine AS build
WORKDIR /build
COPY read-api/pom.xml read-api/pom.xml
COPY venues/pom.xml venues/pom.xml
RUN mvn -B -q -f venues/pom.xml dependency:go-offline
COPY read-api/src read-api/src
COPY venues/src venues/src
RUN mvn -B -q -f venues/pom.xml package

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S app && adduser -S app -G app
WORKDIR /app
COPY --from=build /build/venues/target/venues.jar ./app.jar
USER app
EXPOSE 8080 8081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
