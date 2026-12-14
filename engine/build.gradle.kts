import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

// Pure Kotlin analysis engine: no IntelliJ dependencies, unit-testable with plain JUnit.
plugins {
    kotlin("jvm")
}

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // Rider 2025.3 bundles Kotlin stdlib 2.2.x; don't use newer stdlib APIs.
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
        languageVersion.set(KotlinVersion.KOTLIN_2_2)
    }
}

dependencies {
    compileOnly(kotlin("stdlib"))
    testImplementation(kotlin("stdlib"))
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// `gradlew :engine:bulk -Proots=dir1;dir2` parses whole source trees (robustness / performance sweep).
tasks.register<JavaExec>("bulk") {
    group = "verification"
    description = "Parses and analyzes every C++ file under the given roots."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.uncv.engine.cli.BulkCliKt")
    maxHeapSize = "2g"
    args = providers.gradleProperty("roots").orNull?.split(';') ?: emptyList()
}

// `gradlew :engine:callgraph -Proots=dir1;dir2 [-Pdepth=4] [-Psamples=20]` call-graph statistics on real projects.
tasks.register<JavaExec>("callgraph") {
    group = "verification"
    description = "Builds the call graph of the given source roots and prints statistics and samples."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.uncv.engine.cli.CallGraphCliKt")
    maxHeapSize = "3g"
    args = listOf(providers.gradleProperty("depth").orNull ?: "4", providers.gradleProperty("samples").orNull ?: "20") +
        (providers.gradleProperty("roots").orNull?.split(';') ?: emptyList())
}

// `gradlew :engine:gas -Proots=dir1;dir2` GAS policy / activation report.
tasks.register<JavaExec>("gas") {
    group = "verification"
    description = "Reports GAS ability policies, ActivateAbility contexts and activation requests."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.uncv.engine.cli.GasCliKt")
    maxHeapSize = "3g"
    args = providers.gradleProperty("roots").orNull?.split(';') ?: emptyList()
}

// `gradlew :engine:analyze -Pfile=path/to/File.cpp [-Proot=dir] [-Pbp=policies.json]` prints the regions for a file.
tasks.register<JavaExec>("analyze") {
    group = "verification"
    description = "Runs the project pipeline over a source root and prints the regions of one C++ file."
    maxHeapSize = "3g"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.uncv.engine.cli.AnalyzeCliKt")
    // Positional: file, source root ("" = the file's directory), Blueprint data (optional).
    args = listOf(
        providers.gradleProperty("file").orNull ?: "",
        providers.gradleProperty("headers").orNull ?: providers.gradleProperty("root").orNull ?: "",
    ) + listOfNotNull(providers.gradleProperty("bp").orNull)
}

// `gradlew :engine:compare -Pprevious=releases/x.zip -Pbp=policies.json|- -Proots=dir1;dir2` compares with a previous release.
tasks.register<JavaExec>("compare") {
    group = "verification"
    description = "Compares the contexts of the current engine with the engine of a previous release zip on real sources."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.uncv.engine.cli.CompareCliKt")
    maxHeapSize = "4g"
    args = listOf(providers.gradleProperty("previous").orNull ?: "", providers.gradleProperty("bp").orNull ?: "-") +
        (providers.gradleProperty("roots").orNull?.split(';') ?: emptyList())
}

// `gradlew :engine:policycheck -Pbp=policies.json -Proots=dir1;dir2` C++ policy analysis vs extracted native CDOs.
tasks.register<JavaExec>("policycheck") {
    group = "verification"
    description = "Compares the C++ NetExecutionPolicy analysis with native class defaults extracted in the Unreal Editor."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.uncv.engine.cli.PolicyCheckCliKt")
    maxHeapSize = "3g"
    args = listOf(providers.gradleProperty("bp").orNull ?: "") + (providers.gradleProperty("roots").orNull?.split(';') ?: emptyList())
}
