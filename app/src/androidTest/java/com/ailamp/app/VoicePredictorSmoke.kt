package com.ailamp.app

import android.app.Activity
import android.app.Instrumentation
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.io.File

/** Exercises the packaged Python predictor on-device without a model request. */
class VoicePredictorSmoke : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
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
            val assets = File(python.getModule("voice_reaction_assets").get("__file__")!!.toString()).parentFile!!
            val workspace = File(targetContext.filesDir, ".nanobot/workspace")
            check(File(workspace, "MyStyle.json").readText() == File(assets, "lana-style.json").readText())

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
        }
        finish(outcome, result)
    }
}
