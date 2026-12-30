package com.ailamp.app

import android.app.Activity
import android.app.Application
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import com.chaquo.python.Python
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AiLampApplication : Application() {
    internal lateinit var lanAvailability: LanAvailability
        private set

    internal val gatewayPorts by lazy { GatewayPorts.read(this) }
    internal val wireGuard by lazy { AgentWireGuard(this) }
    internal val groupRegistry by lazy { GroupRegistry(this) }
    internal val trustedWifi by lazy { TrustedWifi(this) }
    internal val remoteAgentManagement by lazy { RemoteAgentManagement(this) }
    internal val remoteAssistantName = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    internal lateinit var lanWebAccess: LanWebAccess
        private set

    internal fun refreshLanAccess() {
        if (::lanWebAccess.isInitialized) lanWebAccess.refresh()
    }

    internal fun isWireGuardAddress(address: String): Boolean =
        ::lanWebAccess.isInitialized && lanWebAccess.isWireGuardAddress(address)

    override fun onCreate() {
        super.onCreate()
        DictationAudioMute(this).restore()
        lanAvailability = LanAvailability(this)
        lanWebAccess = LanWebAccess(this)
        registerActivityLifecycleCallbacks(ApprovalIndicator())
    }
}

private class ApprovalIndicator : Application.ActivityLifecycleCallbacks {
    private var foreground: Activity? = null
    private var job: Job? = null
    private var detachBadge: (() -> Unit)? = null
    private var banner: Snackbar? = null
    private val announced = linkedSetOf<String>()

    override fun onActivityResumed(activity: Activity) {
        clear()
        if (activity is RemoteConnectionsActivity &&
            activity.intent.getStringExtra(RemoteConnectionsActivity.EXTRA_KIND) == "permissions"
        ) return
        val root = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        foreground = activity
        fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
        fun openRequests() {
            if (activity.isFinishing || activity.isDestroyed) return
            if (activity is MainActivity) activity.openAgentPermissions(review = true)
            else activity.startActivity(MainActivity.permissionsIntent(activity, review = true))
        }
        val badge = Button(activity).apply {
            isAllCaps = false
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            setTextColor(Color.WHITE)
            textSize = 17f
            minWidth = 0
            minHeight = 0
            elevation = dp(8).toFloat()
            stateListAnimator = null
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(activity, R.color.diagnostic_partial))
            }
            visibility = View.GONE
            setOnClickListener { openRequests() }
        }
        root.addView(badge, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.RIGHT).apply {
            rightMargin = dp(12)
        })
        val voice = activity.findViewById<View>(R.id.voice_chat)
        val dock = activity.findViewById<View>(R.id.voice_chat_dock)
        val web = activity.findViewById<View>(R.id.webview)
        val settings = listOf(R.id.agent_management, R.id.shell_settings, R.id.gateway_startup, R.id.agent_permissions_panel, R.id.service_diagnostics_host)
            .mapNotNull { activity.findViewById<View>(it) }
        val visible = Rect()
        val dockLocation = IntArray(2)
        val rootLocation = IntArray(2)

        fun position(): Int {
            root.getLocationOnScreen(rootLocation)
            root.getWindowVisibleDisplayFrame(visible)
            val rootBottom = rootLocation[1] + root.height
            val obscured = (rootBottom - visible.bottom).coerceAtLeast(0)
            val isChat = web?.isShown == true && voice?.isShown != true && settings.none { it.isShown }
            var bottom = obscured + (if (isChat) dp(135) else 0) + dp(12)
            if (dock?.isShown == true) {
                dock.getLocationOnScreen(dockLocation)
                val badgeRight = rootLocation[0] + root.width - dp(12)
                val badgeTop = rootBottom - bottom - dp(48)
                if (dockLocation[0] < badgeRight && dockLocation[0] + dock.width > badgeRight - dp(48)
                    && dockLocation[1] < badgeTop + dp(48) && dockLocation[1] + dock.height > badgeTop
                ) {
                    bottom = maxOf(bottom, rootBottom - dockLocation[1] + dp(8))
                }
            }
            return bottom.coerceAtMost((root.height - dp(56)).coerceAtLeast(0))
        }

        val layoutListener = ViewTreeObserver.OnPreDrawListener {
            if (badge.visibility == View.VISIBLE) {
                val target = -position().toFloat()
                if (badge.translationY != target) badge.translationY = target
            }
            true
        }
        root.viewTreeObserver.addOnPreDrawListener(layoutListener)
        detachBadge = {
            if (root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnPreDrawListener(layoutListener)
            root.removeView(badge)
        }
        job = CoroutineScope(Dispatchers.Main).launch {
            while (isActive) {
                if (Python.isStarted()) {
                    val response = AgentVpn.manage(activity, "mail_signal")
                    val values = response.optJSONArray("requests")
                    if (values != null && isActive) {
                        val ids = List(values.length()) { values.optString(it) }
                        val count = ids.size
                        val newRequest = ids.any { it !in announced }
                        val showingPermissions = activity.findViewById<View>(R.id.agent_permissions_panel)?.isShown == true
                        badge.visibility = if (count > 0 && !showingPermissions) View.VISIBLE else View.GONE
                        if (count > 0) {
                            badge.text = if (count == 1) "!" else count.toString()
                            badge.contentDescription = activity.getString(R.string.agent_approval_count, count)
                            badge.translationY = -position().toFloat()
                        } else {
                            banner?.dismiss()
                            banner = null
                        }
                        if (newRequest && !showingPermissions && activity.hasWindowFocus()) {
                            announced.addAll(ids)
                            while (announced.size > 64) announced.remove(announced.first())
                            if (voice?.isShown != true) {
                                banner?.dismiss()
                                banner = Snackbar.make(root, R.string.agent_approval_alert, Snackbar.LENGTH_LONG)
                                    .setAnchorView(badge)
                                    .setAction(R.string.agent_approval_review) { openRequests() }
                                    .also { it.show() }
                            }
                        }
                    }
                }
                delay(1500)
            }
        }
    }

    private fun clear() {
        job?.cancel()
        job = null
        banner?.dismiss()
        banner = null
        detachBadge?.invoke()
        detachBadge = null
        foreground = null
    }

    override fun onActivityPaused(activity: Activity) {
        if (foreground === activity) clear()
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (foreground === activity) clear()
    }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
