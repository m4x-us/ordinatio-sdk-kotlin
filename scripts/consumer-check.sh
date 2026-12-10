#!/usr/bin/env bash
# Builds a small scratch project that uses this kit the way a customer does (an included build, plus the public OkHttpTransport(OkHttpClient) type)
# and runs it. It fails when OkHttp is not an api dependency, or when the kit cannot be used from outside its own build.
set -euo pipefail
PKG="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/src/main/kotlin"
cp -R "$PKG/gradle" "$WORK/gradle"
cp "$PKG/gradlew" "$WORK/gradlew"
printf 'rootProject.name = "kt-consumer"\nincludeBuild("%s")\n' "$PKG" > "$WORK/settings.gradle.kts"
cat > "$WORK/build.gradle.kts" <<'GRADLE'
plugins {
    kotlin("jvm") version "2.2.10"
    application
}
repositories { mavenCentral() }
kotlin { jvmToolchain(17) }
dependencies { implementation("ai.ordinatio:sdk") }
application { mainClass.set("MainKt") }
GRADLE
cat > "$WORK/src/main/kotlin/Main.kt" <<'KOTLIN'
import ai.ordinatio.sdk.*
import okhttp3.OkHttpClient

fun main() {
    val transport = OkHttpTransport(OkHttpClient.Builder().build())
    val client = OrdinatioClient(baseUrl = "https://www.example.test/api/v1", apiKey = "k", transport = transport)
    println("consumer compiled: $client (${OrdinatioOperation.entries.size} operations)")
}
KOTLIN
cd "$WORK" && ./gradlew run -q
