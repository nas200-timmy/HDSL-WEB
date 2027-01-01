// HDSL-web — the HDSL domain layer behind a web server, shipped as one jar.
//
// The domain sources under `org.jackhuang.hmcl.dsh/setting/util` are copied
// from the HDSL desktop build and de-JavaFX-ed (see docs/plan.md); their
// package names and copyright headers stay as GPLv3 requires. This build keeps
// only what a headless server needs: no JavaFX, no JFoenix, no nanohttpd.
// JNA is the single native bridge kept: it backs the PTY glue of the web
// terminal (org.jackhuang.hmcl.web.terminal.pty, see docs/web-shell.md).

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import groovy.json.JsonSlurper
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.bundling.Compression
import java.security.MessageDigest

plugins {
    java
    application
    alias(libs.plugins.shadow)
}

group = "org.jackhuang.hmcl"

// A release takes its version from `-PreleaseVersion=1.2.3`; anything else is
// a development build. HDSL-web is not versioned from git tags the way the
// desktop build is — the jar name just needs to be stable.
version = (findProperty("releaseVersion") as String?)?.takeIf { it.isNotBlank() } ?: "0.1.0-dev"

application {
    mainClass = "org.jackhuang.hmcl.web.Main"
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.gson)
    implementation(libs.jetbrains.annotations)
    implementation(libs.errorprone.annotations)
    implementation(libs.kala.compress.zip)
    implementation(libs.kala.compress.tar)
    implementation(libs.kala.compress.ar)
    implementation(libs.kala.encoding.detector)
    implementation(libs.xz)
    implementation(libs.weburl)
    implementation(libs.uuid.tools)

    // Phase 1 server stack: embedded Jetty 12 (EE10 = Jakarta Servlet 6),
    // snakeyaml-engine for server.yaml, Bouncy Castle bcpkix for PEM parsing
    // and self-signed certificate generation. Phase 2 adds the WebSocket
    // modules: jakarta-server for the /ws gateway, core server + client for
    // the /i/* upgrade relay.
    implementation(libs.jetty.server)
    implementation(libs.jetty.ee10.servlet)
    implementation(libs.jetty.ee10.websocket.jakarta.server)
    implementation(libs.jetty.websocket.jetty.server)
    implementation(libs.jetty.websocket.jetty.client)
    implementation(libs.snakeyaml.engine)
    implementation(libs.bcpkix)

    // The PTY glue behind the web terminal (docs/web-shell.md): JNA is the
    // only native bridge in this build.
    implementation(libs.jna)

    // Panel chat (docs/chat.md): pure-Java H2 is the only chat store; PDFBox and
    // POI only extract text out of uploaded documents. They never execute content.
    implementation(libs.h2)
    implementation(libs.pdfbox)
    implementation(libs.poi.ooxml)
    implementation(libs.poi.scratchpad)

    // ACME (Let's Encrypt and compatible CAs): DNS-01 issuance and renewal.
    implementation(libs.acme4j.client)

    // In-process git (patch apply + ls-remote) so a minimal host needs no git binary.
    implementation(libs.jgit.core)

    // Outbound-only SSH client (JschBackend for SshSession); pure Java, never an SSH server.
    implementation(libs.jsch)

    // The built-in last-resort agent (Rescue): a pure-Java core merged into this
    // jar. Single instance, lifecycle bound to the panel.
    implementation(project(":rescue"))

    // Jetty speaks slf4j; this binding forwards it to java.util.logging, the
    // same sink HDSL-web's own logging story is built on. Server code itself
    // logs through org.jackhuang.hmcl.util.logging.Logger, never slf4j.
    runtimeOnly(libs.slf4j.jdk14)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    // The panel honours PYTHON / npm_config_python / UV_PYTHON from its own
    // environment as the operator's choice, so a test JVM that inherits them
    // makes "the build's own interpreter wins" pass or fail depending on the
    // shell that started Gradle. Tests state their environment explicitly.
    environment.remove("PYTHON")
    environment.remove("npm_config_python")
    environment.remove("UV_PYTHON")
    environment.remove("HDSL_PYTHON")
    // 全套用例跑在一个 fork 的 JVM 里，而 Gradle 的默认上限是 512m——本机峰值在
    // 256–384m 之间（256m 会 OOM），正好卡在默认值边上，于是 CI 上（核数不同、GC 行为
    // 不同）翻过去成了 `java.lang.OutOfMemoryError: Java heap space`。给一个有富余的界：
    // 跑得动就还是几分钟跑完，跑不动时也仍然是「堆不够」而不是随机红。
    maxHeapSize = "2g"
    testLogging {
        events("passed", "failed", "skipped")
        // Failure output carries the full exception, assertion message included: without it a
        // red test in CI logs only its line number, and the reason is unrecoverable.
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
    // A bound on every test, so a machine that cannot run one fails in minutes instead of holding
    // the runner. The name matters — `junit.jupiter.execution.timeout.default` is the key JUnit
    // reads, and `…method.default` is not a key at all, which is a bound nobody reads.
    systemProperty("junit.jupiter.execution.timeout.default", "120s")
    systemProperty("junit.jupiter.execution.timeout.threaddump.enabled", "true")
    // The instance proxy forwards `Host`, which the JDK only allows once this property is set —
    // and it freezes that allow-list at the first `HttpClient` in the JVM. Production sets it at
    // boot (`Main`); the test JVM has to do the same **before any test class** gets a client,
    // otherwise whichever class happens to run first decides whether the panel's own server
    // tests can start. (That is not hypothetical: a test that talks to a local HTTP server was
    // enough to turn every `AccountApiTest` case red.)
    systemProperty("jdk.httpclient.allowRestrictedHeaders", "host")
    // The launcher keeps its state in one per-user home, and a test that writes
    // settings must not write into the one the user is running. Tests get a home
    // of their own inside the build tree, which is also what makes them able to
    // assert on what was persisted.
    systemProperty("hdsl.home", layout.buildDirectory.dir("test-home").get().asFile.absolutePath)
    // The shared home survives an interrupted run (a killed test JVM leaves its
    // instances behind, and the next run's `crud-one` becomes `crud-one-2`).
    // Start every run from an empty one; TestSupport additionally wipes it
    // before every server boot for in-run isolation.
    doFirst {
        delete(layout.buildDirectory.dir("test-home"))
    }

    // A fake `pnpm` ahead of the real one on the test PATH (see
    // src/test/resources/fake-pnpm/pnpm): it stubs out the registry download
    // of a harness install — and only while a test has written the marker
    // file — so pack installs can run end-to-end offline. Everything else is
    // delegated to the real pnpm.
    val fakePnpmBin = layout.buildDirectory.dir("fake-pnpm-bin")
    doFirst {
        val dir = fakePnpmBin.get().asFile
        dir.deleteRecursively()
        dir.mkdirs()
        // The whole fixture directory, not just the POSIX script: its Windows entry
        // point is `pnpm.cmd`, and on Windows a bare `pnpm` names nothing. Without the
        // `.cmd` the launcher's own executable resolution would skip this directory and
        // find the real pnpm further down PATH — so the tests would reach the network
        // instead of the stub, which is the one thing this fixture exists to prevent.
        project.file("src/test/resources/fake-pnpm").copyRecursively(dir, overwrite = true)
        File(dir, "pnpm").setExecutable(true)
    }
    environment("PATH", fakePnpmBin.get().asFile.absolutePath + File.pathSeparator + (System.getenv("PATH") ?: ""))
    environment("HDSL_FAKE_PNPM_MARKER", layout.buildDirectory.file("fake-pnpm.enabled").get().asFile.absolutePath)
}

