import com.android.build.api.artifact.SingleArtifact
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile
import javax.inject.Inject
import org.gradle.api.file.FileSystemOperations
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    // 插件 manifest/注册表用 kotlinx.serialization(依赖已经在 libs 里,core 也在用)
    alias(libs.plugins.kotlin.serialization)
}

// The historical jniLibs tree contains an older launcher. It is NOT an
// acceptable input. Build only this executable; no downloads or PRoot rebuild.
// A fresh compiler invocation is mandatory even on a warm Gradle cache.
@org.gradle.work.DisableCachingByDefault(because = "Rebuild the supervisor from the pinned local NDK for every package")
abstract class BuildMikarun : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val launcherSource: RegularFileProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val runtimeFiles: ConfigurableFileCollection
    @get:Input abstract val sdkRoot: Property<String>
    @get:Input abstract val fallbackNdk: Property<String>
    @get:OutputDirectory abstract val jniOutput: DirectoryProperty
    @get:OutputFile abstract val launcherDigest: RegularFileProperty
    @get:Inject abstract val commands: ExecOperations
    @get:Inject abstract val filesystem: FileSystemOperations

    @TaskAction fun build() {
        val report = launcherDigest.get().asFile
        Files.deleteIfExists(report.toPath()) // no stale proof on an aborted rebuild
        val revision = "28.2.13676358"
        val pinned = File(sdkRoot.get(), "ndk/$revision")
        val ndk = if (pinned.isDirectory || fallbackNdk.get().isBlank()) pinned else File(fallbackNdk.get())
        val properties = File(ndk, "source.properties")
        val version = Properties().apply {
            if (properties.isFile) properties.inputStream().use(::load)
        }.getProperty("Pkg.Revision")?.trim()
        check(version == revision) {
            "NO-GO: libmikarun.so requires preinstalled Android NDK $revision; " +
                "install ndk;$revision in the Android SDK or point ANDROID_NDK_HOME to that exact NDK. " +
                "No prebuilt launcher fallback."
        }
        val (host, ext) = when {
            System.getProperty("os.name").startsWith("Windows") -> "windows-x86_64" to ".exe"
            System.getProperty("os.name").startsWith("Mac") -> "darwin-x86_64" to ""
            System.getProperty("os.name").startsWith("Linux") -> "linux-x86_64" to ""
            else -> error("NO-GO: unsupported Android NDK host")
        }
        val bin = File(ndk, "toolchains/llvm/prebuilt/$host/bin")
        val stage = Files.createTempDirectory(temporaryDir.toPath(), "owned-").toFile()
        val source = launcherSource.get().asFile
        val unstripped = File(stage, "mikarun")
        val stripped = File(stage, "libmikarun.so")
        // Never export signing credentials or user-supplied compiler flags to a child.
        val nativeEnv = System.getenv().filterKeys { key ->
            key.uppercase() in setOf("SYSTEMROOT", "WINDIR", "TEMP", "TMP", "TMPDIR")
        } + mapOf("LC_ALL" to "C", "SOURCE_DATE_EPOCH" to "0", "PATH" to bin.absolutePath)
        fun tool(name: String, vararg flags: String) {
            val exe = File(bin, name + ext)
            check(exe.isFile && exe.canExecute()) { "NO-GO: missing NDK tool $name ($revision)" }
            commands.exec {
                workingDir(stage)
                setEnvironment(nativeEnv)
                commandLine(exe.absolutePath, *flags)
            }.assertNormalExitValue()
        }
        try {
            tool("clang", "--target=aarch64-linux-android30", "-O2", "-fPIE",
                "-ffile-prefix-map=${source.parent}=.", "-ffile-prefix-map=${stage.absolutePath}=.",
                "-Wno-unused-command-line-argument", "-Wall", "-Wextra", "-Werror", "-pie",
                "-Wl,-z,max-page-size=16384", "-Wl,-z,noexecstack", "-Wl,--build-id=none",
                "-o", unstripped.absolutePath, source.absolutePath)
            tool("llvm-strip", "-o", stripped.absolutePath, unstripped.absolutePath)
            check(stripped.length() in 64L..4_194_304L) { "NO-GO: invalid launcher size" }
            val bytes = stripped.readBytes()
            check(bytes.take(6) == listOf<Byte>(127, 69, 76, 70, 2, 1) &&
                bytes[16] == 3.toByte() && bytes[17] == 0.toByte() &&
                (bytes[18].toInt() and 255) == 183 && bytes[19] == 0.toByte() &&
                bytes.toString(Charsets.ISO_8859_1).run {
                    contains("--require-owned-lifetime") && contains("--plugin-reap-v1")
                }) {
                "NO-GO: expected arm64 ELF PIE with lifetime and plugin reap protocols"
            }
            check(runtimeFiles.files.map { it.name }.toSet() == setOf("libproot.so", "libproot_loader.so") &&
                runtimeFiles.files.all { it.isFile }) { "NO-GO: unexpected PRoot inputs" }
            filesystem.sync {
                into(jniOutput)
                into("arm64-v8a") {
                    from(runtimeFiles)
                    from(stripped)
                }
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            Files.createDirectories(report.parentFile.toPath())
            report.writeText(digest + "\n", Charsets.US_ASCII)
            logger.lifecycle("mikarun NDK=$revision ABI=arm64-v8a API=30 sha256=$digest")
        } finally {
            // This invocation owns exactly these two private intermediate files.
            Files.deleteIfExists(unstripped.toPath())
            Files.deleteIfExists(stripped.toPath())
            Files.deleteIfExists(stage.toPath())
        }
    }
}

