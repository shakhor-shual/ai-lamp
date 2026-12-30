package com.ailamp.app

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import com.chaquo.python.Python
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal suspend fun MainActivity.showModelSetup(
    firstRun: Boolean,
    embedding: Boolean,
    onSaved: () -> Unit,
    onBack: () -> Unit,
    onContinueWithoutModel: (() -> Unit)? = null,
    profileId: String? = null,
) {
    val (template, module, configPath) = withContext(Dispatchers.IO) {
        val template = if (embedding) "" else assets.open("config_template.json").bufferedReader().use { it.readText() }
        val python = Python.getInstance()
        // Initialize the Android SQLite and tool adapters before loading NanoBot providers.
        val gateway = python.getModule("start_gateway")
        val module = python.getModule(if (embedding) "embedding_setup" else "model_setup")
        val configPath = profileId?.let {
            gateway.callAttr("local_model_config_path", filesDir.absolutePath, it).toString()
        }
        Triple(template, module, configPath)
    }
    val options = withContext(Dispatchers.IO) {
        val value = if (embedding) module.callAttr("provider_options", filesDir.absolutePath, configPath)
            else module.callAttr("provider_options", template, filesDir.absolutePath, configPath)
        JSONArray(value.toString())
    }
    if (isDestroyed || isFinishing) return
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val padding = (20 * resources.displayMetrics.density).toInt()
        setPadding(padding, 0, padding, 0)
    }
    fun label(text: Int) = TextView(this).apply {
        setText(text)
        form.addView(this)
    }
    fun field(hintText: Int, type: Int) = EditText(this).apply {
        setHint(hintText)
        inputType = type
        setSingleLine(true)
        form.addView(this)
    }
    fun button(text: Int) = Button(this).apply {
        setText(text)
        form.addView(this)
    }

    if (embedding) label(R.string.embedding_setup_hint)
    label(R.string.model_setup_provider)
    val providers = Spinner(this).apply {
        val names = (0 until options.length()).map { index ->
            val option = options.getJSONObject(index)
            if (option.getString("id") == "custom") getString(R.string.model_setup_custom)
            else option.getString("label")
        }
        adapter = ArrayAdapter(this@showModelSetup, android.R.layout.simple_spinner_dropdown_item, names)
        form.addView(this)
    }
    label(R.string.model_setup_address)
    val address = field(R.string.model_setup_address, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
    val reuseKey = CheckBox(this).apply {
        setText(R.string.model_setup_reuse_key)
        isChecked = true
        visibility = View.GONE
        form.addView(this)
    }
    val keyLabel = label(R.string.model_setup_key)
    val key = field(R.string.model_setup_key, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    val paste = button(R.string.model_setup_paste)
    paste.setOnClickListener {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        if (clip != null && clip.itemCount > 0) key.setText(clip.getItemAt(0).text?.toString()?.trim())
    }
    val importKey = button(R.string.model_setup_import_key)
    fun renderKeyChoice() {
        val option = options.optJSONObject(providers.selectedItemPosition)
        val canReuse = option?.optBoolean("savedKey") == true &&
            address.text.toString().trim().trimEnd('/') == option.optString("base").trimEnd('/')
        reuseKey.visibility = if (canReuse) View.VISIBLE else View.GONE
        val showInput = !canReuse || !reuseKey.isChecked
        listOf(keyLabel, key, paste, importKey).forEach { it.visibility = if (showInput) View.VISIBLE else View.GONE }
    }
    reuseKey.setOnCheckedChangeListener { _, _ -> renderKeyChoice() }
    address.doAfterTextChanged { renderKeyChoice() }
    val catalog = button(R.string.model_setup_catalog)
    label(R.string.model_setup_model)
    val model = field(R.string.model_setup_model, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    val status = TextView(this).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        form.addView(this)
    }
    val saveUnverified = button(R.string.model_setup_save_unverified).apply { visibility = View.GONE }
    var selection = -1
    providers.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>) = Unit

        override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
            if (selection == position) return
            if (selection >= 0) key.text.clear()
            selection = position
            reuseKey.isChecked = true
            address.setText(options.getJSONObject(position).getString("base"))
            model.setText(options.getJSONObject(position).optString("model"))
            status.text = ""
            saveUnverified.visibility = View.GONE
        }
    }
    val dialog = AlertDialog.Builder(this)
        .setTitle(if (embedding) R.string.embedding_setup_title else R.string.chat_model_setup_title)
        .setView(ScrollView(this).apply { addView(form) })
        .setPositiveButton(R.string.model_setup_save, null)
        .setNegativeButton(if (firstRun) R.string.intro_back else R.string.cancel) { _, _ ->
            onBack()
        }
        .setCancelable(!firstRun)
        .apply {
            if (onContinueWithoutModel != null) {
                setNeutralButton(R.string.intro_setup_later, null)
            }
        }
        .create()

    var job: Job? = null
    dialog.setOnCancelListener { onBack() }
    dialog.setOnDismissListener {
        job?.cancel()
        key.text.clear()
    }
    dialog.show()
    if (onContinueWithoutModel != null) {
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            confirmModelSetupLater {
                dialog.dismiss()
                onContinueWithoutModel()
            }
        }
    }
    val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    val dismiss = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
    val controls = listOfNotNull(providers, address, reuseKey, key, paste, importKey, catalog, model,
        save, dismiss, dialog.getButton(AlertDialog.BUTTON_NEUTRAL), saveUnverified)
    importKey.setOnClickListener {
        val providerPosition = providers.selectedItemPosition
        pickModelKey { uri ->
            CoroutineScope(Dispatchers.Main).launch {
                val imported = withContext(Dispatchers.IO) {
                    try {
                        contentResolver.openInputStream(uri)?.use { input ->
                            val buffer = ByteArray(65_537)
                            var length = 0
                            while (length < buffer.size) {
                                val count = input.read(buffer, length, buffer.size - length)
                                if (count < 0) break
                                length += count
                            }
                            if (length < buffer.size) parseModelKey(buffer.decodeToString(endIndex = length))
                            else null
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
                if (dialog.isShowing && providers.selectedItemPosition == providerPosition && key.isEnabled) {
                    if (imported == null) status.setText(R.string.model_setup_bad_key_file)
                    else {
                        key.setText(imported)
                        key.setSelection(0)
                        status.text = ""
                        saveUnverified.visibility = View.GONE
                    }
                }
            }
        }
    }
    fun submit(operation: String) {
        val option = options.optJSONObject(providers.selectedItemPosition) ?: return
        val provider = option.getString("id")
        val endpoint = address.text.toString().trim()
        val hasSavedKey = reuseKey.visibility == View.VISIBLE
        val secret = if (hasSavedKey && reuseKey.isChecked) "" else key.text.toString().trim()
        if (hasSavedKey && !reuseKey.isChecked && secret.isEmpty()) {
            status.setText(R.string.model_setup_bad_key)
            return
        }
        val modelId = model.text.toString().trim()
        saveUnverified.visibility = View.GONE
        status.setText(R.string.model_setup_wait)
        dialog.setCancelable(false)
        controls.forEach { it.isEnabled = false }
        job = CoroutineScope(Dispatchers.Main).launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    JSONObject(module.callAttr(
                        "run_setup", filesDir.absolutePath, template, operation, provider, endpoint, secret, modelId, configPath
                    ).toString())
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                JSONObject().put("error", "request")
            }
            if (isDestroyed) {
                dialog.dismiss()
                return@launch
            }
            controls.forEach { it.isEnabled = true }
            dialog.setCancelable(!firstRun)
            val error = result.optString("error")
            val models = result.optJSONArray("models")
            when {
                error.isNotEmpty() -> {
                    saveUnverified.visibility = if (result.optBoolean("canSave")) View.VISIBLE else View.GONE
                    val code = result.optInt("http")
                    status.text = when {
                        error == "dimensions" -> getString(
                            R.string.embedding_setup_dimensions, result.optInt("actual"), result.optInt("expected"),
                        )
                        error == "provider_conflict" -> getString(R.string.connected_models_provider_conflict)
                        error == "address" -> getString(R.string.model_setup_bad_address)
                        error == "key" || error == "catalog_key" || code in listOf(401, 403) ->
                            getString(R.string.model_setup_bad_key)
                        error == "model" -> getString(R.string.model_setup_missing_model)
                        error == "catalog" -> getString(R.string.model_setup_no_catalog)
                        error == "connection" -> getString(R.string.model_setup_connection)
                        error == "empty_reply" -> getString(R.string.model_setup_empty_reply)
                        error == "timeout" -> getString(R.string.model_setup_timeout)
                        error == "changed" -> getString(R.string.model_setup_changed)
                        code > 0 -> getString(R.string.model_setup_http, code)
                        embedding -> getString(R.string.embedding_setup_failed)
                        else -> getString(R.string.model_setup_failed)
                    }
                }
                models != null -> {
                    status.text = ""
                    showModelCatalog(models) { model.setText(it) }
                }
                operation != "catalog" -> {
                    dialog.dismiss()
                    onSaved()
                }
            }
        }
    }
    catalog.setOnClickListener { submit("catalog") }
    save.setOnClickListener { submit("save") }
    saveUnverified.setOnClickListener { submit("save_unverified") }
}

