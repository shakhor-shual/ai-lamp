package com.ailamp.app

import android.view.View
import android.view.Gravity
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import com.chaquo.python.Python
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal fun MainActivity.showConnectedModels(
    request: (suspend (kind: String?, identifier: String?, remove: Boolean) -> JSONObject)? = null,
    allowRemoval: Boolean = request == null,
    onAdd: ((Boolean) -> Unit)? = null,
) {
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val padding = (20 * resources.displayMetrics.density).toInt()
        setPadding(padding, padding / 2, padding, padding / 2)
    }
    val status = TextView(this).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setText(R.string.connected_models_loading)
        form.addView(this)
    }
    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.connected_models_title)
        .setView(ScrollView(this).apply { addView(form) })
        .setNegativeButton(android.R.string.ok, null)
        .show()
    val scope = CoroutineScope(Dispatchers.Main)
    val controls = mutableListOf<View>()

    fun read() = JSONObject(
        Python.getInstance().getModule("connected_models")
            .callAttr("list_models", filesDir.absolutePath).toString()
    )

    fun render(models: JSONObject, onChange: (String, String, Boolean) -> Unit) {
        form.removeViews(1, form.childCount - 1)
        controls.clear()
        fun category(kind: String, heading: Int, addText: Int, embedding: Boolean) {
            form.addView(TextView(this).apply {
                setText(heading)
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                ViewCompat.setAccessibilityHeading(this, true)
            })
            val rows = models.optJSONArray(kind) ?: JSONArray()
            if (rows.length() == 0) {
                form.addView(TextView(this).apply { setText(R.string.connected_models_empty) })
            } else {
                for (index in 0 until rows.length()) {
                    val row = rows.getJSONObject(index)
                    val identifier = row.getString("id")
                    val hint = row.optString("provider")
                    val detail = when {
                        embedding || identifier == "default" -> hint
                        else -> "$identifier · $hint"
                    }
                    val label = row.getString("model")
                    val active = row.optBoolean("active")
                    val touchTarget = (48 * resources.displayMetrics.density).toInt()
                    val button = RadioButton(this).apply {
                        text = listOf(label, detail).filter(String::isNotBlank).joinToString("\n")
                        minimumHeight = touchTarget
                        isChecked = active
                        setOnClickListener {
                            isChecked = active
                            if (!active) onChange(kind, identifier, false)
                        }
                    }
                    val remove = ImageButton(this).apply {
                        setImageResource(R.drawable.ic_remove_model)
                        contentDescription = getString(R.string.connected_models_remove, label)
                        androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
                        val attrs = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
                        background = attrs.getDrawable(0)
                        attrs.recycle()
                        setOnClickListener {
                            AlertDialog.Builder(this@showConnectedModels)
                                .setTitle(R.string.connected_models_remove_title)
                                .setMessage(getString(R.string.connected_models_remove_message, label))
                                .setNegativeButton(R.string.cancel, null)
                                .setPositiveButton(R.string.connected_models_delete) { _, _ ->
                                    onChange(kind, identifier, true)
                                }
                                .show()
                        }
                    }
                    form.addView(LinearLayout(this).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        addView(button, LinearLayout.LayoutParams(0, -2, 1f))
                        if (allowRemoval) addView(remove, LinearLayout.LayoutParams(touchTarget, touchTarget))
                    })
                    controls += button
                    if (allowRemoval) controls += remove
                }
            }
            if (onAdd == null) return
            val add = Button(this).apply {
                setText(addText)
                isAllCaps = false
                setOnClickListener {
                    dialog.dismiss()
                    onAdd(embedding)
                }
            }
            form.addView(add)
            controls += add
        }
        category("chat", R.string.connected_models_chat, R.string.chat_model_setup_title, false)
        category("embedding", R.string.connected_models_embedding, R.string.embedding_setup_title, true)
    }

    fun update(kind: String? = null, identifier: String? = null, remove: Boolean = false) {
        status.visibility = View.VISIBLE
        status.setText(R.string.connected_models_loading)
        controls.forEach { it.isEnabled = false }
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    if (request != null) return@withContext request(kind, identifier, remove)
                    val models = Python.getInstance().getModule("connected_models")
                    if (kind != null) {
                        val operation = if (remove) "remove_model" else "set_primary"
                        models.callAttr(operation, filesDir.absolutePath, kind, identifier)
                    }
                    read()
                }
                if (dialog.isShowing && !isDestroyed) {
                    val canChoose = listOf("chat", "embedding").any { (saved.optJSONArray(it)?.length() ?: 0) > 1 }
                    status.visibility = if (canChoose) View.VISIBLE else View.GONE
                    status.setText(R.string.connected_models_select)
                    render(saved, ::update)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (dialog.isShowing && !isDestroyed) {
                    status.setText(R.string.connected_models_error)
                    controls.forEach { it.isEnabled = true }
                }
            }
        }
    }
    update()
}
