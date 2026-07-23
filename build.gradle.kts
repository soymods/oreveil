plugins {
    java
    `maven-publish`
}

import org.gradle.api.attributes.java.TargetJvmVersion
import java.util.zip.ZipFile

group = property("maven_group") as String
version = property("plugin_version") as String

base {
    archivesName.set(property("archives_base_name") as String)
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
    withSourcesJar()
}

sourceSets {
    main {
        java.setSrcDirs(listOf(
            "src/main/java",
            "src/compatCaves/java",
            "src/compatModern/java",
        ))
    }
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    // The universal artifact is linked against the oldest supported Paper API.
    // Newer behavior must remain behind compatibility adapters or reflection.
    compileOnly("com.destroystokyo.paper:paper-api:1.16.5-R0.1-SNAPSHOT")
    compileOnly("net.dmulloy2:ProtocolLib:5.4.0")

    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("io.papermc.paper:paper-api:${property("paper_api_version")}")
    testImplementation("net.dmulloy2:ProtocolLib:5.4.0")
}

configurations.named("compileClasspath") {
    attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
}

configurations.matching { it.name == "testCompileClasspath" || it.name == "testRuntimeClasspath" }.configureEach {
    attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21)
}

tasks.processResources {
    val props = mapOf(
        "version" to project.version,
        "apiVersion" to "1.16",
    )

    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") {
        expand(props)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(16)
}

tasks.test {
    useJUnitPlatform()
}

tasks.jar {
    archiveBaseName.set(project.property("archives_base_name") as String)
    manifest {
        attributes(
            "Implementation-Title" to project.name,
            "Implementation-Version" to project.version,
            "Oreveil-Supported-Minecraft" to "1.16.x-1.21.x, 26.x",
        )
    }
}

tasks.register("verifyReleaseArtifact") {
    group = "verification"
    description = "Checks the release jar metadata, dependency boundaries, and Java 16 bytecode target."
    dependsOn(tasks.jar)

    doLast {
        val jarFile = tasks.jar.get().archiveFile.get().asFile
        ZipFile(jarFile).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            listOf("plugin.yml", "config.yml", "META-INF/MANIFEST.MF").forEach { required ->
                if (required !in names) {
                    throw GradleException("Release jar is missing $required")
                }
            }

            val forbiddenPrefixes = listOf(
                "com/comphenix/",
                "com/destroystokyo/",
                "io/papermc/",
                "org/bukkit/"
            )
            val bundledDependency = names.firstOrNull { name ->
                forbiddenPrefixes.any { prefix -> name.startsWith(prefix) }
            }
            if (bundledDependency != null) {
                throw GradleException("Release jar unexpectedly bundles server/API dependency class $bundledDependency")
            }

            zip.entries().asSequence()
                .filter { it.name.endsWith(".class") }
                .forEach { entry ->
                    zip.getInputStream(entry).use { input ->
                        val header = ByteArray(8)
                        if (input.read(header) != header.size) {
                            throw GradleException("Could not read class header for ${entry.name}")
                        }
                        val major = ((header[6].toInt() and 0xFF) shl 8) or (header[7].toInt() and 0xFF)
                        if (major > 60) {
                            throw GradleException("${entry.name} targets classfile major $major, expected Java 16 or lower")
                        }
                    }
                }
        }
    }
}

tasks.check {
    dependsOn("verifyReleaseArtifact")
}

// Retain the old command as a compatibility alias for release automation.
tasks.register("buildAllTargets") {
    group = "build"
    description = "Builds the universal Oreveil plugin jar."
    dependsOn(tasks.build)
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
        }
    }
}
