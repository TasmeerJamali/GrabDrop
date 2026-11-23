import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.jvm)
}

// The core module runs on Android 8.0 (API 26) and on desktop JVMs.
// Compiling main sources against the JDK 8 API catches any call to a Java API
// that older Android versions do not ship (InputStream.transferTo, List.of, HexFormat, ...).
java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}

tasks.named<KotlinCompile>("compileKotlin") {
    compilerOptions.freeCompilerArgs.add("-Xjdk-release=1.8")
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.bouncycastle.pkix)
}

tasks.test {
    maxHeapSize = "2g"
    testLogging {
        events("failed")
        exceptionFormat = TestExceptionFormat.FULL
        showStandardStreams = false
    }
}

// Writes every fixture file to build/fixtures (used by the emulator end-to-end script).
tasks.register<JavaExec>("dumpFixtures") {
    group = "verification"
    description = "Writes every test fixture to build/fixtures with a manifest of expected results."
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("app.grabdrop.core.testutil.FixtureDumpKt")
    args(layout.buildDirectory.dir("fixtures").get().asFile.absolutePath)
}
