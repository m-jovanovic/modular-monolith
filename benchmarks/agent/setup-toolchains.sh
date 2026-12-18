#!/usr/bin/env bash
# Installs the six runtime toolchains into /opt/bench-tools by copying them out of the official
# Docker images, so agents and the scorer build natively on the host (no image builds, no apt/apk).
set -euo pipefail
DEST="${BENCH_TOOLS:-/opt/bench-tools}"
mkdir -p "$DEST"

extract() { # image  path-in-image  dest-name
  local image="$1" src="$2" name="$3"
  [ -d "$DEST/$name" ] && { echo "ok   $name"; return; }
  docker image inspect "$image" >/dev/null 2>&1 || docker pull -q "$image" >/dev/null
  local cid; cid=$(docker create "$image")
  docker cp "$cid:$src" "$DEST/$name"
  docker rm "$cid" >/dev/null
}

extract mcr.microsoft.com/dotnet/sdk:11.0           /usr/share/dotnet     dotnet
extract golang:1.27                                 /usr/local/go         go
extract node:26-bookworm-slim                       /usr/local            node
extract eclipse-temurin:27-jdk                      /opt/java/openjdk     jdk
extract maven:3.10.0-eclipse-temurin-27             /usr/share/maven      maven
extract python:3.15-slim                            /usr/local            python

# Python 3.15 is built against Debian's OpenSSL 3.5: ship those two libraries with it and start it through a wrapper,
# so the host's own programs keep their system OpenSSL.
if [ ! -d "$DEST/python/syslib" ]; then
  mkdir -p "$DEST/python/syslib" "$DEST/bin"
  cid=$(docker create python:3.15-slim)
  for f in libssl.so.3 libcrypto.so.3; do docker cp -L "$cid:/usr/lib/x86_64-linux-gnu/$f" "$DEST/python/syslib/"; done
  docker rm "$cid" >/dev/null
fi
mkdir -p "$DEST/bin"
cat > "$DEST/bin/python3" <<PY
#!/usr/bin/env bash
export LD_LIBRARY_PATH=$DEST/python/lib:$DEST/python/syslib\${LD_LIBRARY_PATH:+:\$LD_LIBRARY_PATH}
exec $DEST/python/bin/python3.15 "\$@"
PY
chmod +x "$DEST/bin/python3"; ln -sf python3 "$DEST/bin/python"
printf '#!/usr/bin/env bash\nexec %s/bin/python3 -m pip "$@"\n' "$DEST" > "$DEST/bin/pip"; chmod +x "$DEST/bin/pip"

cat > "$DEST/env.sh" <<ENV
export DOTNET_ROOT=$DEST/dotnet
export JAVA_HOME=$DEST/jdk
export PATH=$DEST/bin:$DEST/python/bin:$DEST/dotnet:$DEST/go/bin:$DEST/node/bin:$DEST/jdk/bin:$DEST/maven/bin:\$HOME/.cargo/bin:\$PATH
export DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1 GOTOOLCHAIN=local
export NODE_EXTRA_CA_CERTS=\${NODE_EXTRA_CA_CERTS:-\${SSL_CERT_FILE:-}}
export PIP_CERT=\${PIP_CERT:-\${SSL_CERT_FILE:-}} PIP_ROOT_USER_ACTION=ignore
ENV

# The Python runtime's dependencies, installed into that interpreter; console scripts point at the wrapper.
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# shellcheck disable=SC1091
source "$DEST/env.sh"
pip install -q "$REPO/runtimes/python[dev]" && pip uninstall -y -q modular-monolith
for f in "$DEST"/python/bin/*; do
  head -c2 "$f" | grep -q '#!' && sed -i "1s|^#!.*python3\\.15\$|#!$DEST/bin/python3|" "$f"
done
echo "source $DEST/env.sh"
