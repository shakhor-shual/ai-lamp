package com.ailamp.app

import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

internal class HomeScreenControls(
    private val activity: AppCompatActivity,
    private val onSelectionChanged: () -> Unit,
) {
    companion object {
        const val COMPONENT_NAME = "com.ailamp.app.HomeScreen"
    }

    private val alias get() = ComponentName(activity.packageName, COMPONENT_NAME)
    private val homeIntent get() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
    private var homeBeforeSelection: Boolean? = null
    private val chooser = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val before = homeBeforeSelection
        homeBeforeSelection = null
        onSelectionChanged()
        if (before != null && before != selected()) {
            if (open(homeIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) activity.finish()
        }
    }

    private fun selected(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roles = activity.getSystemService(RoleManager::class.java)
            if (roles?.isRoleAvailable(RoleManager.ROLE_HOME) == true) {
                return roles.isRoleHeld(RoleManager.ROLE_HOME)
            }
        }
        return activity.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName == activity.packageName
    }

    private fun setCandidate(enabled: Boolean) {
        val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        val pm = activity.packageManager
        if (pm.getComponentEnabledSetting(alias) != state) {
            pm.setComponentEnabledSetting(alias, state, PackageManager.DONT_KILL_APP)
        }
    }

    fun refresh(): Boolean {
        val active = selected()
        if (homeBeforeSelection == null && !active &&
            activity.packageManager.getComponentEnabledSetting(alias) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
            setCandidate(false)
        }
        return active
    }

    fun configure() {
        if (selected()) {
            restore()
            return
        }
        setCandidate(true)
        val roleRequest = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            activity.getSystemService(RoleManager::class.java)
                ?.takeIf { it.isRoleAvailable(RoleManager.ROLE_HOME) }
                ?.createRequestRoleIntent(RoleManager.ROLE_HOME)
        } else null
        openChooser(roleRequest ?: Intent(Settings.ACTION_HOME_SETTINGS))
    }

    private fun restore() {
        Toast.makeText(activity, R.string.home_screen_choose_other, Toast.LENGTH_LONG).show()
        openChooser(Intent(Settings.ACTION_HOME_SETTINGS))
    }

    private fun openChooser(intent: Intent) {
        homeBeforeSelection = selected()
        for (request in listOf(intent, Intent(Settings.ACTION_SETTINGS))) {
            try {
                chooser.launch(request)
                return
            } catch (_: ActivityNotFoundException) {
                // Some TV firmwares omit a dedicated Home settings screen.
            }
        }
        homeBeforeSelection = null
        onSelectionChanged()
        Toast.makeText(activity, R.string.home_screen_settings_unavailable, Toast.LENGTH_LONG).show()
    }

    fun showMenu() {
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        activity.packageManager.getLaunchIntentForPackage("com.whatsapp")?.let { whatsapp ->
            actions += "WhatsApp" to {
                open(whatsapp)
                Unit
            }
        }
        actions += activity.getString(R.string.home_screen_android_settings) to {
            open(Intent(Settings.ACTION_SETTINGS))
            Unit
        }
        actions += activity.getString(R.string.home_screen_restore) to ::restore
        AlertDialog.Builder(activity)
            .setTitle(R.string.home_screen_title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, index -> actions[index].second() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun open(intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(activity, R.string.home_screen_settings_unavailable, Toast.LENGTH_LONG).show()
        false
    }
}