@org.gradle.work.DisableCachingByDefault(because = "Check the real packaged bytes")
abstract class VerifyMikarun : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE)
    abstract val launcher: RegularFileProperty

    @TaskAction fun verify() {
        val expected = launcher.get().asFile.readBytes()
        val apks = apkDirectory.get().asFile.walkTopDown().filter { it.isFile && it.extension == "apk" }.toList()
        check(apks.isNotEmpty()) { "NO-GO: no APK available to verify" }
        for (apk in apks) ZipFile(apk).use { zip ->
            val entry = zip.entries().asSequence().filter {
                it.name.substringAfterLast('/').equals("libmikarun.so", ignoreCase = true)
            }.singleOrNull()
            check(entry != null && entry.name == "lib/arm64-v8a/libmikarun.so" &&
                entry.size == expected.size.toLong() &&
                zip.getInputStream(entry).use { it.readNBytes(expected.size + 1).contentEquals(expected) }) {
                "NO-GO: missing, duplicate or stale launcher in ${apk.name}"
            }
            logger.lifecycle("Verified ${apk.name}: exact arm64 mikarun bytes")
        }
    }
}

// 关于页上的构建编号:当前提交的短哈希;没有 git(如从源码包编译)时写 dev
val gitHash: String = runCatching {
    providers.exec { commandLine("git", "rev-parse", "--short=7", "HEAD") }.standardOutput.asText.get().trim()
}.getOrNull()?.takeIf { it.isNotEmpty() } ?: "dev"

// 可选的私有 VPS 更新源基址（仅从 gitignored 的 local.properties / Gradle 属性 / 环境变量注入，绝不写入公开源码）
val localProps: Properties = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) f.inputStream().use(::load)
}
fun secretProp(gradleKey: String, envKey: String): String =
    (providers.gradleProperty(gradleKey).orNull
        ?: localProps.getProperty(gradleKey)
        ?: System.getenv(envKey)
        ?: "").trim()

val vpsUpdateBaseUrl: String = secretProp("mika.vps.update.base", "MIKA_VPS_UPDATE_BASE").trimEnd('/')
val releaseStoreFilePath: String = secretProp("mika.release.storeFile", "MIKA_RELEASE_STORE_FILE")
val releaseStorePassword: String = secretProp("mika.release.storePassword", "MIKA_RELEASE_STORE_PASSWORD")
val releaseKeyAlias: String = secretProp("mika.release.keyAlias", "MIKA_RELEASE_KEY_ALIAS")
val releaseKeyPassword: String = secretProp("mika.release.keyPassword", "MIKA_RELEASE_KEY_PASSWORD")
val hasReleaseSigning: Boolean = releaseStoreFilePath.isNotEmpty() &&
    file(releaseStoreFilePath).isFile &&
    releaseStorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty()

