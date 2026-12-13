import java.nio.file.Files

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

android {
    namespace = "com.ailamp.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ailamp.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 12
        versionName = "1.7.0"
        testInstrumentationRunner = "com.ailamp.app.VoicePredictorSmoke"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        debug {
            if (providers.gradleProperty("isolatedNanoBotTest").orNull == "true") {
                applicationIdSuffix = ".nanobottest"
            }
        }
        release {
            isMinifyEnabled = false
        }
    }

    packaging.jniLibs.useLegacyPackaging = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

val buildPythonExecutable = providers.environmentVariable("CHAQUOPY_BUILD_PYTHON")
    .getOrElse("/usr/bin/python3")
val nanobotWheel = layout.projectDirectory.file("nanobot_ai-0.5.0-py3-none-any.whl")
val localizedNanobotWheel = layout.buildDirectory.file("localized-wheel/${nanobotWheel.asFile.name}")
val packageWebUiLocales = tasks.register<Exec>("packageWebUiLocales") {
    val script = rootProject.file("scripts/package_webui_locales.py")
    inputs.files(script, nanobotWheel, rootProject.fileTree("scripts/webui-locales"))
    outputs.file(localizedNanobotWheel)
    doFirst { localizedNanobotWheel.get().asFile.parentFile.mkdirs() }
    commandLine(buildPythonExecutable, script, nanobotWheel.asFile, localizedNanobotWheel.get().asFile)
}

val generatedVoicePython = layout.buildDirectory.dir("generated/voice-reaction-python")
val packageVoiceReaction = tasks.register<Sync>("packageVoiceReaction") {
    from(rootProject.file("scripts/voice-intro/reaction_prototype.py"))
    into(generatedVoicePython)
}

chaquopy {
    sourceSets.getByName("main").srcDir(generatedVoicePython.get().asFile)

    defaultConfig {
        version = "3.12"
        buildPython(buildPythonExecutable)
        pip {
            // Нативные wheels для Android arm64-v8a (API 24+)
            install("./pydantic_core-2.41.5-cp312-cp312-android_24_arm64_v8a.whl")
            install("./jiter-0.19.0-cp312-cp312-android_24_arm64_v8a.whl")
            install("./tiktoken-0.12.0-cp312-cp312-android_24_arm64_v8a.whl")
            install("./watchfiles-1.1.1-cp312-cp312-android_24_arm64_v8a.whl")
            install("./regex-2026.11.19-cp312-cp312-android_24_arm64_v8a.whl")
            install("./cffi-2.0.0-cp312-cp312-android_24_arm64_v8a.whl")
            install("./cryptography-46.0.7-cp312-cp312-android_24_arm64_v8a.whl")
            install("./pillow-13.0.0-cp312-cp312-android_24_arm64_v8a.whl")
            install("./primp-2.0.1-cp312-cp312-android_24_arm64_v8a.whl")
            install("./rfc3161_client-1.0.9-cp312-cp312-android_24_arm64_v8a.whl")
            install("./setproctitle-1.3.8-cp312-cp312-android_24_arm64_v8a.whl")
            install("./rpds_py-2026.9.1-cp312-cp312-android_24_arm64_v8a.whl")
            install("./pysqlite3-0.6.0+chaquopy.1-cp312-cp312-android_24_arm64_v8a.whl")
            // Pure Python
            install("./rapidfuzz-3.14.6-py3-none-any.whl")
            install("pydantic==2.12.5")
            install("jsonschema==4.23.0")
            install("mcp==1.26.0")
            install("paramiko==5.1.0")
            install("bcrypt==3.2.2")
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
        extractPackages("nanobot.web", "nanobot.channels", "alamp_memory", "voice_reaction_assets")
    }
}

// Chaquopy загружает нативные модули из ABI-архива.
// Переносим библиотеки из common в arm64-v8a до упаковки.
afterEvaluate {
    for (variant in listOf("Debug", "Release")) {
        val variantDirectory = variant.lowercase()
        val requirementsDir = layout.buildDirectory.dir("python/pip/$variantDirectory")
        tasks.named("merge${variant}PythonSources") {
            dependsOn(packageVoiceReaction)
        }
        tasks.named("install${variant}PythonRequirements") {
            dependsOn(packageWebUiLocales)
            inputs.file(localizedNanobotWheel)
            inputs.property("nativeLibraryLayout", "arm64-only")
            doLast {
                val common = requirementsDir.get().dir("common").asFile
                val arm64 = requirementsDir.get().dir("arm64-v8a").asFile
                for (library in common.walkTopDown().filter { it.isFile && it.extension == "so" }) {
                    val relativePath = library.relativeTo(common)
                    val destination = arm64.resolve(relativePath)
                    destination.parentFile.mkdirs()
                    if (destination.exists()) {
                        check(Files.mismatch(library.toPath(), destination.toPath()) == -1L) {
                            "Different native libraries at $relativePath in common and arm64-v8a"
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
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.hierynomus:smbj:0.14.0")
    implementation("com.rapid7.client:dcerpc:0.12.9")
}
