plugins {
    kotlin("jvm") version "2.2.10"
    kotlin("plugin.serialization") version "2.2.10"
    `maven-publish`
    signing
}

group = "ai.ordinatio"
version = "0.1.0"

repositories {
    mavenCentral()
}

java {
    withSourcesJar()
    withJavadocJar()
}

kotlin {
    jvmToolchain(17)
    explicitApi()
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    api("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

tasks.test {
    useJUnitPlatform()
    maxParallelForks = 1
}

publishing {
    publications {
        create<MavenPublication>("sdk") {
            from(components["java"])
            artifactId = "sdk"
            pom {
                name.set("Ordinatio SDK")
                description.set("Kotlin client kit for the Ordinatio API: typed calls, safe retries, idempotency keys, paging.")
                url.set("https://github.com/m4x-us/ordinatio-sdk-kotlin")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        id.set("ordinatio")
                        name.set("Ordinatio")
                    }
                }
                scm {
                    url.set("https://github.com/m4x-us/ordinatio-sdk-kotlin")
                    connection.set("scm:git:https://github.com/m4x-us/ordinatio-sdk-kotlin.git")
                }
            }
        }
    }
    repositories {
        // Used only when the owner sets these in his own Terminal; nothing publishes by itself.
        val ghUser = System.getenv("GITHUB_ACTOR")
        val ghToken = System.getenv("GITHUB_TOKEN")
        if (ghUser != null && ghToken != null) {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/m4x-us/ordinatio-sdk-kotlin")
                credentials {
                    username = ghUser
                    password = ghToken
                }
            }
        }
    }
}

// Signing only when a key is given (Maven Central needs it, a local build does not).
signing {
    val key = System.getenv("SIGNING_KEY")
    val pass = System.getenv("SIGNING_PASSWORD")
    isRequired = false
    if (key != null && pass != null) {
        useInMemoryPgpKeys(key, pass)
        sign(publishing.publications["sdk"])
    }
}