android {
    namespace = "com.wangzan101.mika"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.wangzan101.mika"
        minSdk = 29
        targetSdk = 35
        versionCode = (providers.gradleProperty("mikaVersionCode").orNull ?: "84").toInt()
        versionName = providers.gradleProperty("mikaVersionName").orNull ?: "0.6.4"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "GIT_HASH", "\"$gitHash\"")
        buildConfigField("String", "VPS_UPDATE_BASE_URL", "\"${vpsUpdateBaseUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
        // 关于页版本号后的 Beta 标记;专属 Aura 版本直接展示干净版本号
        buildConfigField("boolean", "BETA", "false")
        buildConfigField("boolean", "ADB_LOGS", "false")
    }

    // Never feed src/main/jniLibs wholesale into AGP. The generated input
    // explicitly includes only two PRoot companions and the fresh launcher.
    sourceSets.getByName("main").jniLibs.setSrcDirs(emptyList<String>())
    // 沙箱程序只有 arm64 版本(jniLibs/arm64-v8a);APK 不限 ABI,别的设备照常安装、显示「此设备不支持沙箱」。
    // 沙箱程序要从 nativeLibraryDir 直接执行,安装时必须解到磁盘
    packaging {
        resources {
            excludes += listOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/11/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/17/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/21/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/23/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/**/OSGI-INF/MANIFEST.MF",
                "META-INF/BCKEY.DSA",
                "META-INF/BCKEY.SF",
                "META-INF/BC2048KE.DSA",
                "META-INF/BC2048KE.SF",
            )
        }
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/libmikarun.so" // already stripped; require byte-for-byte identity
            // 离线识别(sherpa-onnx AAR)只用 arm64-v8a;AAR 里另外几种架构的库不打进 APK,别的设备显示「此设备不支持离线识别」。
            // 按文件名前缀排除(以后版本多出的 sherpa/onnxruntime 库也排除);不整目录排除,ML Kit 等别的库这些架构照常带
            excludes += listOf("armeabi-v7a", "x86", "x86_64").flatMap { abi -> listOf("lib/$abi/libsherpa-onnx*.so", "lib/$abi/libonnxruntime*.so") }
        }
    }

    // 发布用的包(perf、release)按架构再出一份:除了全架构包,另出只带 arm64-v8a 原生库的小包。
    // 两个包代码、资源、版本号、签名都一样,只差 lib/ 下的其他架构;各自是完整 APK,不是一起安装的拆分包。
    // 产物:app-universal-<类型>.apk、app-arm64-v8a-<类型>.apk。拆分对所有构建类型生效,
    // 所以只在这次构建要出 perf/release 包时打开,单独构建调试包时产物仍是 app-debug.apk。
    splits {
        abi {
            isEnable = gradle.startParameter.taskNames.any { Regex("(?i)(perf|release)").containsMatchIn(it) }
            reset()
            include("arm64-v8a")
            isUniversalApk = true
        }
    }
    // 自带的运行环境(assets/runtime/rootfs.tar.xz,tools/sandbox/build-runtime.py 生成)已是 xz,不再压一遍
    androidResources { noCompress += "xz" }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // 评测任务集(仓库根目录 eval/tasks)打进测试包的 assets,真机评测跑器从那里读题
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("eval/tasks"))
    // Existing renderer/geometry tests keep their old inputs, never linked into the app.
    sourceSets.getByName("test").java.srcDir("src/legacyCapsuleTest/java")
    sourceSets.getByName("androidTest").java.srcDir("src/legacyCapsuleTest/java")

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFilePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        getByName("release") {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }

        // 真机验收时并排安装,保留发行版和用户数据;默认构建标识不变。
        if (providers.gradleProperty("devInstall").isPresent) getByName("debug") {
            applicationIdSuffix = ".dev"
            resValue("string", "app_name", "Mika Dev")
        }
        // 看流畅度用的包:和发布版一样不可调试(调试包不做预先编译,界面慢好几倍,手感不作数),
        // 用本机调试签名,能直接覆盖调试包、保留数据;可被性能工具采样。./gradlew :app:assemblePerf
        create("perf") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            isProfileable = true
            matchingFallbacks += "release"
            // 真机比较滑动手感也用优化包,仍覆盖 .dev 测试版并保留它的数据。
            if (providers.gradleProperty("devInstall").isPresent) {
                applicationIdSuffix = ".dev"
                resValue("string", "app_name", "Mika Dev")
            }
        }
        // 本地日志检查包：并排安装，允许 adb run-as，首次启动即记录详细 Trace。
        create("logs") {
            initWith(getByName("perf"))
            applicationIdSuffix = ".logs"
            versionNameSuffix = "-logs"
            isDebuggable = true
            isProfileable = false
            resValue("string", "app_name", "Mika Logs")
            buildConfigField("boolean", "ADB_LOGS", "true")
            matchingFallbacks += "release"
        }
    }

    // Do not inherit inbox/OTP delivery permissions from the legacy APK in either
    // side-by-side variant. Changing a settings file cannot restore an OS grant.
    if (providers.gradleProperty("devInstall").isPresent) {
        listOf("debug", "perf").forEach { variant ->
            sourceSets.getByName(variant).manifest.srcFile("src/devInstall/AndroidManifest.xml")
        }
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.protobuf.lite)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.haze)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.onnxruntime.android)
    implementation(libs.konfetti.compose)
    implementation(libs.jsch)
    implementation(libs.bcprov)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.window)
    implementation(libs.androidx.metrics.performance)
    implementation(libs.androidx.webkit)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.xz)
    implementation(libs.commonmark)
    implementation(libs.commonmark.ext.gfm.tables)
    implementation(libs.commonmark.ext.gfm.strikethrough)
    // 两种识别模型都随 APK 安装；首次使用不依赖 Play 服务下载。
    implementation(libs.mlkit.text.recognition)
    implementation(libs.mlkit.text.recognition.chinese)
    // 微信绑定二维码只在本机编码，不调用在线图片服务。
    implementation(libs.zxing.core)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    // 离线语音识别:sherpa-onnx 2.0.3(静态链接 onnxruntime),不在 Maven 上,放在 app/libs,校验值见 app/libs/README.md
    implementation(files("libs/sherpa-onnx-2.0.3-static.aar"))

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // 沙箱路径契约(core 的 testFixtures):AndroidSandbox 在 JVM 与真机上都跑同一套
    testImplementation(testFixtures(project(":core")))
    androidTestImplementation(testFixtures(project(":core")))

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    // Compose BOM 的旧传递版本在 Android 17 上调用已移除的 InputManager.getInstance。
    androidTestImplementation(libs.androidx.test.espresso)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.junit)
}

