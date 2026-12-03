// HDSL Studio — a self-hosted, Chinese-first AI art production bench, as one jar.
//
// Pure API client: it runs no models and embeds no third-party frontend
// (docs/studio.md §0). The React SPA is built under web/ and packed into the
// jar, so the target machine needs nothing but a JVM.

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    java
    application
    alias(libs.plugins.shadow)
}

group = "org.hdsl"

version = (findProperty("releaseVersion") as String?)?.takeIf { it.isNotBlank() } ?: "0.1.0-dev"

application {
    mainClass = "org.hdsl.studio.Main"
}

repositories {
    mavenCentral()
}

java {
    // Java 21: virtual threads carry the job engine and SSE streams.
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

dependencies {
    implementation(libs.gson)
    implementation(libs.jetbrains.annotations)

    // Embedded Jetty 12 (EE10 = Jakarta Servlet 6).
    implementation(libs.jetty.server)
    implementation(libs.jetty.ee10.servlet)

    // Self-signed TLS for the standalone deployment form (docs/studio.md §1).
    implementation(libs.bcpkix)

    // SQLite is the only metadata store.
    implementation(libs.sqlite.jdbc)

    // Jetty speaks slf4j; forward it to java.util.logging so there is exactly
    // one logging sink.
    runtimeOnly(libs.slf4j.jdk14)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "1g"
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
    systemProperty("junit.jupiter.execution.timeout.default", "120s")
    systemProperty("junit.jupiter.execution.timeout.threaddump.enabled", "true")
}

// --- Web frontend -----------------------------------------------------------

val webDist = layout.projectDirectory.dir("web/dist")

val buildWeb = tasks.register<Exec>("buildWeb") {
    description = "Builds the React SPA into web/dist (npm)."
    group = "build"
    workingDir = layout.projectDirectory.dir("web").asFile
    // `npm run build` alone is not enough on a fresh checkout; install first.
    commandLine("sh", "-c", "npm install --no-audit --no-fund && npm run build")
    inputs.dir(layout.projectDirectory.dir("web/src"))
    inputs.file(layout.projectDirectory.dir("web/package.json"))
    outputs.dir(webDist)
    // 靠 inputs/outputs 的增量检测决定重跑——不允许「dist 还在就当最新」：
    // 面板对 studio 开测试态时，每次重建都要拿到最新网页效果。
    onlyIf { !project.hasProperty("studioNoWeb") }
}

tasks.processResources {
    // The SPA lands at classpath /webapp and is served by SpaServlet with a
    // relative <base>, so the same jar works under any mount point
    // (docs/studio.md §0 boundary 2).
    from(webDist) { into("webapp") }
    dependsOn(buildWeb)
}

tasks.named<ShadowJar>("shadowJar") {
    archiveFileName.set("studio.jar")
    mergeServiceFiles()
    // Bouncy Castle and sqlite-jdbc ship signed jars; the merged jar is not the
    // signed artifact, so the signature files must go or the JVM rejects it.
    exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
}

// 面板打包时读这个文件得到版本（HDSL-WEB build.gradle.kts 的 stageStudio 任务）。
val writeVersion = tasks.register("writeVersion") {
    outputs.file(layout.buildDirectory.file("studio-version.txt"))
    doLast {
        val out = layout.buildDirectory.file("studio-version.txt").get().asFile
        out.parentFile.mkdirs()
        out.writeText(version.toString())
    }
}
tasks.named("assemble") { dependsOn(writeVersion) }

tasks.jar {
    // The plain jar is useless without dependencies; always build the shadow one.
    dependsOn(tasks.named("shadowJar"))
    dependsOn(writeVersion) // 面板打包需要这个版本文件
}
