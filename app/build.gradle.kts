import java.nio.file.Files

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

val androidAbi = providers.gradleProperty("aiLampAbi").getOrElse("arm64-v8a")
require(androidAbi in setOf("arm64-v8a", "armeabi-v7a")) { "Unsupported AI-Lamp ABI: $androidAbi" }
val isArmv7 = androidAbi == "armeabi-v7a"
val nanobotVersion = "0.5.0"
if (isArmv7) layout.buildDirectory.set(layout.projectDirectory.dir("build-armv7"))

val nativeWheelList = layout.projectDirectory.file("native-wheels/$androidAbi.txt")
val nativeWheels = providers.fileContents(nativeWheelList).asText.get().lineSequence()
    .map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.toList()

val checkAndroidNativeInputs = tasks.register("checkAndroidNativeInputs") {
    doLast {
        val expected = nativeWheels + listOf(
            "src/main/assets/sqlite-vec/$androidAbi/vec0.so",
            "src/main/jniLibs/$androidAbi/libsqlite_rsync.so",
            "src/main/jniLibs/$androidAbi/libsoftether.so",
        )
        val missing = expected.filterNot { layout.projectDirectory.file(it).asFile.isFile }
        check(missing.isEmpty()) { "Missing files for $androidAbi:\n" + missing.joinToString("\n") }
    }
}

android {
    namespace = "com.ailamp.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ailamp.app"
        val releaseApkName = if (isArmv7) "AI-Lamp-armv7.apk" else "AI-Lamp-arm64.apk"
        resValue("string", "release_apk_name", releaseApkName)
        resValue("string", "about_nanobot_version", nanobotVersion)
        minSdk = 24
        targetSdk = 34
        versionCode = 14
        versionName = "2.0.1"
        testInstrumentationRunner = "com.ailamp.app.VoicePredictorSmoke"

        ndk {
            abiFilters += listOf(androidAbi)
        }
    }

    buildTypes {
        debug {
            val isolated = providers.gradleProperty("isolatedNanoBotTest").orNull == "true"
            applicationIdSuffix = when {
                isArmv7 && isolated -> ".armv7test.nanobottest"
                isArmv7 -> ".armv7test"
                isolated -> ".nanobottest"
                else -> null
            }
        }
        release {
            isMinifyEnabled = false
        }
    }

    packaging.jniLibs.useLegacyPackaging = true

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

val buildPythonExecutable = providers.environmentVariable("CHAQUOPY_BUILD_PYTHON")
    .getOrElse("/usr/bin/python3")
val nanobotWheel = layout.projectDirectory.file("nanobot_ai-$nanobotVersion-py3-none-any.whl")
val localizedNanobotWheel = layout.buildDirectory.file("localized-wheel/${nanobotWheel.asFile.name}")
val webUiCompatDir = layout.buildDirectory.dir("webui-compat")
val webUiCompatSources = rootProject.fileTree("scripts/webui-compat") {
    include("package.json", "package-lock.json", "lower.cjs", "legacy-settings.css", "flex-gap.js")
}
val installWebUiCompat = tasks.register<Exec>("installWebUiCompat") {
    inputs.files(webUiCompatSources)
    outputs.dir(webUiCompatDir)
    workingDir(webUiCompatDir.get().asFile)
    doFirst {
        copy {
            from(webUiCompatSources)
            into(webUiCompatDir)
        }
    }
    commandLine(if (System.getProperty("os.name").startsWith("Windows")) "npm.cmd" else "npm",
                "ci", "--no-audit", "--no-fund")
}
val packageWebUiLocales = tasks.register<Exec>("packageWebUiLocales") {
    val script = rootProject.file("scripts/package_webui_locales.py")
    inputs.files(script, nanobotWheel, rootProject.fileTree("scripts/webui-locales"),
                 rootProject.file("scripts/webui_background_pack.py"), rootProject.file("scripts/webui_background_controls.js"))
    dependsOn(installWebUiCompat)
    inputs.dir(webUiCompatDir)
    outputs.file(localizedNanobotWheel)
    doFirst { localizedNanobotWheel.get().asFile.parentFile.mkdirs() }
    commandLine(buildPythonExecutable, script, nanobotWheel.asFile, localizedNanobotWheel.get().asFile,
                "--webview-modules", webUiCompatDir.get().dir("node_modules").asFile)
}

