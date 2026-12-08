package com.ailamp.app

import android.content.Context
import com.chaquo.python.Python

internal data class GatewayPorts(val webUi: Int, val health: Int) {
    val webOrigin: String get() = "http://localhost:$webUi"

    fun applyToPython(python: Python) {
        val environment = checkNotNull(python.getModule("os").get("environ"))
        environment.callAttr("__setitem__", WEB_UI_ENV, webUi.toString())
        environment.callAttr("__setitem__", HEALTH_ENV, health.toString())
    }

    companion object {
        private const val WEB_UI_ENV = "ALAMP_WEBUI_PORT"
        private const val HEALTH_ENV = "ALAMP_HEALTH_PORT"

        fun read(context: Context): GatewayPorts {
            val mobile = PortableAgentSettings.readConfig(context)
                .optJSONObject("profiles")?.optJSONObject("mobile")
            fun port(variable: String, key: String, default: Int): Int =
                System.getenv(variable)?.toIntOrNull()?.takeIf { it in 1024..65535 }
                    ?: (mobile?.opt(key) as? Int)?.takeIf { it in 1024..65535 }
                    ?: default
            return GatewayPorts(port(WEB_UI_ENV, "webui_port", 8766), port(HEALTH_ENV, "health_port", 18791))
        }
    }
}
