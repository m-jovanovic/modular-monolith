# .NET: Release publish as in runtimes/dotnet/Dockerfile (analyzers on), then Debug builds for the edit loop.
CLEAN_COMMAND="dotnet publish -c Release -p:PublishReadyToRun=true"
DEV_COMMAND="dotnet build"
EDIT_FILE="src/Api/Modules/Orders/Features/Orders/PlaceOrder.cs"
PROJECT="src/Api/ModularMonolith.Api.csproj"
export DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1

copy_sources() {
  cp /repo/runtimes/dotnet/global.json /repo/runtimes/dotnet/Directory.Build.props /repo/runtimes/dotnet/Directory.Packages.props /repo/.editorconfig .
  tar -C /repo/runtimes/dotnet --exclude=bin --exclude=obj -cf - src/Api src/Common | tar -xf -
}

fetch_dependencies() { dotnet restore "$PROJECT" --use-current-runtime -p:PublishReadyToRun=true; }

# Build output goes, restore output stays, and the compiler server of the previous build is stopped.
clean_reset() {
  dotnet build-server shutdown
  find src -type d \( -name bin -o -path '*/obj/Release' \) -prune -exec rm -rf {} +
  rm -rf /tmp/publish
}

clean_build() {
  dotnet publish "$PROJECT" -c Release --no-restore --use-current-runtime --self-contained false \
    -p:PublishReadyToRun=true -o /tmp/publish
}

dev_build() { dotnet build "$PROJECT" --no-restore; }

edit_snippet() { printf '\ninternal static class CompileBenchmarkEdit%s\n{\n    internal const int Value = %s;\n}\n' "$1" "$1"; }
