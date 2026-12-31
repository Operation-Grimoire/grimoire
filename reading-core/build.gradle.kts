plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    `java-test-fixtures`
    `maven-publish`
}

group = "io.grimoire"
version = System.getenv("READING_CORE_RELEASE_TAG")
    ?.trim()
    ?.removePrefix("v")
    ?.takeIf { it.isNotEmpty() }
    ?: "1.0.0-SNAPSHOT"

kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) }
java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
    withSourcesJar()
}

tasks.jar { archiveBaseName.set("reading-core") }

tasks.test {
    // SyncServiceTest runs only where this names the sync service's local build. The
    // binary is an input, so the tests run again when the service is built again.
    val service = providers.environmentVariable("GRIMOIRE_SYNC_SERVICE").orElse("")
    inputs.property("syncService", service)
    inputs.files(service.map { if (it.isBlank()) emptyList() else listOf(it) }).withPropertyName("syncServiceBinary")
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    api("io.grimoire:extensions-core:${providers.gradleProperty("extensionsApiVersion").getOrElse(libs.versions.extensionsApi.get())}")
    testFixturesImplementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // Real SQLite for the SQL sync store.
    testImplementation(libs.sqlite.jdbc)
}

// The test fixtures start the sync service for this build's tests and the app's.
// They are not part of what is published.
(components["java"] as AdhocComponentWithVariants).apply {
    withVariantsFromConfiguration(configurations["testFixturesApiElements"]) { skip() }
    withVariantsFromConfiguration(configurations["testFixturesRuntimeElements"]) { skip() }
}

publishing {
    publications {
        create<MavenPublication>("readingCore") {
            from(components["java"])
            artifactId = "reading-core"
        }
    }
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/Operation-Grimoire/grimoire")
            credentials {
                username = System.getenv("GITHUB_ACTOR") ?: ""
                password = System.getenv("GITHUB_TOKEN") ?: ""
            }
        }
    }
}