// --------------------------------------------------------------- resources ---
// HMCL generates this list at build time. HDSL did the same, and HDSL-web
// keeps the task so the language list can never drift from the .properties
// files actually shipped.
val generateLanguageList by tasks.registering {
    val langDir = layout.projectDirectory.dir("src/main/resources/assets/lang")
    val outputDir = layout.buildDirectory.dir("generated/languageList")

    inputs.dir(langDir)
    outputs.dir(outputDir)

    doLast {
        val tags = sortedSetOf<String>()
        langDir.asFile.listFiles()?.forEach { file ->
            val name = file.name
            if (name.startsWith("I18N") && name.endsWith(".properties")) {
                val tag = name.removePrefix("I18N").removeSuffix(".properties").removePrefix("_")
                tags.add(if (tag.isEmpty()) "en" else tag.replace('_', '-'))
            }
        }
        val target = outputDir.get().dir("assets/lang").file("languages.json").asFile
        target.parentFile.mkdirs()
        target.writeText(tags.joinToString(prefix = "[", postfix = "]", separator = ", ") { "\"" + it + "\"" })
    }
}

sourceSets.main {
    resources.srcDir(generateLanguageList)
    // 与 studio 子项目共用的少量源码（附件阈值、ffmpeg 抽帧命令）。
    // 两个进程各自打包，但同一份源码保证行为与常量只有一套。
    java.srcDir("shared/src/main/java")
}

// ------------------------------------------------------------------ web UI ---
// The panel SPA lives in web/ (Vite + React). Its dist is synced into the
// resources tree before packaging so the fat jar serves it. Without npm the
// tree keeps whatever it currently holds, so Java-only builds still work.
val webDir = layout.projectDirectory.dir("web")

// Which `npm` to run is a platform question, and getting it wrong fails in a way that
// reads like a Gradle bug rather than a missing tool. A Node.js installation on Windows
// ships three files under one name: `npm` (a POSIX shell script), `npm.cmd` (the real
// shim) and `npm.ps1`. The extensionless one is a *file*, so `canExecute()` is true, but
// it is not an executable image — `CreateProcess` answers "not a valid Win32
// application" (error 193) while a bare `npm` is not found at all (error 2). The
// extension is therefore chosen by platform rather than left to the name.
val npmExecutable: String? = run {
    val names = if (File.separatorChar == '\\') listOf("npm.cmd", "npm.exe", "npm") else listOf("npm")
    System.getenv("PATH")
        ?.split(File.pathSeparator)
        ?.asSequence()
        ?.filter { it.isNotBlank() }
        ?.flatMap { dir -> names.asSequence().map { File(dir, it) } }
        ?.firstOrNull { it.isFile }
        ?.absolutePath
}
val npmAvailable = npmExecutable != null

// 干净克隆直接 ./gradlew shadowJar 时自动补 npm ci：npm 安装后会在 node_modules 下写
// 隐藏锁文件 .package-lock.json，它比 package-lock.json 旧或不存在时才重装。
// 已装好的 node_modules（CI / Dockerfile 预装）直接跳过，不拖慢增量打包。
// 无 npm 的构建环境（如 Docker build 阶段）由 onlyIf 放行，继续用预置产物。
fun Project.npmCiTask(name: String, dir: org.gradle.api.file.Directory, ignoreScripts: Boolean = false) =
    tasks.register<Exec>(name) {
        val lockFile = dir.file("package-lock.json").asFile
        val installedLock = dir.file("node_modules/.package-lock.json").asFile
        onlyIf {
            npmAvailable && lockFile.isFile &&
                (!installedLock.isFile || lockFile.lastModified() > installedLock.lastModified())
        }
        group = "build"
        description = "Runs npm ci in ${dir.asFile.relativeTo(rootDir)} when node_modules is missing or outdated."
        workingDir(dir)
        commandLine(
            buildList {
                add(npmExecutable ?: "npm")
                add("ci")
                if (ignoreScripts) add("--ignore-scripts")
                add("--no-audit")
                add("--no-fund")
            }
        )
        doFirst { logger.lifecycle("Installing npm dependencies in ${dir.asFile.name} (npm ci)…") }
    }

