// HDSL Studio — a self-hosted, Chinese-first AI art production bench, as one jar.
//
// Pure API client: it runs no models. The UI lives in the panel SPA
// (HDSL-WEB/web/src/studio/); this jar is the API/agent backend the panel
// page talks to through /i/<id>/api/*.

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.file.DuplicatesStrategy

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

// 与面板共用的少量源码（附件阈值、ffmpeg 抽帧命令）。面板与 Studio 是两个
// 独立进程，但同一份源码随两个 jar 各编译一次，阈值和命令不会漂移。
sourceSets.main {
    java.srcDir("../shared/src/main/java")
}

dependencies {
    implementation(libs.gson)
    implementation(libs.jetbrains.annotations)

    // Embedded Jetty 12 (EE10 = Jakarta Servlet 6).
    implementation(libs.jetty.server)
    implementation(libs.jetty.ee10.servlet)

    // Self-signed TLS for the standalone deployment form (docs/studio.md §1).
    implementation(libs.bcpkix)

    // Pure-Java H2 is the only metadata store (v0.7.30 起彻底弃用 SQLite)。
    implementation(libs.h2)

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
// 界面已经并入面板 SPA（HDSL-WEB 的 web/src/studio/）。这个 jar 只出后端接口，
// 不再构建、也不再打包自己的 React SPA——少一份重复的聊天界面，也少一次 npm。

tasks.named<ShadowJar>("shadowJar") {
    archiveFileName.set("studio.jar")
    // Keep all META-INF/services entries until mergeServiceFiles() merges them
    // (otherwise H2's java.sql.Driver entry can be dropped by EXCLUDE default).
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
    // Signed jars (e.g. Bouncy Castle) lose signature validity once merged; drop
    // signature files so the JVM does not reject the merged jar.
    exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
}

// 面板打包时读这个文件得到版本（HDSL-WEB build.gradle.kts 的 stageStudio 任务）。
val writeVersion = tasks.register("writeVersion") {
    // 版本变了就要重写：面板用这个文件判断内嵌 release 是否已安装、能否升级。
    inputs.property("version", version.toString())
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
