import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.intellij.platform") version "2.19.0"
    kotlin("jvm") version "2.4.21"
}

group = "com.uncv"
version = providers.gradleProperty("pluginVersion").get()

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
        languageVersion.set(KotlinVersion.KOTLIN_2_2)
    }
}

val riderLocal = providers.gradleProperty("riderLocalPath").map { file(it) }.filter { it.isDirectory }
/** `-PtestPlatform=IC` runs the editor tests on IntelliJ IDEA Community instead of Rider. */
val useIdeaForTests = providers.gradleProperty("testPlatform").orNull == "IC"

dependencies {
    implementation(project(":engine"))
    compileOnly(kotlin("stdlib"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")

    intellijPlatform {
        testFramework(TestFrameworkType.Platform)
        if (useIdeaForTests) {
            // Rider's frontend cannot start headless without a .NET solution/backend, so the editor rendering tests
            // run on IntelliJ IDEA of the same platform generation. The plugin only uses com.intellij.modules.platform.
            intellijIdea(providers.gradleProperty("ideaTestVersion").get())
        } else if (riderLocal.isPresent) {
            local(riderLocal.get().absolutePath)
        } else {
            // Rider must be resolved from the Maven artifact, not the installer (IntelliJ Platform Gradle Plugin docs).
            create(IntelliJPlatformType.Rider, providers.gradleProperty("platformVersion").get()) {
                useInstaller = false
            }
            jetbrainsRuntime()
        }
    }
}

tasks.test {
    // Rider's frontend needs a loaded .NET solution to start, so headless editor tests only run on IDEA.
    val runEditorTests = useIdeaForTests
    onlyIf("editor tests require -PtestPlatform=IC") { runEditorTests }
    // Opt-in real-project benchmark (RealProjectBenchmarkTest).
    systemProperty("uncv.realProject", providers.gradleProperty("realProject").orNull ?: "")
    systemProperty("uncv.realFile", providers.gradleProperty("realFile").orNull ?: "")
    systemProperty("uncv.realBp", providers.gradleProperty("realBp").orNull ?: "")
    systemProperty("uncv.realExtract", providers.gradleProperty("realExtract").orNull ?: "")
    maxHeapSize = "3g"
}

intellijPlatform {
    pluginConfiguration {
        id = "com.uncv.unreal-net-context-visualizer"
        name = "Unreal Net Context Visualizer"
        version = providers.gradleProperty("pluginVersion")
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
        }
    }
    pluginVerification {
        ides {
            if (riderLocal.isPresent) local(riderLocal.get())
        }
    }
    buildSearchableOptions = false
}