val installWebDeps = npmCiTask("installWebDeps", webDir)
val installPiWebDeps = npmCiTask("installPiWebDeps", layout.projectDirectory.dir("brands/pi-web"))
val installPiAgegrDeps = npmCiTask("installPiAgegrDeps", layout.projectDirectory.dir("brands/pi-agegr"), ignoreScripts = true)
val installCodexWebDeps = npmCiTask("installCodexWebDeps", layout.projectDirectory.dir("brands/codex-webui"), ignoreScripts = true)

val buildWeb by tasks.registering(Exec::class) {
    dependsOn(installWebDeps)
    onlyIf { npmAvailable && webDir.file("package.json").asFile.isFile }
    group = "build"
    description = "Builds the panel SPA (npm run build in web/)."
    workingDir(webDir)
    commandLine(npmExecutable ?: "npm", "run", "build")

    inputs.dir(webDir.dir("src"))
    inputs.files(webDir.file("package.json"), webDir.file("index.html"), webDir.file("pi.html"))
    outputs.dir(webDir.dir("dist"))

    doFirst { logger.lifecycle("Building panel SPA with npm…") }
    doLast { if (!npmAvailable) logger.warn("npm not on PATH; serving the web tree as it stands") }
}

// buildWeb 的 onlyIf 会在没有 npm 时静默跳过；这时若连上一次的 dist 都没有，
// 打出来的 jar 必然缺前端、运行时每个页面都回 "not found"（Windows 裸部署实测踩过：
// 装了 JDK、没装 Node，shadowJar 33 秒"成功"，跑起来只剩光秃秃的 not found）。
// 所以单独设一个无输入输出的哨兵任务——这种任务永不 up-to-date、必定执行
// （doFirst 挂在 Sync 上会被 up-to-date 短路，实测不咬人）。
val checkWebDist by tasks.registering {
    doLast {
        if (!npmAvailable && !webDir.dir("dist").asFile.isDirectory) {
            throw GradleException(
                "web/ has no dist/ and npm is not on PATH: this jar would ship without the web frontend. " +
                    "Install Node.js (which provides npm) and rebuild, or download a release jar instead."
            )
        }
    }
}

val syncWebDist by tasks.registering(Sync::class) {
    dependsOn(buildWeb, checkWebDist)
    from(webDir.dir("dist"))
    into(layout.projectDirectory.dir("src/main/resources/web"))
}

// The legacy surface's server-side markdown renderer (web/scripts/render-markdown.mjs)
// is bundled next to the SPA. Its absence is not fatal the way a missing dist is:
// MarkdownSsr falls back to escaped <pre> when the bundle or Node is gone, so no
// sentinel task guards it.
// KaTeX 的样式与字体跟着 legacy 表面走：IE11 用 woff、现代浏览器用 woff2，
// 都是 jar 里的静态资源，服务端预渲染出来的公式不需要任何脚本。
val syncKatexAssets by tasks.registering(Sync::class) {
    dependsOn(buildWeb)
    val katex = webDir.dir("node_modules/katex/dist")
    from(katex.file("katex.min.css"))
    from(katex.dir("fonts")) { into("fonts") }
    into(layout.projectDirectory.dir("src/main/resources/web-legacy/katex"))
}

val syncWebLegacySsr by tasks.registering(Sync::class) {
    dependsOn(buildWeb)
    from(webDir.dir("dist-ssr"))
    into(layout.projectDirectory.dir("src/main/resources/web-legacy/ssr"))
}

// ------------------------------------------------------------- pi-web host ---
// pi-desktop 的 Agent Host（brands/pi-web/）打成单文件 pi-host.mjs 及其 worker
// chunk，连同许可证一起放进 jar 的 /pi-web/host/。运行时由 PiHostRuntime 解出，
// 并把 @earendil-works/* 链接到实例已安装的 Pi SDK，避免 jar 重复捆绑 200MB SDK。
val piWebDir = layout.projectDirectory.dir("brands/pi-web")

val buildPiWebHost by tasks.registering(Exec::class) {
    dependsOn(installPiWebDeps)
    onlyIf { npmAvailable && piWebDir.file("package.json").asFile.isFile }
    group = "build"
    description = "Builds the pi-desktop Agent Host bundle (brands/pi-web)."
    workingDir(piWebDir)
    commandLine(npmExecutable ?: "npm", "run", "build")

    inputs.dir(piWebDir.dir("src"))
    inputs.files(
        piWebDir.file("package.json"),
        piWebDir.file("package-lock.json"),
        piWebDir.file("tsup.web.config.ts"),
        piWebDir.file("tsconfig.json"),
    )
    outputs.dir(piWebDir.dir("out/host"))
}

val checkPiWebHost by tasks.registering {
    doLast {
        if (!piWebDir.file("out/host/manifest.json").asFile.isFile) {
            throw GradleException(
                "brands/pi-web has no out/host/manifest.json and cannot be built. " +
                    "Run `npm ci && npm run build` in brands/pi-web/ first, or the jar would lack the Pi Agent Host."
            )
        }
    }
}

