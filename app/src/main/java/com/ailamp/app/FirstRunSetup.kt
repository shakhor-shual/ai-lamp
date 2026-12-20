package com.ailamp.app

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.app.LocaleManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.chaquo.python.Python
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.Collator
import java.util.Locale

private const val AI_LAMP_PROJECT_URL = "https://github.com/shakhor-shual/ai-lamp"
private const val NANOBOT_PROJECT_URL = "https://github.com/HKUDS/nanobot"

private fun googleSearch(query: String): Uri = Uri.parse("https://www.google.com/search").buildUpon()
    .appendQueryParameter("q", query)
    .build()

private fun MainActivity.openIntroLink(uri: Uri) {
    try {
        startActivity(Intent(Intent.ACTION_VIEW, uri))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, R.string.intro_api_key_browser_missing, Toast.LENGTH_SHORT).show()
    }
}

internal fun MainActivity.confirmModelSetupLater(onConfirm: () -> Unit) {
    AlertDialog.Builder(this)
        .setTitle(R.string.intro_setup_later)
        .setMessage(R.string.intro_setup_later_warning)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(R.string.intro_setup_later) { _, _ -> onConfirm() }
        .show()
}

internal fun MainActivity.showFirstRunApiKeyHelp(
    onBack: () -> Unit,
    onLater: () -> Unit,
    onContinue: () -> Unit,
) {
    val content = setupColumn()
    content.setupText(R.string.intro_api_key_body)
    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.intro_api_key_title)
        .setView(ScrollView(this).apply { addView(content) })
        .setOnCancelListener { onBack() }
        .create()

    val search = googleSearch(getString(R.string.intro_api_key_query, AI_LAMP_PROJECT_URL))
    for ((label, uri) in listOf(
        R.string.intro_api_key_help to search,
        R.string.intro_api_key_openrouter to Uri.parse("https://openrouter.ai/settings/keys"),
    )) {
        content.addView(Button(this).apply {
            isAllCaps = false
            setText(label)
            setOnClickListener { openIntroLink(uri) }
        })
    }
    content.addView(Button(this).apply {
        isAllCaps = false
        setText(R.string.intro_api_key_continue)
        setOnClickListener {
            dialog.dismiss()
            onContinue()
        }
    })
    content.addView(Button(this).apply {
        isAllCaps = false
        setText(R.string.intro_setup_later)
        setOnClickListener {
            confirmModelSetupLater {
                dialog.dismiss()
                onLater()
            }
        }
    })
    dialog.show()
}

