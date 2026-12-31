// HDSL Rescue — the panel's built-in last-resort agent, as a pure-Java core.
//
// 这个子项目刻意不依赖 Jetty / Servlet / 面板内部类：核心（AgentLoop、模型客户端、
// JSONL 会话、权限闸、通用工具）可以独立单测，也可以被独立 TUI（RescueTui）直接
// 实例化使用。面板侧的 Web 适配与面板自救工具在 src/main/java/.../web/rescue/，
// 它们依赖本模块，本模块不回依赖它们。

plugins {
    java
    application
}

group = "org.hdsl"

version = (findProperty("releaseVersion") as String?)?.takeIf { it.isNotBlank() } ?: "0.1.0-dev"

application {
    mainClass = "org.hdsl.rescue.tui.RescueTui"
}

repositories {
    mavenCentral()
}

java {
    // 与主项目一致编译到 Java 17 API：rescue 合并进同一个 hdsl-web.jar，后者必须
    // 能在 17 JVM 上启动；21 的虚拟线程在主项目里经反射使用，这里只用平台线程池。
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.release.set(17)
}

dependencies {
    implementation(libs.gson)
    implementation(libs.jetbrains.annotations)

    // 纯 Java Git：绝望环境里没有系统 git 也能做 status/diff/commit/回滚。
    implementation(libs.jgit.core)

    // 纯 Java 归档/压缩：7z、tar、ar、zip、bzip2、xz 全套由 Commons Compress + tukaani xz
    // 在进程内处理（面板运行时 classpath 本就传递依赖这两者，显式声明让独立 TUI 也自带）。
    implementation(libs.commons.compress)
    implementation(libs.xz)
    implementation(libs.commons.io)
    implementation(libs.commons.lang3)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "1g"
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    systemProperty("junit.jupiter.execution.timeout.default", "60s")
    // Forward runtime thread-mode toggle into the test JVM so CI/devs can run
    // `:rescue:test -Dhdsl.rescue.forcePlatformThreads=true` and actually exercise
    // the Java 17 platform-thread fallback path.
    if (System.getProperty("hdsl.rescue.forcePlatformThreads") != null) {
        systemProperty("hdsl.rescue.forcePlatformThreads", System.getProperty("hdsl.rescue.forcePlatformThreads"))
    }
}
