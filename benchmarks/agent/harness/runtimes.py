"""All runtime-specific paths and commands used by the prompt, preflight and judge."""

from dataclasses import dataclass

from workspace import ARCH_DIR


@dataclass(frozen=True)
class Runtime:
    label: str
    arch: str
    build: str
    serve: str
    install: str = "true"
    gate: str = "bash verify.sh --fast"


RUNTIME = {
    "dotnet": Runtime(
        ".NET 11",
        f"dotnet test {ARCH_DIR}/ModularMonolith.ArchitectureTests.csproj",
        "dotnet publish runtimes/dotnet/src/Api/ModularMonolith.Api.csproj -c Release -o /tmp/app",
        "cd /tmp/app && exec dotnet ModularMonolith.Api.dll",
        gate="bash scripts/verify.sh --fast --skip-web",
    ),
    "go": Runtime(
        "Go", "go test ./tests/architecture/...", "go build -o /tmp/api ./cmd/modular-monolith-api", "exec /tmp/api"
    ),
    "rust": Runtime(
        "Rust",
        "cargo test -p modular-monolith-architecture-tests",
        "cargo build -p modular-monolith-api",
        "exec target/debug/modular-monolith-api",
    ),
    "typescript": Runtime(
        "TypeScript",
        "node --import tsx --test tests/architecture.test.ts",
        "npm run build",
        "exec node dist/api/main.js",
        "npm ci --no-audit --no-fund",
    ),
    "python": Runtime(
        "Python 3.15",
        "python3 -B -m unittest tests.test_architecture",
        "python3 -m compileall -q modular_monolith",
        "exec python3 -m modular_monolith.api.server",
    ),
    "java": Runtime(
        "Java 27",
        "mvn -B -q test -Dtest=ArchitectureAndSchemaTests",
        "mvn -B -q package -Dmaven.test.skip=true",
        "exec java --enable-native-access=ALL-UNNAMED -jar target/modular-monolith-api-java.jar",
    ),
    "kotlin": Runtime(
        "Kotlin 2.5",
        "gradle --no-daemon -q test --tests 'io.modularmonolith.architecture.*'",
        "gradle --no-daemon -q assemble",
        "exec java --enable-native-access=ALL-UNNAMED -cp 'build/libs/app.jar:build/dependencies/*' io.modularmonolith.api.MainKt",
    ),
}


def root(runtime):
    return f"runtimes/{runtime}"


def cwd(runtime):
    return "." if runtime == "dotnet" else root(runtime)