val generatedVoicePython = layout.buildDirectory.dir("generated/voice-reaction-python")
val packageVoiceReaction = tasks.register<Sync>("packageVoiceReaction") {
    from(rootProject.file("scripts/voice-intro/reaction_prototype.py"))
    from(rootProject.file("scripts/voice-intro/reaction_language_pack.py"))
    from(rootProject.file("scripts/voice-intro/voice_language_data")) {
        include("__init__.py", "*.json")
        into("voice_language_data")
    }
    if (providers.gradleProperty("bundleRussianVoiceWeights").orNull == "true") {
        from(rootProject.file("voice-weights/lana-weights.ru.v2.json.gz")) {
            into("voice_reaction_assets")
        }
    }
    into(generatedVoicePython)
}

chaquopy {
    sourceSets.getByName("main").srcDir(generatedVoicePython.get().asFile)

    defaultConfig {
        version = if (isArmv7) "3.11" else "3.12"
        buildPython(buildPythonExecutable)
        pip {
            nativeWheels.forEach { install("./$it") }
            // Pure Python
            install("./rapidfuzz-3.14.6-py3-none-any.whl")
            install("pydantic==2.12.5")
            install("jsonschema==4.23.0")
            install("mcp==1.26.0")
            install("paramiko==5.1.0")
            if (!isArmv7) install("bcrypt==3.2.2")
            install("PyNaCl==1.5.0")
            install("invoke==3.0.3")
            // Make these NanoBot channels available without installing packages in the app.
            install("discord.py==2.7.1")
            install("slack-sdk==3.49.0")
            install("slackify-markdown==0.2.4")
            install("python-telegram-bot[socks,webhooks]==22.8")
            install("python-socks[asyncio]==2.8.2")
            install("tornado==6.5.2")
            install(localizedNanobotWheel.get().asFile.absolutePath)
            install("./alamp_memory-0.1.0-py3-none-any.whl")
        }
        extractPackages("nanobot.web", "nanobot.channels", "alamp_memory", "voice_reaction_assets", "voice_language_data")
    }
}

// Chaquopy загружает нативные модули из ABI-архива.
// Переносим библиотеки из common в каталог целевого ABI до упаковки.
afterEvaluate {
    for (variant in listOf("Debug", "Release")) {
        val variantDirectory = variant.lowercase()
        if (androidAbi == "arm64-v8a") {
            // Some MediaTek firmware exports SSL_ctrl and SSL_CTX_ctrl. Give the
            // bundled OpenSSL and its Python caller private names before packaging.
            val patcher = rootProject.file("scripts/isolate_python_ssl.py")
            val targets = mapOf(
                "MiscAssets" to "assets/misc/$variantDirectory/chaquopy/stdlib-$androidAbi.imy",
                "JniLibs" to "jniLibs/$variantDirectory/$androidAbi/libssl_python.so"
            )
            for ((taskSuffix, relativePath) in targets) {
                val target = layout.buildDirectory.file("python/$relativePath")
                tasks.named("generate${variant}Python$taskSuffix") {
                    inputs.file(patcher)
                    doLast {
                        project.exec {
                            commandLine("python3", patcher, target.get().asFile)
                        }
                    }
                }
            }
        }
        val requirementsDir = layout.buildDirectory.dir("python/pip/$variantDirectory")
        tasks.named("merge${variant}PythonSources") {
            dependsOn(packageVoiceReaction)
        }
        tasks.named("install${variant}PythonRequirements") {
            dependsOn(packageWebUiLocales, checkAndroidNativeInputs)
            inputs.file(localizedNanobotWheel)
            inputs.property("nativeLibraryLayout", androidAbi)
            doLast {
                val common = requirementsDir.get().dir("common").asFile
                val abiDirectory = requirementsDir.get().dir(androidAbi).asFile
                for (library in common.walkTopDown().filter { it.isFile && it.extension == "so" }) {
                    val relativePath = library.relativeTo(common)
                    val destination = abiDirectory.resolve(relativePath)
                    destination.parentFile.mkdirs()
                    if (destination.exists()) {
                        check(Files.mismatch(library.toPath(), destination.toPath()) == -1L) {
                            "Different native libraries at $relativePath in common and $androidAbi"
                        }
                        Files.delete(library.toPath())
                    } else {
                        Files.move(library.toPath(), destination.toPath())
                    }
                }
            }
        }
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.3")
    implementation("com.wireguard.android:tunnel:1.0.20260102")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.hierynomus:smbj:0.14.0")
    implementation("com.rapid7.client:dcerpc:0.12.9")
}