// JVM 单测只在 debug 上跑:release/perf/logs 的代码与 debug 相同,各编一遍、跑一遍只是重复(裸 :app:test 还会因此内存不够)
androidComponents {
    onVariants { variant ->
        val suffix = variant.name.replaceFirstChar { it.uppercase() }
        val sdk = sdkComponents.sdkDirectory.map { it.asFile.absolutePath }
        val digestFile = layout.buildDirectory.file("reports/mikarun/${variant.name}.sha256")
        val buildLauncher = tasks.register<BuildMikarun>("build${suffix}Mikarun") {
            launcherSource.set(layout.projectDirectory.file("src/main/cpp/mikarun/mikarun.c"))
            runtimeFiles.from("src/main/jniLibs/arm64-v8a/libproot.so", "src/main/jniLibs/arm64-v8a/libproot_loader.so")
            launcherDigest.set(digestFile)
            sdkRoot.set(sdk)
            fallbackNdk.set(providers.environmentVariable("ANDROID_NDK_HOME").orElse(""))
            outputs.upToDateWhen { false }
            outputs.doNotCacheIf("Always rebuild owned launcher") { true }
        }
        checkNotNull(variant.sources.jniLibs).addGeneratedSourceDirectory(buildLauncher, BuildMikarun::jniOutput)
        val packaged = variant.artifacts.get(SingleArtifact.APK)
        val verifyLauncher = tasks.register<VerifyMikarun>("verify${suffix}Mikarun") {
            apkDirectory.set(packaged)
            launcher.set(buildLauncher.flatMap { it.jniOutput.file("arm64-v8a/libmikarun.so") })
            outputs.upToDateWhen { false }
        }
        tasks.matching { it.name == "assemble$suffix" }.configureEach { dependsOn(verifyLauncher) }
    }
    beforeVariants { variant -> if (variant.buildType != "debug") variant.enableUnitTest = false }
}

// LicensesTest 读仓库的 licenses/THIRD_PARTY_NOTICES.md:让它参与测试的增量判断
tasks.withType<Test>().configureEach {
    maxParallelForks = 2
    inputs.file(rootProject.file("licenses/THIRD_PARTY_NOTICES.md")).withPropertyName("thirdPartyNotices")
}