internal fun MainActivity.showFirstRunIntro(
    returning: Boolean,
    onStart: () -> Unit,
    onLater: () -> Unit,
    onImport: () -> Unit,
    onReceive: () -> Unit,
) {
    val pages = listOf(
        IntroPage(R.string.intro_welcome, R.string.intro_welcome_body, R.mipmap.ic_launcher),
        IntroPage(R.string.intro_menu, R.string.intro_menu_body, android.R.drawable.ic_menu_preferences),
        IntroPage(R.string.voice_chat_title, R.string.intro_voice_body, android.R.drawable.ic_btn_speak_now),
        IntroPage(R.string.intro_begin, R.string.intro_begin_body, R.drawable.ic_assistant_profile),
    )
    val menuItems = listOf(
        R.string.voice_chat_title to R.string.intro_menu_voice,
        R.string.agent_management_title to R.string.intro_menu_agent,
        R.string.shell_settings_title to R.string.intro_menu_settings,
        R.string.service_diagnostics_title to R.string.intro_menu_diagnostics,
        R.string.about_title to R.string.intro_menu_about,
    )
    val surface = ContextCompat.getColor(this, R.color.shell_surface)
    val accent = ContextCompat.getColor(this, R.color.shell_accent)
    val headingColor = ContextCompat.getColor(this, R.color.shell_header)
    val dialog = Dialog(this)
    val pager = ViewPager2(this).apply { setBackgroundColor(surface) }
    pager.adapter = object : RecyclerView.Adapter<IntroPageView>() {
        override fun getItemCount() = pages.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): IntroPageView {
            val column = setupColumn().apply { gravity = Gravity.CENTER }
            val page = ScrollView(this@showFirstRunIntro).apply {
                isFillViewport = true
                isVerticalScrollBarEnabled = false
                layoutParams = ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)
                addView(column)
            }
            return IntroPageView(page, column)
        }

        override fun onBindViewHolder(holder: IntroPageView, position: Int) {
            val page = pages[position]
            val column = holder.column
            column.removeAllViews()
            column.addView(ImageView(this@showFirstRunIntro).apply {
                setImageResource(page.icon)
                if (position != 0) imageTintList = ColorStateList.valueOf(accent)
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(72), dp(72)).apply { bottomMargin = dp(14) })

            fun centeredText(text: Int, size: Float, heading: Boolean = false) =
                column.setupText(text, heading).apply {
                    textSize = size
                    gravity = Gravity.CENTER
                    setTextColor(headingColor)
                    layoutParams = LinearLayout.LayoutParams(-2, -2)
                    maxWidth = dp(520)
                    if (heading) ViewCompat.setAccessibilityHeading(this, true)
                }

            centeredText(page.title, 30f, heading = true)
            centeredText(page.body, 18f)
            if (position == 0) {
                column.addView(Button(this@showFirstRunIntro).apply {
                    setText(R.string.intro_nanobot_help)
                    isAllCaps = false
                    setOnClickListener {
                        val query = getString(R.string.intro_nanobot_query, NANOBOT_PROJECT_URL, AI_LAMP_PROJECT_URL)
                        openIntroLink(googleSearch(query))
                    }
                }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
            }
            if (position == 1) {
                menuItems.forEach { (title, detail) ->
                    centeredText(title, 17f, heading = true).setPadding(0, dp(10), 0, 0)
                    centeredText(detail, 16f).setPadding(0, dp(2), 0, 0)
                }
            }
            val indicator = LinearLayout(this@showFirstRunIntro).apply {
                gravity = Gravity.CENTER
                contentDescription = getString(R.string.intro_page, position + 1, pages.size)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            for (dot in pages.indices) {
                val size = dp(if (dot == position) 10 else 7)
                indicator.addView(View(this@showFirstRunIntro).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(accent)
                        alpha = if (dot == position) 255 else 85
                    }
                }, LinearLayout.LayoutParams(size, size).apply { setMargins(dp(5), 0, dp(5), 0) })
            }
            column.addView(indicator, LinearLayout.LayoutParams(-2, dp(36)).apply { topMargin = dp(12) })
            if (position == pages.lastIndex) {
                val actionsColumn = LinearLayout(this@showFirstRunIntro).apply {
                    orientation = LinearLayout.VERTICAL
                }
                column.addView(actionsColumn, LinearLayout.LayoutParams(-2, -2).apply {
                    topMargin = dp(16)
                })
                val actions = listOf(
                    R.string.intro_start to onStart,
                    R.string.intro_import_agent to onImport,
                    R.string.intro_receive_agent to onReceive,
                    R.string.intro_setup_later to onLater,
                )
                for ((label, action) in actions) {
                    actionsColumn.addView(Button(this@showFirstRunIntro).apply {
                        setText(label)
                        isAllCaps = false
                        textSize = 16f
                        if (label == R.string.intro_start) {
                            backgroundTintList = ColorStateList.valueOf(accent)
                            setTextColor(Color.WHITE)
                        }
                        setOnClickListener {
                            val proceed = {
                                dialog.dismiss()
                                action()
                            }
                            if (label == R.string.intro_setup_later) confirmModelSetupLater(proceed)
                            else proceed()
                        }
                    }, LinearLayout.LayoutParams(MATCH_PARENT, -2))
                }
            }
            (holder.itemView as ScrollView).scrollTo(0, 0)
        }
    }
    if (returning) pager.setCurrentItem(pages.lastIndex, false)
    dialog.setContentView(pager)
    dialog.setCancelable(false)
    dialog.show()
    dialog.window?.setLayout(MATCH_PARENT, MATCH_PARENT)
    dialog.window?.setBackgroundDrawableResource(R.color.shell_surface)
}

private data class IntroPage(val title: Int, val body: Int, val icon: Int)

private class IntroPageView(view: ScrollView, val column: LinearLayout) : RecyclerView.ViewHolder(view)

