plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
    id("maven-publish")
}

// Single canonical version source — bump only this value on each release.
val syzygyVersion = "3.5.7"

group = "com.github.Syzygy-Hub"
version = syzygyVersion

kotlin {
    jvmToolchain(17)
    coreLibrariesVersion = "2.2.10"
    compilerOptions {
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
    }
}

// ---------------------------------------------------------------------------
// Source sets
// ---------------------------------------------------------------------------

sourceSets {
    main {
        kotlin.srcDirs("src/main/kotlin")
    }
}

dependencies {
    // Foundation layer — all AI contracts depend on Foundation primitives.
    api(libs.syzygy.foundation)

    // Coroutines — required for suspend functions and Flow in LLMProvider.
    api(libs.kotlinx.coroutines.core)

    // Unit tests — JUnit 5 (Jupiter) via the Kotlin test wrapper.
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

// ---------------------------------------------------------------------------
// Publishing — JitPack
// ---------------------------------------------------------------------------

val mainSourcesJar =
    tasks.register<Jar>("mainSourcesJar") {
        archiveClassifier.set("sources")
        from(sourceSets["main"].allSource)
    }

publishing {
    publications {
        create<MavenPublication>("release") {
            pom {
                developers {
                    developer {
                        id.set("aks5686")
                        name.set("Ayush Kumar Sethi")
                        url.set("https://github.com/aks5686")
                    }
                }
            }
            from(components["java"])
            groupId = "com.github.Syzygy-Hub"
            artifactId = "syzygy-ai-android"
            version = syzygyVersion
            artifact(mainSourcesJar)
        }
    }
}

// Use JUnit Platform (JUnit 5) as the test engine.
tasks.withType<Test> {
    useJUnitPlatform()
}

// ---------------------------------------------------------------------------
// ktlint — lint main Kotlin sources directly via ktlint-cli
// ---------------------------------------------------------------------------

val ktlintCli: Configuration = configurations.create("ktlintCli")

dependencies {
    ktlintCli(libs.ktlint.cli)
}

val ktlintCheckSources =
    tasks.register<JavaExec>("ktlintCheckSources") {
        group = "verification"
        description = "Runs ktlint against src/main/**/*.kt"
        classpath = ktlintCli
        mainClass.set("com.pinterest.ktlint.Main")
        args = listOf("src/main/**/*.kt")
        workingDir = project.projectDir
    }

tasks.named("ktlintCheck") {
    dependsOn(ktlintCheckSources)
}

val ktlintFormatSources =
    tasks.register<JavaExec>("ktlintFormatSources") {
        group = "formatting"
        description = "Auto-fixes ktlint violations in src/main/**/*.kt"
        classpath = ktlintCli
        mainClass.set("com.pinterest.ktlint.Main")
        args = listOf("-F", "src/main/**/*.kt")
        workingDir = project.projectDir
    }

tasks.named("ktlintFormat") {
    dependsOn(ktlintFormatSources)
}