private data class CatalogModel(val id: String, val label: String, val contextWindow: Long?)

private fun MainActivity.showModelCatalog(models: JSONArray, onSelected: (String) -> Unit) {
    val rows = (0 until models.length()).map { index ->
        val item = models.getJSONObject(index)
        CatalogModel(
            item.getString("id"),
            item.getString("label"),
            item.optLong("context_window").takeIf { it > 0 },
        )
    }
    val search = EditText(this).apply {
        setHint(R.string.model_setup_search_models)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine(true)
    }
    val results = ListView(this)
    val adapter = object : ArrayAdapter<CatalogModel>(
        this, android.R.layout.simple_list_item_1, rows.toMutableList(),
    ) {
        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val row = checkNotNull(getItem(position))
            return (super.getView(position, recycled, parent) as TextView).apply {
                text = SpannableStringBuilder(row.label).apply {
                    val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    setSpan(StyleSpan(Typeface.BOLD), 0, length, flags)
                    if (row.label != row.id) {
                        append('\n')
                        val start = length
                        append(row.id)
                        setSpan(TypefaceSpan("monospace"), start, length, flags)
                        setSpan(RelativeSizeSpan(0.82f), start, length, flags)
                    }
                    row.contextWindow?.let { tokens ->
                        append('\n')
                        val start = length
                        append(getString(R.string.model_setup_catalog_token_limit, tokens))
                        setSpan(RelativeSizeSpan(0.82f), start, length, flags)
                    }
                }
            }
        }
    }
    results.adapter = adapter
    val empty = TextView(this).apply {
        setText(R.string.model_setup_no_matches)
        gravity = Gravity.CENTER
    }
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        isFocusableInTouchMode = true
        val padding = (20 * resources.displayMetrics.density).toInt()
        setPadding(padding, 0, padding, 0)
        addView(search)
        addView(FrameLayout(this@showModelCatalog).apply {
            addView(results, FrameLayout.LayoutParams(-1, -1))
            addView(empty, FrameLayout.LayoutParams(-1, -1))
        }, LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.45).toInt()))
    }
    results.emptyView = empty
    search.doAfterTextChanged { query ->
        val terms = query.toString().trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        val matches = rows.filter { row ->
            terms.all { row.id.contains(it, ignoreCase = true) || row.label.contains(it, ignoreCase = true) }
        }
        adapter.setNotifyOnChange(false)
        adapter.clear()
        adapter.addAll(matches)
        adapter.notifyDataSetChanged()
        if (matches.isNotEmpty()) results.setSelection(0)
    }
    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.model_setup_model)
        .setView(content)
        .setNegativeButton(R.string.cancel, null)
        .create()
    results.setOnItemClickListener { _, _, position, _ ->
        adapter.getItem(position)?.let { onSelected(it.id) }
        dialog.dismiss()
    }
    dialog.show()
    dialog.window?.setSoftInputMode(
        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
    )
    content.requestFocus()
}

internal fun parseModelKey(fileText: String): String? {
    val assignment = Regex("""(?i)^(?:export\s+)?["']?(?:[\w-]+[_-])?(?:api[_-]?key|token)["']?\s*[:=]\s*(.+)$""")
    val token = Regex("""[A-Za-z0-9._~+/=-]{8,}""")
    val lines = fileText.removePrefix("\uFEFF").lineSequence().map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
    val candidates = lines.mapNotNull { assignment.matchEntire(it)?.groupValues?.get(1) }
    val candidate = candidates.singleOrNull() ?: lines.singleOrNull()?.takeIf { candidates.isEmpty() }
    return candidate?.trim()?.removeSuffix(",")?.trim('"', '\'')?.trim()
        ?.replaceFirst(Regex("(?i)^Bearer\\s+"), "")?.takeIf(token::matches)
}