internal fun MainActivity.showFirstRunProfile(onDone: (Boolean) -> Unit) {
    val form = setupColumn()
    fun nameField(label: Int) = EditText(this).apply {
        setHint(label)
        setSingleLine(true)
        filters = arrayOf(InputFilter.LengthFilter(120))
        form.addView(this)
    }
    val userName = nameField(R.string.intro_user_name)
    val assistantName = nameField(R.string.intro_assistant_name)
    form.setupText(R.string.intro_speech_form)
    val gender = layoutInflater.inflate(R.layout.profile_response_choices, form, false) as RadioGroup
    form.addView(gender)

    val systemLocale = LocaleManagerCompat.getSystemLocales(this)[0] ?: Locale.ENGLISH
    val displayLocale = resources.configuration.locales[0]
    val available = Locale.getISOLanguages().map(Locale::forLanguageTag)
        .distinctBy(Locale::toLanguageTag)
        .sortedWith(compareBy(Collator.getInstance(displayLocale)) { it.getDisplayLanguage(displayLocale) })
    val labels = listOf(getString(R.string.profile_language_system_named, systemLocale.getDisplayLanguage(displayLocale))) +
        available.map { it.getDisplayLanguage(displayLocale) }
    var selected = 0
    form.setupText(R.string.profile_language)
    val language = Button(this).apply {
        text = labels.first()
        setOnClickListener {
            AlertDialog.Builder(this@showFirstRunProfile)
                .setTitle(R.string.profile_language)
                .setSingleChoiceItems(labels.toTypedArray(), selected) { picker, index ->
                    selected = index
                    text = labels[index]
                    picker.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        form.addView(this)
    }
    form.setupText(R.string.profile_language_warning)
    val status = form.setupText().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.intro_personalize)
        .setView(ScrollView(this).apply { addView(form) })
        .setPositiveButton(R.string.intro_save_start, null)
        .setNegativeButton(R.string.model_setup_later, null)
        .setCancelable(false)
        .show()
    val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    val later = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
    val controls = listOf(
        save, later, userName, assistantName, language,
        gender.findViewById<View>(R.id.profile_gender_male), gender.findViewById<View>(R.id.profile_gender_female),
    )
    fun persist(personalize: Boolean) {
        val locale = available.getOrNull(selected - 1) ?: systemLocale
        val templateLanguage = locale.language.takeIf { it in setOf("en", "pl", "ru", "de", "fr", "es", "el") } ?: "en"
        val fields = JSONObject()
            .put("user_name", userName.text.toString())
            .put("agent_name", assistantName.text.toString())
            .put("agent_gender", when (gender.checkedRadioButtonId) {
                R.id.profile_gender_male -> "male"
                R.id.profile_gender_female -> "female"
                else -> JSONObject.NULL
            })
            .put("agent_language", locale.toLanguageTag())
            .put("template_locale", templateLanguage)
            .put("language_label", locale.getDisplayLanguage(Locale.forLanguageTag(templateLanguage)))
        controls.forEach { it.isEnabled = false }
        status.setText(R.string.profile_loading)
        CoroutineScope(Dispatchers.Main).launch {
            try {
                withContext(Dispatchers.IO) {
                    val gateway = Python.getInstance().getModule("start_gateway")
                    if (personalize) gateway.callAttr("personalize_first_run", fields.toString())
                    else gateway.callAttr("agent_profile", "save")
                }
                if (!isDestroyed) {
                    dialog.dismiss()
                    onDone(personalize)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (!isDestroyed) {
                    status.setText(R.string.intro_profile_failed)
                    controls.forEach { it.isEnabled = true }
                }
            }
        }
    }
    save.setOnClickListener { persist(true) }
    later.setOnClickListener { persist(false) }
}

private fun MainActivity.setupColumn() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(24), dp(20), dp(24), dp(20))
}

private fun LinearLayout.setupText(label: Int? = null, heading: Boolean = false) = TextView(context).apply {
    label?.let(::setText)
    if (heading) {
        textSize = 21f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    } else textSize = 16f
    val gap = (8 * resources.displayMetrics.density).toInt()
    setPadding(0, gap, 0, gap)
    addView(this)
}

private fun MainActivity.dp(value: Int) = (value * resources.displayMetrics.density).toInt()