val stagePiWebRuntime by tasks.registering(Sync::class) {
    dependsOn(buildPiWebHost, checkPiWebHost)
    from(piWebDir.dir("out/host")) {
        include("*.mjs", "manifest.json")
    }
    from(piWebDir.file("LICENSE"))
    from(piWebDir.file("NOTICE"))
    from(piWebDir.file("THIRD_PARTY_NOTICES.md"))
    into(layout.projectDirectory.dir("src/main/resources/pi-web/host"))
}

// agegr/pi-web Host（去 Next.js，brands/pi-agegr）打成单文件 pi-agegr-host.mjs 放进 jar 的
// /pi-web/agegr-host/，与 DLYZZT pi-desktop host 并存，供 piFrontend=agegr 使用。
val piAgegrDir = layout.projectDirectory.dir("brands/pi-agegr")
val buildPiAgegrHost by tasks.registering(Exec::class) {
    dependsOn(installPiAgegrDeps)
    onlyIf { npmAvailable && piAgegrDir.file("package.json").asFile.isFile }
    group = "build"
    description = "Builds the agegr Pi host bundle (brands/pi-agegr)."
    workingDir(piAgegrDir)
    commandLine(npmExecutable ?: "npm", "run", "build")
    inputs.dir(piAgegrDir.dir("lib"))
    inputs.dir(piAgegrDir.dir("app"))
    inputs.dir(piAgegrDir.dir("src"))
    inputs.dir(piAgegrDir.dir("shim"))
    inputs.file(piAgegrDir.file("scripts/build-host.mjs"))
    outputs.dir(piAgegrDir.dir("out/host"))
}
val checkPiAgegrHost by tasks.registering {
    doLast {
        if (!piAgegrDir.file("out/host/manifest.json").asFile.isFile) {
            throw GradleException("brands/pi-agegr has no out/host/manifest.json; run npm ci && npm run build there first.")
        }
    }
}
val stagePiAgegrRuntime by tasks.registering(Sync::class) {
    dependsOn(buildPiAgegrHost, checkPiAgegrHost)
    from(piAgegrDir.dir("out/host"))
    into(layout.projectDirectory.dir("src/main/resources/pi-web/agegr-host"))
}

// Codex Web 工作台（hipldz/codex-webui-lite 收编版，brands/codex-webui）：单个
// esbuild 后端 bundle + Vite dist 打进 jar 的 /codex-web/host/，运行时由
// CodexWebRuntime 按 manifest 物化到实例目录。
val codexWebDir = layout.projectDirectory.dir("brands/codex-webui")
val buildCodexWebHost by tasks.registering(Exec::class) {
    dependsOn(installCodexWebDeps)
    onlyIf { npmAvailable && codexWebDir.file("package.json").asFile.isFile }
    group = "build"
    description = "Builds the Codex Web host bundle (brands/codex-webui)."
    workingDir(codexWebDir)
    commandLine(npmExecutable ?: "npm", "run", "build:host")
    inputs.dir(codexWebDir.dir("server"))
    inputs.dir(codexWebDir.dir("src"))
    inputs.dir(codexWebDir.dir("scripts"))
    inputs.files(
        codexWebDir.file("package.json"),
        codexWebDir.file("index.html"),
        codexWebDir.file("vite.config.ts"),
        codexWebDir.file("tsconfig.json"),
        codexWebDir.file("tsconfig.server.json"),
    )
    outputs.dir(codexWebDir.dir("out/host"))
}
val checkCodexWebHost by tasks.registering {
    doLast {
        if (!codexWebDir.file("out/host/manifest.json").asFile.isFile) {
            throw GradleException("brands/codex-webui has no out/host/manifest.json; run npm ci && npm run build:host there first.")
        }
    }
}
val stageCodexWebRuntime by tasks.registering(Sync::class) {
    dependsOn(buildCodexWebHost, checkCodexWebHost)
    from(codexWebDir.dir("out/host"))
    into(layout.projectDirectory.dir("src/main/resources/codex-web/host"))
}

tasks.named<ProcessResources>("processResources") {
    dependsOn(syncWebDist, syncWebLegacySsr, syncKatexAssets, stageStudio, stagePiWebRuntime, stagePiAgegrRuntime, stageCodexWebRuntime)
    // 发行物要自带许可证与声明：GPLv3 §4/§5 要求随二进制一并传递许可证并保留声明，
    // HMCL 的附加条款（§7(b)）要求保留其版权与修改声明。依赖的 META-INF 里只有
    // 各自的 licence，没有本项目这一份，所以从仓库根显式带进 jar。
    from(layout.projectDirectory.file("LICENSE"))
    from(layout.projectDirectory.file("NOTICE"))
}

// ------------------------------------------------------------- HDSL Studio ---
// 面板自带分发形态（docs/studio.md §12.1）：树内 studio/ 目录就是它的源码
// （项目中的项目），构建面板时顺手出一份 studio.jar，打进 jar 的 /studio/ 下，
// 安装 = 解出即完成（零下载）。-PstudioDir= 可指到树外的独立仓库（分离开发时用），
// -PskipStudio 或目录缺失时静默跳过。
val studioDir = File(providers.gradleProperty("studioDir").getOrElse("studio"))
val studioBundled = studioDir.isDirectory && !project.hasProperty("skipStudio")

