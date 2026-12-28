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
    implementation(alaz.taffy.storage)
    implementation(alaz.taffy.hooks)
    implementation(alaz.taffy.gui)
    implementation(alaz.taffy.metrics)
    implementation(libs.kotlin.coroutines.core)
    compileOnly(alaz.hikari)
    compileOnly(alaz.placeholderapi)
    testImplementation(alaz.placeholderapi)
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
    testRuntimeOnly(alaz.mysql.connector)
    testRuntimeOnly(alaz.mariadb.jdbc)
    testRuntimeOnly(alaz.postgresql.jdbc)
    testImplementation(alaz.taffy.test)
    testImplementation(alaz.testcontainers.junit)
    testImplementation(alaz.testcontainers.mysql)
    testImplementation(alaz.testcontainers.mariadb)
    testImplementation(alaz.testcontainers.postgresql)

    testImplementation(alaz.junit.jupiter)
    testRuntimeOnly(alaz.junit.platform.launcher)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlin.coroutines.test)
    testImplementation(testFixtures(alaz.taffy.platform))
}

tasks {
    test {
        useJUnitPlatform {
            excludeTags("container")
        }
    }

    register<Test>("databaseTest") {
        description = "Runs the storage, crash, race and overflow suites on SQLite and, in Docker containers, on MySQL, MariaDB and PostgreSQL."
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        useJUnitPlatform {
            includeTags("database")
        }
        maxHeapSize = "1g"
        shouldRunAfter(test)
    }

    register<JavaExec>("upgradeSnapshot") {
        description = "Writes the upgrade snapshot of this build into build/upgrade-snapshot/<version>: its data folder, " +
            "and its database on SQLite and, in Docker containers, on PostgreSQL, MySQL and MariaDB."
        group = LifecycleBasePlugin.VERIFICATION_GROUP
        val version = project.version.toString()
        val folder = layout.buildDirectory.dir("upgrade-snapshot/$version").get().asFile
        val stored = layout.projectDirectory.file("src/test/resources/upgrade/$version/snapshot.yml").asFile
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set("so.alaz.slate.upgrade.UpgradeSnapshotWriterKt")
        args(folder.absolutePath, version)
        doFirst {
            if (stored.exists()) {
                throw GradleException("The upgrade snapshot of $version is stored in ${stored.parentFile}, and a stored snapshot is never rewritten")
            }
            folder.deleteRecursively()
        }
    }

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
    }
}
