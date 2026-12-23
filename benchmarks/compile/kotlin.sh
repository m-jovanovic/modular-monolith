# Kotlin: the jar and dependency folder of runtimes/kotlin/Dockerfile (gradle assemble), then gradle compileKotlin for
# the edit loop. Gradle keeps its daemon between builds, as it does for a developer. The build cache is off, or a clean
# build would be restored from the previous one instead of compiled.
CLEAN_COMMAND="gradle assemble"
DEV_COMMAND="gradle compileKotlin"
EDIT_FILE="src/main/kotlin/io/modularmonolith/modules/orders/features/PlaceOrder.kt"

copy_sources() { cp -R /repo/runtimes/kotlin/build.gradle.kts /repo/runtimes/kotlin/settings.gradle.kts /repo/runtimes/kotlin/gradle.properties /repo/runtimes/kotlin/src .; }

fetch_dependencies() { gradle -q assemble; }

clean_reset() { rm -rf build; }

clean_build() { gradle -q --offline --no-build-cache assemble; }

dev_build() { gradle -q --offline --no-build-cache compileKotlin; }

edit_snippet() { printf '\nobject CompileBenchmarkEdit%s {\n    const val VALUE = %s\n}\n' "$1" "$1"; }
