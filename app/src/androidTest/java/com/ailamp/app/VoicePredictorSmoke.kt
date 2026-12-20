package com.ailamp.app

import android.app.Activity
import android.app.Instrumentation
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.SystemClock
import com.chaquo.python.Kwarg
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Exercises the packaged Python predictor on-device without a model request. */
class VoicePredictorSmoke : Instrumentation() {
    private var testLanguagePack = false
    private var testAgentProfiles = false
    private var testSharedConnections = false

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        testLanguagePack = arguments?.getString("voice_pack") == "true"
        testAgentProfiles = arguments?.getString("agent_profiles") == "true"
        testSharedConnections = arguments?.getString("shared_connections") == "true"
        start()
    }

    override fun onStart() {
        val dir = File(targetContext.cacheDir, "voice-predictor-smoke-${System.nanoTime()}")
        val result = Bundle()
        var outcome = Activity.RESULT_OK
        try {
            check(dir.mkdirs())
            if (!Python.isStarted()) Python.start(AndroidPlatform(targetContext))
            val python = Python.getInstance()
            if (testAgentProfiles || testSharedConnections) {
                testProfileSwitch(python, testSharedConnections)
                val checked = if (testSharedConnections) "shared credentials and independent grants across agents"
                    else "switched the live gateway and returned to the original agent"
                result.putString("stream", "PASS: $checked\n")
                return
            }
            if (testLanguagePack) {
                val timings = testDownloadedPack(python, dir)
                result.putString("stream", "PASS: GitHub catalog, checked ZIP, local weights, both MyStyle templates and voice preparation\n$timings\n")
                return
            }
            val assets = File(python.getModule("voice_reaction_assets").get("__file__")!!.toString()).parentFile!!
            val workspace = File(targetContext.filesDir, ".nanobot/workspace")
            val savedBank = JSONObject(File(workspace, "MyStyle.json").readText())
            val bundledBank = JSONObject(File(assets, "lana-style.json").readText())
            check(savedBank.optInt("schemaVersion", 1) == bundledBank.getInt("schemaVersion"))
            savedBank.remove("schemaVersion")
            bundledBank.remove("schemaVersion")
            check(savedBank.toString() == bundledBank.toString())

            val dbFile = File(dir, "sessions.sqlite3")
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
                db.execSQL("CREATE TABLE messages (session_key TEXT, position INTEGER, record TEXT)")
                listOf("user" to "Продолжим работу.", "assistant" to "Хочешь, продолжим проверять отчёт?")
                    .forEachIndexed { index, (role, text) ->
                        db.execSQL("INSERT INTO messages VALUES (?, ?, ?)", arrayOf("websocket:smoke", index,
                            JSONObject().put("role", role).put("content", text).toString()))
                    }
            }
            val voice = python.getModule("voice_intro")
            voice.callAttr("warm", workspace.path, dbFile.path, "smoke", "ru")
            val prepared = checkNotNull(voice.callAttr("prepare_turn", workspace.path, dbFile.path,
                "smoke", "Да, давай дальше.", "ru")).asList()
            val spoken = prepared[0].toString()
            check(spoken == "Хорошо, продолжим. Дай мне секунду." ||
                spoken == "Да, давай дальше. Сейчас подхвачу мысль.")
            check(prepared[1].toString().contains("[Я уже сказала: «$spoken»]"))
            voice.callAttr("complete_turn", workspace.path, dbFile.path, "smoke", false,
                "Да, давай дальше.", "Хочешь, я дочитаю рассказ?", spoken, "ru")
            val next = checkNotNull(voice.callAttr("prepare_turn", workspace.path, dbFile.path,
                "smoke", "Да, продолжай.", "ru")).asList()
            check(next[0].toString() == "Хорошо, читаю дальше.")
            check(voice.callAttr("prepare_turn", dir.path, dbFile.path, null, "Привет.", "ru") == null)
            check(voice.callAttr("prepare_turn", workspace.path, dbFile.path, null, "Hello.", "en") == null)
            result.putString("stream", "PASS: packaged weights and Lana bank, SQLite warmup, follow-up, and fallback\n")
        } catch (error: Throwable) {
            outcome = Activity.RESULT_CANCELED
            result.putString("stream", "FAIL: ${error.stackTraceToString()}\n")
        } finally {
            dir.deleteRecursively()
            finish(outcome, result)
        }
    }

    private fun testProfileSwitch(python: Python, verifyConnections: Boolean) {
        check(targetContext.packageName.endsWith(".nanobottest"))
        val app = targetContext.applicationContext as AiLampApplication
        val root = targetContext.filesDir.absolutePath
        runBlocking { AgentBackgroundService.startGateway(app) }
        val gateway = python.getModule("start_gateway")
        val current = python.getModule("agent_sync_android")
        val original = checkNotNull(current.callAttr("current_agent")).toString()
        gateway.callAttr("agent_profile", "save", """{"agent_name":"Лана"}""")
        val existing = JSONArray(gateway.callAttr("list_agent_profiles", root).toString())
        val mira = (0 until existing.length()).map(existing::getJSONObject)
            .firstOrNull { it.optString("name") == "Мира" }?.getString("id")
            ?: gateway.callAttr("create_agent_profile", root, "Мира").toString()
        check(mira != original)
        val remote = python.getModule("remote_connections")
        val codec = RemoteCredentialCodec()
        fun manage(action: String, data: JSONObject = JSONObject()): JSONObject =
            JSONObject(remote.callAttr("manage", root, action, data.toString(), codec).toString())
        val connectionId = if (verifyConnections) {
            val settings = JSONObject().put("url", "https://127.0.0.1:24991").put("auth", "bearer")
            val result = manage("save", JSONObject().put("name", "Isolated connection " + System.nanoTime())
                .put("kind", "http").put("settings", settings)
                .put("secrets", JSONObject().put("api_token", "isolated-device-credential")))
            check(result.getString("status") == "ok")
            result.getString("id")
        } else null
        val grant = connectionId?.let { JSONObject().put("id", it).put("kind", "http").put("http_request", true) }
        fun seesGrant(): Boolean {
            val profiles = manage("list").getJSONArray("profiles")
            return (0 until profiles.length()).map(profiles::getJSONObject)
                .single { it.getString("id") == connectionId }.getBoolean("http_request")
        }
        try {
            if (grant != null) {
                check(manage("agent_permissions", grant).getString("status") == "ok")
                check(seesGrant())
            }
            check(gateway.callAttr("switch_agent_profile", root, mira).toBoolean())
            check(current.callAttr("current_agent")?.toString() == mira)
            check(gateway.callAttr("read_agent_voice_profile").asList()[0]?.toString() == "Мира")
            if (grant != null) {
                check(!seesGrant())
                val result = manage("load_form_secrets", JSONObject().put("id", connectionId).put("kind", "http"))
                check(result.getJSONObject("secrets").getString("api_token") == "isolated-device-credential")
            }
        } finally {
            check(gateway.callAttr("switch_agent_profile", root, original).toBoolean())
            if (grant != null) {
                check(seesGrant())
                check(manage("delete", JSONObject().put("id", connectionId)).getString("status") == "ok")
            }
        }
        check(current.callAttr("current_agent")?.toString() == original)
        check(gateway.callAttr("read_agent_voice_profile").asList()[0]?.toString() == "Лана")
    }

    private fun testDownloadedPack(python: Python, dir: File): JSONObject {
        val packDirectory = File(dir, "voice-language-packs")
        val weightsDirectory = File(dir, "voice-weights")
        val dbFile = File(dir, "sessions.sqlite3")
        val store = python.getModule("voice_pack_store")
        val voice = python.getModule("voice_intro")
        val timings = JSONObject()
        for ((gender, marker) in listOf("female" to "сказала", "male" to "сказал")) {
            val workspace = File(dir, gender)
            val started = SystemClock.elapsedRealtime()
            val installed = store.callAttr("install", packDirectory.path, workspace.path, "ru", gender).toString()
            if (gender == "female") timings.put("first_install_ms", SystemClock.elapsedRealtime() - started)
            check(installed == if (gender == "female") "installed" else "style_installed")
            val style = JSONObject(File(workspace, "MyStyle.json").readText())
            check(style.getInt("schemaVersion") == 1)
            check(style.getString("speakerGender") == gender)
            check(voice.callAttr("warm", workspace.path, dbFile.path, null, "ru", weightsDirectory.path).toBoolean())
            val prepared = checkNotNull(voice.callAttr("prepare_turn", workspace.path, dbFile.path, null,
                "Это хороший вопрос, как думаешь?", "ru")).asList()
            check(prepared[1].toString().contains("[Я уже $marker: «${prepared[0]}»]"))
        }
        check(File(packDirectory, "models").listFiles()?.count { it.name.endsWith(".json.gz") } == 1)

        val entry = JSONObject(File(packDirectory, "ru.json").readText())
        val zip = File(packDirectory, "${entry.getString("sha256")}/bundle.zip")
        val cache = File(dir, "benchmark-models")
        val paths = python.getModule("pathlib")
        val zipPath = paths.callAttr("Path", zip.path)
        val cachePath = paths.callAttr("Path", cache.path)
        val pack = python.getModule("reaction_language_pack")
        for (stage in listOf("import_pretrained_weights_ms", "load_cached_weights_ms")) {
            val started = SystemClock.elapsedRealtime()
            pack.callAttr("prepare_language_pack", zipPath, cachePath,
                Kwarg("language", "ru"), Kwarg("gender", "female"), Kwarg("require_ready", true))
            timings.put(stage, SystemClock.elapsedRealtime() - started)
            check(cache.listFiles()?.count { it.name.endsWith(".json.gz") } == 1)
        }
        return timings
    }
}
