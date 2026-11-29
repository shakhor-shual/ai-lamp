package com.ailamp.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.RadioGroup
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.LocaleManagerCompat
import androidx.core.view.isVisible
import com.chaquo.python.Python
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.Collator
import java.util.Locale
import java.util.UUID

class AgentProfileActivity : AppCompatActivity() {
    companion object {
        const val EDIT_USER = "edit_user"
    }

    private data class Profile(val fields: JSONObject, val avatar: Bitmap?)

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) selectAvatar(uri)
    }
    private lateinit var nameField: EditText
    private lateinit var nameKey: String
    private lateinit var languageButton: Button
    private var languageCode: String? = null
    private lateinit var gender: RadioGroup
    private lateinit var genderKey: String
    private var editUser = false
    private val genderCodes = mapOf(R.id.profile_gender_male to "male", R.id.profile_gender_female to "female")
    private lateinit var avatar: ImageView
    private lateinit var uuid: TextView
    private lateinit var status: TextView
    private lateinit var generate: Button
    private lateinit var choose: Button
    private lateinit var save: Button
    private var avatarBytes: ByteArray? = null
    private var avatarPreview: Bitmap? = null
    private var originalFields: List<String>? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_agent_profile)
        editUser = intent.getBooleanExtra(EDIT_USER, false)
        findViewById<TextView>(R.id.profile_heading)
            .setText(if (editUser) R.string.profile_user else R.string.profile_assistant)
        title = getString(if (editUser) R.string.profile_user else R.string.profile_assistant)
        findViewById<View>(R.id.profile_avatar_section).isVisible = !editUser
        findViewById<View>(R.id.profile_uuid_section).isVisible = !editUser
        findViewById<View>(R.id.profile_language_section).isVisible = !editUser
        nameField = findViewById(R.id.profile_name)
        nameKey = if (editUser) "user_name" else "agent_name"
        languageButton = findViewById(R.id.profile_language)
        languageButton.setOnClickListener { chooseLanguage() }
        gender = findViewById(R.id.profile_gender)
        genderKey = if (editUser) "user_gender" else "agent_gender"
        avatar = findViewById(R.id.profile_avatar)
        uuid = findViewById(R.id.profile_uuid)
        status = findViewById(R.id.profile_status)
        generate = findViewById(R.id.profile_generate_uuid)
        choose = findViewById(R.id.profile_choose_avatar)
        save = findViewById(R.id.profile_save)

        findViewById<View>(R.id.profile_close).setOnClickListener { requestClose() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = requestClose()
        })
        generate.setOnClickListener {
            val candidate = "AMI-${UUID.randomUUID()}"
            perform {
                val profile = withContext(Dispatchers.IO) { queryProfile("generate", candidate = candidate) }
                renderUuid(profile.fields)
                showStatus()
            }
        }
        choose.setOnClickListener { picker.launch(arrayOf("image/*")) }
        save.setOnClickListener { saveProfile() }
        showStatus(R.string.profile_loading)
        perform {
            val profile = withContext(Dispatchers.IO) { queryProfile("read") }
            if (profile.fields.optBoolean("profile_unavailable")) {
                showStatus(R.string.profile_missing_table)
            } else {
                renderProfile(profile)
                showStatus()
            }
        }
    }

    private fun saveProfile() {
        val payload = JSONObject()
        payload.put(nameKey, nameField.text.toString().trim().ifEmpty { null } ?: JSONObject.NULL)
        if (!editUser) payload.put("agent_language", languageCode ?: JSONObject.NULL)
        genderCodes[gender.checkedRadioButtonId]?.let { payload.put(genderKey, it) }
        val bytes = avatarBytes
        val action = if (bytes == null) "keep" else "replace"
        perform {
            renderProfile(withContext(Dispatchers.IO) { queryProfile("save", payload.toString(), action, bytes) })
            showStatus(R.string.profile_saved)
        }
    }

    private fun queryProfile(
        operation: String, payload: String = "{}", avatarAction: String = "keep", bytes: ByteArray? = null,
        candidate: String = "",
    ): Profile {
        val profile = Python.getInstance().getModule("start_gateway")
            .callAttr("agent_profile", operation, payload, avatarAction, bytes, candidate).asList()
        val metadata = JSONObject(profile[0].toString())
        val image = if (editUser) null else profile[1]?.toJava(ByteArray::class.java)
        return Profile(metadata, image?.let(::decodeAgentAvatar))
    }

    private fun renderProfile(profile: Profile) {
        nameField.setText(if (profile.fields.isNull(nameKey)) "" else profile.fields.optString(nameKey))
        languageCode = if (editUser || profile.fields.isNull("agent_language")) null
            else profile.fields.optString("agent_language").takeIf { it.isNotBlank() }
        renderLanguage()
        val selected = genderCodes.entries.firstOrNull { it.value == profile.fields.optString(genderKey) }
        if (selected == null) gender.clearCheck() else gender.check(selected.key)
        originalFields = currentFields()
        avatarBytes = null
        avatarPreview = profile.avatar
        renderUuid(profile.fields)
        renderAvatar()
    }

    private fun renderUuid(profile: JSONObject) {
        val id = if (profile.isNull("ami_uuid")) "" else profile.optString("ami_uuid")
        uuid.isVisible = id.isNotBlank()
        generate.isVisible = !uuid.isVisible
        if (uuid.isVisible) uuid.text = getString(R.string.profile_uuid_value, id)
    }

    private fun renderLanguage() {
        val code = languageCode
        val locale = code?.let { Locale.forLanguageTag(it.replace('_', '-')) }
        val label = locale?.takeIf { it.language.isNotEmpty() && it.hasKnownLanguage() }
            ?.getDisplayName(resources.configuration.locales[0])
        languageButton.text = label ?: code ?: systemLanguageLabel()
    }

    private fun systemLanguageLabel(): String {
        val locale = LocaleManagerCompat.getSystemLocales(this)[0]
        val language = locale?.getDisplayLanguage(resources.configuration.locales[0])
        return if (language.isNullOrBlank()) getString(R.string.profile_language_system)
        else getString(R.string.profile_language_system_named, language)
    }

    private fun Locale.hasKnownLanguage(): Boolean =
        runCatching { getISO3Language().isNotEmpty() }.getOrDefault(false)

    private fun chooseLanguage() {
        val displayLocale = resources.configuration.locales[0]
        val languages = Locale.getISOLanguages().map(Locale::forLanguageTag)
            .distinctBy { it.toLanguageTag() }
            .sortedWith(compareBy(Collator.getInstance(displayLocale)) { it.getDisplayLanguage(displayLocale) })
        val labels = listOf(systemLanguageLabel()) +
            languages.map { it.getDisplayLanguage(displayLocale) }
        val selected = languages.indexOfFirst { it.toLanguageTag().equals(languageCode, ignoreCase = true) } + 1
        AlertDialog.Builder(this)
            .setTitle(R.string.profile_language)
            .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, index ->
                languageCode = languages.getOrNull(index - 1)?.toLanguageTag()
                renderLanguage()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun renderAvatar() {
        val bitmap = avatarPreview
        if (bitmap == null) avatar.setImageResource(R.drawable.voice_agent_avatar)
        else avatar.setImageBitmap(bitmap)
    }

    private fun selectAvatar(uri: Uri) = perform(R.string.profile_avatar_error) {
        val picture = withContext(Dispatchers.IO) { decodePhoto(uri) }
        val crop = AvatarCropView(this, picture).apply {
            contentDescription = getString(R.string.profile_crop_hint)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.profile_crop)
            .setView(crop)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.profile_use_avatar) { _, _ ->
                perform(R.string.profile_avatar_error) {
                    val preview = crop.crop()
                    val encoded = withContext(Dispatchers.Default) { encodeAvatar(preview) }
                    avatarBytes = encoded
                    avatarPreview = preview
                    renderAvatar()
                    showStatus()
                }
            }
            .show()
    }

    private fun decodePhoto(uri: Uri): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val largest = maxOf(info.size.width, info.size.height)
                if (largest > 2048) {
                    decoder.setTargetSize(
                        (info.size.width * 2048L / largest).toInt().coerceAtLeast(1),
                        (info.size.height * 2048L / largest).toInt().coerceAtLeast(1),
                    )
                }
            }
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        check(options.outWidth > 0 && options.outHeight > 0)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 2048) options.inSampleSize *= 2
        val bitmap = checkNotNull(contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) })
        val orientation = runCatching {
            contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull()
        val matrix = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { setScale(-1f, 1f); postRotate(270f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { setScale(-1f, 1f); postRotate(90f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(270f)
            }
        }
        return if (matrix.isIdentity) bitmap else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    @Suppress("DEPRECATION")
    private fun encodeAvatar(bitmap: Bitmap): ByteArray {
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
            else Bitmap.CompressFormat.WEBP
        val output = ByteArrayOutputStream()
        for (quality in listOf(85, 70, 55, 40, 25)) {
            output.reset()
            check(bitmap.compress(format, quality, output))
            if (output.size() <= 256 * 1024) return output.toByteArray()
        }
        error("Encoded avatar exceeds size limit")
    }

    private fun perform(errorId: Int = R.string.profile_error, operation: suspend () -> Unit) {
        if (busy) return
        busy = true
        updateControls()
        scope.launch {
            try {
                operation()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                showStatus(errorId)
            } finally {
                busy = false
                if (!isDestroyed) updateControls()
            }
        }
    }

    private fun updateControls() {
        val enabled = !busy && originalFields != null
        nameField.isEnabled = enabled
        genderCodes.keys.forEach { gender.findViewById<View>(it).isEnabled = enabled }
        listOf(generate, choose, languageButton, save).forEach { it.isEnabled = enabled }
    }

    private fun showStatus(message: Int? = null) {
        status.isVisible = message != null
        status.text = message?.let(::getString).orEmpty()
    }

    private fun currentFields() = listOf(nameField.text.toString(), languageCode.orEmpty(), gender.checkedRadioButtonId.toString())

    private fun requestClose() {
        if (busy) return
        if (avatarBytes == null && (originalFields == null || originalFields == currentFields())) {
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.editor_discard_title)
            .setNegativeButton(R.string.editor_stay, null)
            .setPositiveButton(R.string.editor_discard) { _, _ -> finish() }
            .show()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
