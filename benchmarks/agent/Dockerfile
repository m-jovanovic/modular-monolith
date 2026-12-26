# Build tools only. Neither the repository nor the hidden tests are part of the image.
FROM mcr.microsoft.com/dotnet/sdk:11.0 AS dotnet
FROM golang:1.27 AS go
FROM node:26-bookworm-slim AS node
FROM maven:3.10.0-eclipse-temurin-27 AS java
FROM gradle:9.8.1-jdk27 AS gradle
FROM python:3.15-slim AS python
FROM rust:1-trixie

COPY --from=dotnet /usr/share/dotnet /usr/share/dotnet
COPY --from=go /usr/local/go /usr/local/go
COPY --from=node /usr/local /opt/node
COPY --from=java /opt/java/openjdk /opt/java/openjdk
COPY --from=java /usr/share/maven /usr/share/maven
COPY --from=gradle /opt/gradle /opt/gradle
COPY --from=python /usr/local /usr/local
ENV JAVA_HOME=/opt/java/openjdk DOTNET_ROOT=/usr/share/dotnet \
    PATH=/opt/node/bin:/opt/java/openjdk/bin:/usr/share/maven/bin:/opt/gradle/bin:/usr/share/dotnet:/usr/local/go/bin:$PATH \
    DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1 GOTOOLCHAIN=local
COPY pyproject.toml /tmp/pyproject.toml
RUN ldconfig && rustup component add clippy && \
    python3 -c 'import tomllib; p=tomllib.load(open("/tmp/pyproject.toml","rb"))["project"]; print(*p["dependencies"],*p["optional-dependencies"]["dev"],sep="\n")' > /tmp/requirements && \
    pip install --no-cache-dir -r /tmp/requirements && rm /tmp/pyproject.toml /tmp/requirements
ARG CLAUDE_VERSION=2.1.353
RUN npm install -g "@anthropic-ai/claude-code@${CLAUDE_VERSION}" && claude --version && \
    git --version && cargo clippy --version && dotnet --version && go version && mvn -v && gradle -v && node -v
# A writable home and package caches are private to a single disposable container.
ENV HOME=/tmp/home CARGO_HOME=/tmp/home/.cargo GRADLE_USER_HOME=/tmp/home/.gradle
WORKDIR /workspace