val buildStudio by tasks.registering(Exec::class) {
    onlyIf { studioBundled }
    group = "build"
    description = "Builds HDSL Studio (gradlew jar in the adjacent studio repo)."
    workingDir(studioDir)
    // Studio 只出 API 后端；界面在面板 SPA 里（web/src/studio/），不再有 npm 步骤。
    // 版本必须跟面板走：内嵌 release 的版本号与哈希是安装/升级的判据，留成默认的
    // `0.1.0-dev` 会让每个正式版都自称开发版。
    val releaseVersion = (findProperty("releaseVersion") as String?)?.takeIf { it.isNotBlank() }
    val studioArgs = if (releaseVersion != null) " -PreleaseVersion=$releaseVersion" else ""
    commandLine("sh", "-c", "./gradlew jar --console=plain$studioArgs")
    inputs.property("releaseVersion", releaseVersion ?: "")
    inputs.dir(File(studioDir, "src"))
    // Studio 的 sourceSet 还编译根 shared/ 下的共用源码（附件阈值、抽帧命令）；
    // 不把这里列成输入，改了 shared/ 却继续用上一个 studio.jar。
    val sharedSource = File(project.rootDir, "shared/src")
    if (sharedSource.isDirectory) inputs.dir(sharedSource)
    outputs.file(File(studioDir, "build/libs/studio.jar"))
    doLast { if (!studioBundled) logger.warn("hdsl-studio not beside the panel (or -PskipStudio); the jar ships without the Studio bundle") }
}

val stageStudio by tasks.registering(Copy::class) {
    onlyIf { studioBundled }
    dependsOn(buildStudio)
    group = "build"
    description = "Stages the Studio jar and its version file into the resources tree."
    from(File(studioDir, "build/libs/studio.jar"))
    from(File(studioDir, "build/studio-version.txt"))
    into(layout.projectDirectory.dir("src/main/resources/studio"))
}

// ------------------------------------------------- first-party plugins -----
//
// Plugins the panel ships itself live under `plugins/<name>/` as ordinary npm
// packages. Each is packed into an npm-layout tarball (a `package/` directory),
// hashed and indexed, then copied into the jar's resources. The panel's
// terminal-plugin install route reads that index, materialises the tarball and
// installs it from the file system, so a first-party plugin never needs the npm
// registry — the panel works offline.
//
// Packing is a Gradle Tar task rather than `npm pack`: the build already
// tolerates a machine without npm (see buildWeb), and a plugin that could only
// be packaged with npm would leave that machine with a jar that has no plugins.
val pluginRoot = layout.projectDirectory.dir("plugins")
val pluginsOutput = layout.buildDirectory.dir("first-party-plugins")

data class FirstPartyPlugin(
    val dirName: String,
    val packageName: String,
    val version: String,
    val fileName: String,
)

fun pluginManifestField(manifest: File, field: String): String? {
    val parsed = JsonSlurper().parse(manifest) as? Map<*, *> ?: return null
    return parsed[field]?.toString()
}

