#!/usr/bin/env bash
# Installs the six runtime toolchains into /opt/bench-tools by copying them out of the official
# Docker images, so agents and the scorer build natively on the host (no image builds, no apt/apk).
set -euo pipefail
DEST="${BENCH_TOOLS:-/opt/bench-tools}"
mkdir -p "$DEST"

extract() { # image  path-in-image  dest-name
  local image="$1" src="$2" name="$3"
  [ -d "$DEST/$name" ] && { echo "ok   $name"; return; }
  echo "pull $image"
  docker pull -q "$image" >/dev/null
  local cid; cid=$(docker create "$image")
  docker cp "$cid:$src" "$DEST/$name"
  docker rm "$cid" >/dev/null
}

extract mcr.microsoft.com/dotnet/sdk:11.0           /usr/share/dotnet     dotnet
extract golang:1.27                                 /usr/local/go         go
extract node:26-bookworm-slim                       /usr/local            node
extract eclipse-temurin:27-jdk                      /opt/java/openjdk     jdk
extract maven:3.10.0-eclipse-temurin-27             /usr/share/maven      maven

cat > "$DEST/env.sh" <<ENV
export DOTNET_ROOT=$DEST/dotnet
export JAVA_HOME=$DEST/jdk
export PATH=$DEST/dotnet:$DEST/go/bin:$DEST/node/bin:$DEST/jdk/bin:$DEST/maven/bin:\$HOME/.cargo/bin:\$PATH
export DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1 GOTOOLCHAIN=local
export NODE_EXTRA_CA_CERTS=\${NODE_EXTRA_CA_CERTS:-/root/.ccr/ca-bundle.crt}
ENV
echo "source $DEST/env.sh"
