# syntax=docker/dockerfile:1
FROM maven:3.10.0-eclipse-temurin-27 AS build
WORKDIR /src

COPY runtimes/java/pom.xml ./pom.xml
RUN mvn -B dependency:resolve-plugins dependency:resolve -DincludeScope=runtime

COPY runtimes/java/src ./src
RUN mvn -B package -Dmaven.test.skip=true

FROM eclipse-temurin:27-jre-alpine AS runtime
WORKDIR /app

COPY --from=build /src/target/modular-monolith-api-java.jar /app/modular-monolith-api-java.jar

ENV PORT=8080
EXPOSE 8080

ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-jar", "/app/modular-monolith-api-java.jar"]
