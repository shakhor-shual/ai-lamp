package com.ailamp.app

import android.content.Context
import android.provider.Settings
import com.chaquo.python.Python

internal data class GatewayPorts(val webUi: Int, val health: Int) {
    val webOrigin: String get() = "http://localhost:$webUi"

    fun applyToPython(python: Python, context: Context) {
        val environment = checkNotNull(python.getModule("os").get("environ"))
        environment.callAttr("__setitem__", WEB_UI_ENV, webUi.toString())
        environment.callAttr("__setitem__", HEALTH_ENV, health.toString())
        val bootCount = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
        environment.callAttr("__setitem__", "ALAMP_ANDROID_BOOT_COUNT",
            if (bootCount >= 0) bootCount.toString() else "")
    }

    companion object {
        private const val WEB_UI_ENV = "ALAMP_WEBUI_PORT"
        private const val HEALTH_ENV = "ALAMP_HEALTH_PORT"

        fun read(context: Context): GatewayPorts {
            val armv7Test = context.packageName.startsWith("com.ailamp.app.armv7test")
            val mobile = if (armv7Test) null else PortableAgentSettings.readDeviceConfig(context)
                .optJSONObject("profiles")?.optJSONObject("mobile")
            fun port(variable: String, key: String, default: Int): Int =
                System.getenv(variable)?.toIntOrNull()?.takeIf { it in 1024..65535 }
                    ?: (mobile?.opt(key) as? Int)?.takeIf { it in 1024..65535 }
                    ?: default
            return GatewayPorts(
                port(WEB_UI_ENV, "webui_port", if (armv7Test) 8767 else 8766),
                port(HEALTH_ENV, "health_port", if (armv7Test) 18792 else 18791),
            )
        }
    }
}
