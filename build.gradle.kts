import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import xyz.jpenilla.runtask.service.DownloadsAPIService
import java.net.URI

plugins {
    id("so.alaz.taffy.paper-plugin")
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.run.paper)
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xjsr305=strict")
    }
}

coverage {
    minimum.set("0.28".toBigDecimal())
}

paperPlugin {
    runtimeLibrary(alaz.hikari)
    runtimeLibrary(alaz.sqlite.jdbc)
    runtimeLibrary(alaz.postgresql.jdbc)
    runtimeLibrary(alaz.mysql.connector)
    runtimeLibrary(alaz.mariadb.jdbc)
    generateLoader.set(true)
}

dependencies {
    compileOnly(libs.paper.api)
    testImplementation(libs.paper.api)

    implementation(alaz.taffy.platform)
    implementation(alaz.taffy.config)
    implementation(libs.kotlin.coroutines.core)
    implementation(libs.exposed.core) {
        exclude(group = "org.slf4j")
    }
    implementation(libs.exposed.jdbc) {
        exclude(group = "org.slf4j")
    }
    implementation(libs.exposed.dao) {
        exclude(group = "org.slf4j")
    }
    implementation(libs.exposed.kotlin.datetime) {
        exclude(group = "org.slf4j")
    }
    compileOnly(alaz.hikari)
    compileOnly(alaz.placeholderapi)
    compileOnly(alaz.vault.api) {
        exclude(group = "org.bukkit", module = "bukkit")
    }
    testCompileOnly(alaz.vault.api) {
        exclude(group = "org.bukkit", module = "bukkit")
    }
    testRuntimeOnly(alaz.vault.api) {
        exclude(group = "org.bukkit", module = "bukkit")
    }

    testImplementation(alaz.hikari)
    testRuntimeOnly(alaz.sqlite.jdbc)

    testImplementation(alaz.junit.jupiter)
    testRuntimeOnly(alaz.junit.platform.launcher)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlin.coroutines.test)
    testImplementation(testFixtures(alaz.taffy.platform))
}

tasks {
    runServer {
        minecraftVersion("26.1.2")
        build.set(DownloadsAPIService.Build.Specific(66))
    }

    register("runPurpurServer") {
        group = "run paper"
        description = "Run a local Purpur 26.1 server"
        dependsOn("shadowJar")
        doLast {
            val runDir = layout.projectDirectory.dir("run-purpur").asFile
            val pluginsDir = runDir.resolve("plugins")
            val jar = runDir.resolve("purpur-26.1.jar")
            runDir.mkdirs()
            pluginsDir.mkdirs()

            val shadedJar = project.tasks.named<ShadowJar>("shadowJar").get().archiveFile.get().asFile
            shadedJar.copyTo(pluginsDir.resolve(shadedJar.name), overwrite = true)

            if (!jar.exists()) {
                URI.create("https://api.purpurmc.org/v2/purpur/26.1/latest/download").toURL().openStream().use { input ->
                    jar.outputStream().use { output -> input.copyTo(output) }
                }
            }

            providers.exec {
                workingDir(runDir)
                commandLine("java", "-jar", jar.absolutePath, "nogui")
            }.result.get()
        }
    }

    shadowJar {
        relocate("kotlin", "so.alaz.slate.libs.kotlin") {
            include("kotlin.**")
        }
        relocate("kotlinx", "so.alaz.slate.libs.kotlinx") {
            include("kotlinx.**")
        }
        relocate("org.jetbrains.exposed", "so.alaz.slate.libs.exposed") {
            include("org.jetbrains.exposed.**")
        }
    }
}
