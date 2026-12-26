# syntax=docker/dockerfile:1
FROM maven:3.10.2-eclipse-temurin-27 AS build
WORKDIR /src

COPY runtimes/java/pom.xml ./pom.xml
RUN mvn -B dependency:resolve-plugins dependency:resolve -DincludeScope=runtime

COPY runtimes/java/src ./src
# The jar is unpacked because the JVM cannot cache classes from jars nested in another jar.
RUN mvn -B package -Dmaven.test.skip=true \
    && java -Djarmode=tools -jar target/modular-monolith-api-java.jar extract --destination target/app

FROM eclipse-temurin:27-jre-alpine AS runtime
# libsodium computes Argon2id natively (see NativeArgon2id), as it does for the .NET runtime.
RUN apk add --no-cache libsodium && adduser -D -u 10001 modular_monolith
WORKDIR /app

COPY --from=build /src/target/app/ /app/

# Starts the application up to the point where it would listen, and saves the classes it loaded and linked as an
# ahead-of-time cache, which halves the start-up time. It runs here because the cache only fits this exact JRE, jar and
# CPU architecture. No database is needed: migrations are off and Hikari does not wait for a first connection.
RUN --mount=type=tmpfs,target=/tmp \
    echo "initializationFailTimeout=-1" > /tmp/hikari.properties \
    && ASPNETCORE_ENVIRONMENT=Development Database__ApplyMigrationsOnStartup=false \
        java --enable-native-access=ALL-UNNAMED -XX:+UseParallelGC -XX:+UseCompactObjectHeaders \
        -XX:AOTCacheOutput=/app/modular-monolith-api-java.aot -Dspring.context.exit=onRefresh \
        -Dhikaricp.configurationFile=/tmp/hikari.properties -jar /app/modular-monolith-api-java.jar

USER modular_monolith
ENV PORT=8080
EXPOSE 8080

# The JVM's default heap limit is a quarter of the container's memory, which leaves most of it unused while the
# collector runs far more often than it has to. This process is the only one in the container.
# The parallel collector and compact object headers favour throughput: the live heap is small, so its pauses are
# short, and requests do not pay for the concurrent marking and write barriers of the default collector.
# An OutOfMemoryError ends the process so the orchestrator restarts it, instead of leaving threads half-dead.
# Native access is enabled for libsodium, which is called through the Foreign Function and Memory API.
# A JVM that cannot use the ahead-of-time cache logs errors and starts without it. -XX:AOTCache would start 0.2 s faster,
# but the JVM then refuses to start when JAVA_TOOL_OPTIONS holds -Xshare:off or another -XX:SharedArchiveFile.
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75", "-XX:+UseParallelGC", "-XX:+UseCompactObjectHeaders", "-XX:+ExitOnOutOfMemoryError", "-XX:SharedArchiveFile=/app/modular-monolith-api-java.aot", "-jar", "/app/modular-monolith-api-java.jar"]
