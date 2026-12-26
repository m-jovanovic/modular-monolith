# syntax=docker/dockerfile:1
# Gradle comes with the image, so the repository needs no wrapper jar.
FROM gradle:9.8.1-jdk27 AS build
WORKDIR /src

# Building an empty program first puts the dependencies, the plugins and the compiler in a layer that a source change
# does not invalidate.
COPY runtimes/kotlin/settings.gradle.kts runtimes/kotlin/build.gradle.kts runtimes/kotlin/gradle.properties ./
RUN mkdir -p src/main/kotlin && echo 'fun main() = Unit' > src/main/kotlin/Empty.kt \
    && gradle --no-daemon assemble && rm -r src

COPY runtimes/kotlin/src/main ./src/main
RUN gradle --no-daemon assemble

FROM eclipse-temurin:27-jre-alpine AS runtime
# libsodium computes Argon2id natively (see NativeArgon2id), as it does for the .NET runtime.
RUN apk add --no-cache libsodium && adduser -D -u 10001 modular_monolith
WORKDIR /app

COPY --from=build /src/build/dependencies /app/lib
COPY --from=build /src/build/libs/app.jar /app/app.jar

USER modular_monolith
ENV PORT=8080
EXPOSE 8080

# The same options as the Java runtime. The JVM's default heap limit is a quarter of the container's memory, but this
# process is the only one in it. The parallel collector and compact object headers favour throughput: the live heap is
# small, so its pauses are short. An OutOfMemoryError ends the process so that the orchestrator restarts it. Native
# access is for libsodium, which is called through the Foreign Function and Memory API.
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75", "-XX:+UseParallelGC", "-XX:+UseCompactObjectHeaders", "-XX:+ExitOnOutOfMemoryError", "-cp", "/app/app.jar:/app/lib/*", "io.modularmonolith.api.MainKt"]