fun jsonQuote(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val firstPartyPlugins: List<FirstPartyPlugin> = run {
    val dirs = pluginRoot.asFile.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: emptyList()
    dirs.mapNotNull { dir ->
        val manifest = File(dir, "package.json")
        if (!manifest.isFile) return@mapNotNull null
        val name = pluginManifestField(manifest, "name") ?: return@mapNotNull null
        val version = pluginManifestField(manifest, "version") ?: return@mapNotNull null
        val stem = name.removePrefix("@").replace('/', '-')
        FirstPartyPlugin(dir.name, name, version, "$stem-$version.tgz")
    }
}

// A plugin's sources import the shared terminal toolkit by a path that is right in
// this repository (`plugins/shared`), while the installed copy carries it inside the
// package (`package/shared`) — the extra `@scope/` directory an npm install adds
// means no single relative path is right in both. Staging copies the package and
// the toolkit, then rewrites just those import specifiers.
val stageFirstPartyPlugin = firstPartyPlugins.map { plugin ->
    val camel = plugin.dirName.split('-', '_').joinToString("") { part -> part.replaceFirstChar(Char::uppercase) }
    tasks.register<Sync>("stageFirstPartyPlugin$camel") {
        group = "build"
        description = "Stages the ${plugin.packageName} first-party plugin for packing."
        val stage = layout.buildDirectory.dir("staged-plugins/${plugin.dirName}")
        into(stage)
        from(pluginRoot.dir(plugin.dirName)) {
            include("package.json", "README.md", "LICENSE", "NOTICE", "cordis.patch.yml", "bin/**", "src/**", "lib/**")
        }
        // `plugins/shared/` is the two terminals' common toolbox, not a package.
        // Copy it only into a plugin that actually imports from it: a hand-written
        // client bundle (`lib/client.js`) has no use for a terminal screen model,
        // and shipping it anyway would put reviewed-looking code in a tarball
        // that never runs it.
        val usesShared = pluginRoot.dir(plugin.dirName).asFile
            .walkTopDown()
            .any { it.isFile && it.extension in setOf("js", "mjs") &&
                (it.parentFile?.name != "test") &&
                it.readText().contains("shared/") }
        if (usesShared && pluginRoot.dir("shared").asFile.isDirectory) {
            from(pluginRoot.dir("shared")) {
                include("**/*.js")
                into("shared")
            }
        }
        inputs.dir(pluginRoot.dir(plugin.dirName))
        if (usesShared && pluginRoot.dir("shared").asFile.isDirectory) inputs.dir(pluginRoot.dir("shared"))
        outputs.dir(stage)
        doLast {
            val root = stage.get().asFile
            if (!root.isDirectory) return@doLast
            root.walkTopDown().filter { it.isFile && it.extension == "js" }.forEach { file ->
                val relative = file.relativeTo(root).invariantSeparatorsPath
                val depth = relative.count { it == '/' }
                val prefix = "../".repeat(depth)
                val text = file.readText()
                val rewritten = text.replace(
                    Regex("""(from\s+|import\(\s*)(['"])(?:\.\./)+shared/"""),
                ) { match -> match.groupValues[1] + match.groupValues[2] + prefix + "shared/" }
                if (rewritten != text) file.writeText(rewritten)
            }
        }
    }
}

val packFirstPartyPlugin = firstPartyPlugins.mapIndexed { index, plugin ->
    val camel = plugin.dirName.split('-', '_').joinToString("") { part -> part.replaceFirstChar(Char::uppercase) }
    tasks.register<Tar>("packFirstPartyPlugin$camel") {
        group = "build"
        description = "Packs the ${plugin.packageName} first-party plugin into an installable tarball."
        dependsOn(stageFirstPartyPlugin[index])
        archiveFileName.set(plugin.fileName)
        destinationDirectory.set(pluginsOutput)
        compression = Compression.GZIP
        // Reproducible: two builds of one commit produce one tarball.
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        into("package") {
            from(stageFirstPartyPlugin[index])
        }
        outputs.file(pluginsOutput.map { it.file(plugin.fileName) })
    }
}

val packageFirstPartyPlugins by tasks.registering {
    group = "build"
    description = "Packs and indexes the first-party plugins under plugins/."
    dependsOn(packFirstPartyPlugin)
    val outputDir = pluginsOutput.get().asFile
    outputs.files(
        firstPartyPlugins.map { File(outputDir, it.fileName) } + File(outputDir, "index.json")
    )
    doFirst {
        // A renamed or removed plugin leaves its old tarball here; without this it would
        // still be copied into the jar (and served next to the current index).
        val expected = firstPartyPlugins.map { it.fileName }.toSet() + "index.json"
        outputDir.listFiles()
            ?.filter { it.isFile && it.name !in expected }
            ?.forEach { it.delete() }
    }
    doLast {
        val entries = firstPartyPlugins.joinToString(",\n") { plugin ->
            val file = File(outputDir, plugin.fileName)
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(file.readBytes())
            val sha = digest.digest().joinToString("") { value -> String.format("%02x", value.toInt() and 0xff) }
            "    {\"name\": ${jsonQuote(plugin.packageName)}, \"version\": ${jsonQuote(plugin.version)}, " +
                "\"file\": ${jsonQuote(plugin.fileName)}, \"sha256\": ${jsonQuote(sha)}}"
        }
        File(outputDir, "index.json").writeText(
            "{\n  \"plugins\": [\n" + entries + "\n  ]\n}\n"
        )
        logger.lifecycle("first-party plugins: " + firstPartyPlugins.joinToString { "${it.packageName}@${it.version}" })
    }
}

tasks.named<ProcessResources>("processResources") {
    dependsOn(packageFirstPartyPlugins)
    val stagedPluginDir = layout.buildDirectory.dir("resources/main/first-party-plugins").get().asFile
    val expectedPluginFiles = firstPartyPlugins.map { it.fileName }.toSet() + "index.json"
    doFirst {
        // ProcessResources is a Copy task, not a Sync: old plugin versions deleted
        // from pluginsOutput would otherwise linger in build/resources/main and
        // keep getting packed into the jar alongside current ones.
        for (f in stagedPluginDir.listFiles() ?: emptyArray()) {
            if (f.isFile && f.name !in expectedPluginFiles) f.delete()
        }
    }
    from(pluginsOutput) { into("first-party-plugins") }
}

// The plugin's own offline check and tests, run by `gradle check` where Node is
// present. A machine without Node skips them, exactly like the SPA build.
val nodeExecutable: String? = run {
    val names = if (File.separatorChar == '\\') listOf("node.exe", "node") else listOf("node")
    System.getenv("PATH")
        ?.split(File.pathSeparator)
        ?.asSequence()
        ?.filter { it.isNotBlank() }
        ?.flatMap { dir -> names.asSequence().map { File(dir, it) } }
        ?.firstOrNull { it.isFile }
        ?.absolutePath
}

firstPartyPlugins.forEach { plugin ->
    val dir = pluginRoot.dir(plugin.dirName)
    val camel = plugin.dirName.split('-', '_').joinToString("") { part -> part.replaceFirstChar(Char::uppercase) }
    if (dir.file("scripts/check.mjs").asFile.isFile) {
        val name = "checkFirstPartyPlugin$camel"
        tasks.register<Exec>(name) {
            group = "verification"
            description = "Runs the offline check of the ${plugin.packageName} first-party plugin."
            onlyIf { nodeExecutable != null }
            workingDir(dir)
            commandLine(nodeExecutable ?: "node", "scripts/check.mjs")
        }
        tasks.named("check") { dependsOn(name) }
    }
    if (dir.dir("test").asFile.isDirectory) {
        val name = "testFirstPartyPlugin$camel"
        tasks.register<Exec>(name) {
            group = "verification"
            description = "Runs the unit tests of the ${plugin.packageName} first-party plugin."
            onlyIf { nodeExecutable != null }
            workingDir(dir)
            commandLine(nodeExecutable ?: "node", "--test")
        }
        tasks.named("check") { dependsOn(name) }
    }
}

// ------------------------------------------------------------- toolchain -----
java {
    // HDSL-web requires JDK 17+. We do not pin a toolchain so the build works
    // with whichever >= 17 JDK the developer has active.
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    // Compile against the Java 17 API even when the build runs on 21+: the jar
    // must start on a 17 JVM, and `--release` is what makes a 21-only API a
    // compile error here rather than an UnsupportedClassVersionError there.
    options.release.set(17)
    // Report every error instead of stopping at the default 100.
    options.compilerArgs.addAll(listOf("-Xmaxerrs", "10000"))
}

// The application plugin is used for its `run` task only. The launcher ships
// as a single executable shadow jar, so the distribution tasks are switched
// off rather than taught to agree about the jar this build disables.
tasks.named("distZip") { enabled = false }
tasks.named("distTar") { enabled = false }
tasks.named("startScripts") { enabled = false }
tasks.named("installDist") { enabled = false }

// ------------------------------------------------------------------ fat jar --
// The server ships as a single self-contained jar: `java -jar hdsl-web.jar`.
tasks.named<Jar>("jar") {
    enabled = false
}

tasks.named<ShadowJar>("shadowJar") {
    archiveBaseName.set("hdsl-web")
    archiveClassifier.set("")
    // Gradle 8/9 defaults DuplicatesStrategy to EXCLUDE, which silently drops duplicate
    // META-INF/services/* entries BEFORE mergeServiceFiles() sees them. That once truncated
    // the combined java.sql.Driver service entry, causing "No suitable driver found".
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
    // Dependency signatures do not survive merging, and a stale one makes the
    // JVM refuse to start.
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST")
    manifest {
        attributes(
            "Main-Class" to "org.jackhuang.hmcl.web.Main",
            "Implementation-Title" to "HDSL-web",
            "Implementation-Version" to project.version.toString(),
        )
    }
}

// ------------------------------------------------------------- 自包含可执行包 --
// docs/deployment.md §13。**jlink 与 jpackage 都不是跨平台的**：要出 Windows 的 exe
// 就得在 Windows 上跑这些任务（CI 的 windows-latest，或开发机）。这里只做「在宿主
// 平台上出宿主格式的包」，不假装能交叉编译。
//
//   ./gradlew jpackageImage       # 免安装目录（HDSL/，整个目录拷走即用）
//   ./gradlew jpackageInstaller   # 安装包（Windows: exe/msi，Linux: deb，macOS: dmg）
//
// 运行时不是 jpackage 自己 jdeps 出来的：那样会得到**最小**模块集，离线兜底跑
// Minecraft 服务端时缺 jdk.zipfs（实测，见 §13.2）。所以先按 packaging/modules.txt
// jlink 一份，再用 `--runtime-image` 交给 jpackage。

/// 模块清单：与 `PortableInstall.REQUIRED_MODULES` 读的是同一个文件。
fun packagingModules(): List<String> =
    file("src/main/resources/packaging/modules.txt").readLines()
        .map { it.substringBefore('#').trim() }
        .filter { it.isNotEmpty() }

/// jpackage 只接受 `major[.minor[.patch]]`；`0.1.0-dev` 这种带后缀的要截掉。
fun packagingVersion(): String =
    Regex("""^\d+(\.\d+)*""").find(project.version.toString())?.value ?: "0.1"

/// jpackage 的包版本：macOS 拒绝 major 为 0 的版本（"The first number in an
/// app-version cannot be zero or negative"），而面板还在 0.x。只给 **macOS 的
/// 包元数据**映射成 `1.<minor>.<patch>`——应用自己（manifest / 关于页）仍报真实
/// 版本，dmg 里显示的是这个打包版本。其它平台保持原样。
fun packagingAppVersion(isMac: Boolean): String {
    val base = packagingVersion()
    if (!isMac) {
        return base
    }
    val parts = base.split(".").map { it.toIntOrNull() ?: 0 }
    if ((parts.firstOrNull() ?: 0) != 0) {
        return base
    }
    return "1.${parts.getOrElse(1) { 0 }}.${parts.getOrElse(2) { 0 }}"
}

/// 跑 Gradle 的那个 JDK 里的工具。jlink/jpackage 必须与目标运行时同版本同平台，
/// 所以不用 PATH 上的（那可能是另一个 JDK）。
fun jdkTool(name: String): String {
    val exe = if (org.gradle.internal.os.OperatingSystem.current().isWindows) "$name.exe" else name
    val candidate = File(System.getProperty("java.home"), "bin/$exe")
    return if (candidate.isFile) candidate.absolutePath else name
}

val packagingWork = layout.buildDirectory.dir("jpackage")

/// jpackage 会把 `--input` 里的**所有**文件拷进 app/，所以只放主 jar，
/// 并改成稳定名字（`--main-jar` 要按名字找，不该跟着版本号变）。
val stagePackagingInput by tasks.registering(Copy::class) {
    group = "packaging"
    description = "把主 jar 放到 jpackage 的输入目录（改名成 hdsl-web.jar）"
    dependsOn(tasks.named("shadowJar"))
    from(tasks.named<ShadowJar>("shadowJar").flatMap { it.archiveFile }) {
        rename { "hdsl-web.jar" }
    }
    into(packagingWork.map { it.dir("input") })
}

/// Windows 要 .ico，仓库里只有 PNG。PNG 内嵌进 ICO 是 Vista 起的合法形式，
/// 所以不需要 ImageMagick（scripts/make-ico.mjs）。
val packagingIcon by tasks.registering(Exec::class) {
    group = "packaging"
    description = "从 256×256 PNG 生成 Windows 图标"
    onlyIf { org.gradle.internal.os.OperatingSystem.current().isWindows }
    val out = layout.buildDirectory.file("jpackage/hdsl.ico")
    commandLine("node", "scripts/make-ico.mjs",
        "src/main/resources/assets/img/icon@8x.png", out.get().asFile.absolutePath)
    outputs.file(out)
}

val jlinkRuntime by tasks.registering(Exec::class) {
    group = "packaging"
    description = "按 packaging/modules.txt 裁一份运行时（jpackage 用它，不用 jdeps 的最小集）"
    dependsOn(tasks.named("processResources"))
    val out = packagingWork.map { it.dir("runtime") }
    // The module list is read inside doFirst, so Gradle cannot see it as a
    // dependency by itself: without these two inputs a changed modules.txt
    // reuses the previous runtime (the task looks up-to-date).
    inputs.file(file("src/main/resources/packaging/modules.txt"))
    inputs.property("modules", packagingModules().joinToString(","))
    outputs.dir(out)
    doFirst {
        // jlink 拒绝写入已存在的目录，所以每次重建。
        delete(out)
        val modules = packagingModules()
        if (modules.isEmpty()) {
            throw GradleException("packaging/modules.txt 是空的——运行时一个模块都没有")
        }
        commandLine(listOf(jdkTool("jlink"),
            "--add-modules", modules.joinToString(","),
            "--strip-debug", "--no-man-pages", "--no-header-files",
            "--compress=zip-6",
            "--output", out.get().asFile.absolutePath))
        logger.lifecycle("jlink: ${modules.size} 个模块 → ${out.get().asFile}")
    }
}

val jpackageImage by tasks.registering(Exec::class) {
    group = "packaging"
    description = "免安装的自包含目录（整个目录拷走即用，数据落在它旁边的 data/）"
    dependsOn(stagePackagingInput, jlinkRuntime, packagingIcon)
    val dest = packagingWork.map { it.dir("out") }
    doFirst {
        delete(dest)
        val os = org.gradle.internal.os.OperatingSystem.current()
        val args = mutableListOf(
            jdkTool("jpackage"),
            "--type", "app-image",
            "--name", "HDSL",
            "--app-version", packagingAppVersion(os.isMacOsX),
            "--vendor", "HDSL-web contributors",
            "--description", "HDSL-web panel",
            "--copyright", "GPL-3.0-or-later",
            // 注意：--license-file 只对安装器有效，app-image 带它会直接报错。
            "--input", packagingWork.get().dir("input").asFile.absolutePath,
            "--main-jar", "hdsl-web.jar",
            "--main-class", "org.jackhuang.hmcl.web.Main",
            "--runtime-image", packagingWork.get().dir("runtime").asFile.absolutePath,
            "--dest", dest.get().asFile.absolutePath,
        )
        if (os.isWindows) {
            // 面板是服务：留一个控制台窗口显示日志，关掉它就等于停止面板。
            args += "--win-console"
            args += listOf("--icon", layout.buildDirectory.file("jpackage/hdsl.ico").get().asFile.absolutePath)
        } else if (os.isMacOsX) {
            // macOS 的 --icon 只认 .icns。仓库里只有 PNG，而 .icns 要用 macOS 自带的
            // iconutil 从 .iconset 生成——为了一个不关键的图标引入这一步不划算，
            // 先用 jpackage 的默认图标。要换的话在这里加 iconutil。
        } else {
            args += listOf("--icon", file("src/main/resources/assets/img/icon@8x.png").absolutePath)
        }
        commandLine(args)
        logger.lifecycle("jpackage: app-image ${packagingAppVersion(os.isMacOsX)} → ${dest.get().asFile}")
    }
}

val jpackageInstaller by tasks.registering(Exec::class) {
    group = "packaging"
    description = "安装包：Windows 出 exe（要 WiX 3.x），Linux 出 deb，macOS 出 dmg"
    dependsOn(jpackageImage)
    val dest = packagingWork.map { it.dir("installer") }
    doFirst {
        delete(dest)
        val os = org.gradle.internal.os.OperatingSystem.current()
        val type = if (os.isWindows) "exe" else if (os.isMacOsX) "dmg" else "deb"
        val args = mutableListOf(
            jdkTool("jpackage"),
            "--type", type,
            "--name", "HDSL",
            "--app-version", packagingAppVersion(os.isMacOsX),
            "--vendor", "HDSL-web contributors",
            "--description", "HDSL-web panel",
            "--copyright", "GPL-3.0-or-later",
            "--license-file", file("LICENSE").absolutePath,
            "--input", packagingWork.get().dir("input").asFile.absolutePath,
            "--main-jar", "hdsl-web.jar",
            "--main-class", "org.jackhuang.hmcl.web.Main",
            "--runtime-image", packagingWork.get().dir("runtime").asFile.absolutePath,
            "--dest", dest.get().asFile.absolutePath,
        )
        if (os.isWindows) {
            args += "--win-console"
            args += listOf("--icon", layout.buildDirectory.file("jpackage/hdsl.ico").get().asFile.absolutePath)
            // 安装目录默认在 Program Files 下，而数据要跟着程序走（§13.1）——
            // Program Files 不可写，所以安装器默认装到用户可选的位置，并在文档里
            // 说清「数据在 <安装目录>/data」。要装到 Program Files 的话请用
            // HDSL_DATA 指向一个可写目录。
            args += "--win-dir-chooser"
            args += "--win-menu"
        } else if (!os.isMacOsX) {
            args += listOf("--linux-package-name", "hdsl-web")
        }
        commandLine(args)
        logger.lifecycle("jpackage: $type ${packagingAppVersion(os.isMacOsX)} → ${dest.get().asFile}")
    }
}
