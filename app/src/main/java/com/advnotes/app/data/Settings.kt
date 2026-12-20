@file:Suppress("DEPRECATION")

package com.advnotes.app.data

import com.advnotes.app.i18n.tr

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the S Pen side button does while held. */
enum class PenButtonAction(private val en: String) { ERASER("Eraser"), LASSO("Lasso"), NONE("Nothing") ;
    /** Shown to the user, in the app language. */
    val label: String get() = tr(en)
}

/** How finger touches are treated. */
enum class FingerMode(private val en: String) {
    AUTO("Auto (draw until a pen is detected)"),
    NAVIGATE("Fingers only scroll & zoom"),
    DRAW("Fingers draw"),
;
    /** Shown to the user, in the app language. */
    val label: String get() = tr(en)
}

enum class ProviderType(val label: String, val needsKey: Boolean, val needsBaseUrl: Boolean) {
    OPENAI("OpenAI (API key)", true, false),
    CHATGPT("ChatGPT subscription (unofficial)", false, false),
    CLAUDE_CODE("Claude Code subscription (unofficial)", false, false),
    ANTHROPIC("Anthropic (API key)", true, false),
    OPENROUTER("OpenRouter", true, false),
    CUSTOM_OPENAI("Custom OpenAI-compatible", false, true),
    CUSTOM_ANTHROPIC("Custom Anthropic-compatible", false, true),
    LOCAL("On-device (llama.cpp)", false, false);

    val defaultModel: String
        get() = when (this) {
            OPENAI -> "gpt-5"
            CHATGPT -> "gpt-6.2-sol" // keep in step with ChatGptCodexClient.DEFAULT_MODEL
            CLAUDE_CODE -> "claude-opus-5-5"
            ANTHROPIC -> "claude-opus-5-5"
            OPENROUTER -> "openai/gpt-5"
            CUSTOM_OPENAI -> ""
            CUSTOM_ANTHROPIC -> ""
            LOCAL -> ""
        }
}

data class AppSettings(
    val fingerMode: FingerMode = FingerMode.AUTO,
    val penButton: PenButtonAction = PenButtonAction.ERASER,
    /** 0.3 (soft, wide range) .. 2.0 (hard) — exponent applied to raw pressure. */
    val pressureCurve: Float = 1f,
    val holdToShape: Boolean = true,
    val provider: ProviderType = ProviderType.OPENAI,
    val autoSync: Boolean = false,
    val driveAccount: String? = null,
    val localModel: String? = null,
    val localThreads: Int = 4,
    /** Handwriting → text: language name (see Handwriting.LANGUAGES) and engine. */
    val hwLanguage: String = "English",
    val hwEngine: String = "ON_DEVICE",
    /** Where the pen toolbar is docked: TOP, BOTTOM, LEFT or RIGHT. */
    val toolbarDock: String = "TOP",
    /** Side of the page the tools panel sits on (tablets): LEFT or RIGHT. */
    val panelSide: String = "RIGHT",
    /** Page navigation: ARROWS, HORIZONTAL, TWO_PAGE or VERTICAL. */
    val pageNav: String = "ARROWS",
    /** Look for a newer GitHub release when the library opens. */
    val checkUpdates: Boolean = true,
    /** Master switch: when false nothing is sent to an AI provider and AI buttons are hidden. */
    val aiEnabled: Boolean = true,
    /** "SYSTEM", "LIGHT" or "DARK". */
    val themeMode: String = "SYSTEM",
    /** Colour the app's palette is built from; 0 = wallpaper colours (Material You, Android 12+). */
    val themeSeed: Int = 0,
    /** App font: see ui/Theme.kt APP_FONTS. */
    val appFont: String = "SYSTEM",
    /** Key of an editor theme (ui/EditorThemes.kt) or "" for the palette above. */
    val editorTheme: String = "",
    /** The AI may run Python on the device (built-in MCP server). */
    val pythonTool: Boolean = true,
    /** Shows logs, the Python console, the MCP inspector and tool-call details. */
    val developerMode: Boolean = false,
    /** Paper style for pages added to an imported PDF (the PDF's own pages keep their look). */
    val pdfPaper: String = "NARROW_GRID",
    /** Import PDFs without allowing new pages to be added. */
    val pdfLockPages: Boolean = false,
    /** On opening the app during a lesson (Timetable tool), offer that subject's notebook. */
    val lessonPrompt: Boolean = true,
    /** Notify the evening before exams and homework from the Timetable tool. */
    val examReminders: Boolean = true,
    /** Check handwritten math steps as you write (AI + Python), marking each line ✓ or ✗. */
    val mathCheck: Boolean = false,
    /** Let the AI read pages so handwriting can be searched. */
    val searchIndex: Boolean = false,
)

/**
 * Non-secret preferences live in normal SharedPreferences; API keys and OAuth tokens live in
 * [EncryptedSharedPreferences] backed by the Android Keystore.
 */
@Suppress("DEPRECATION") // security-crypto is deprecated but still the simplest Keystore-backed store
class SettingsStore(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val secrets: SharedPreferences by lazy { secretsOverride?.invoke(context) ?: openSecrets(context) }

    companion object {
        /** Tests (Robolectric has no AndroidKeyStore) can substitute plain preferences here. */
        @androidx.annotation.VisibleForTesting
        var secretsOverride: ((Context) -> SharedPreferences)? = null
    }

    private fun openSecrets(context: Context): SharedPreferences = runCatching {
        val key = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            context, "secrets", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.getOrElse {
        // Keystore problems (rare, e.g. after a backup restore) – reset rather than crash.
        context.deleteSharedPreferences("secrets")
        val key = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            context, "secrets", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private val _state = MutableStateFlow(read())
    val state: StateFlow<AppSettings> = _state

    private fun read() = AppSettings(
        fingerMode = enumOr(prefs.getString("fingerMode", null), FingerMode.AUTO),
        penButton = enumOr(prefs.getString("penButton", null), PenButtonAction.ERASER),
        pressureCurve = prefs.getFloat("pressureCurve", 1f),
        holdToShape = prefs.getBoolean("holdToShape", true),
        provider = enumOr(prefs.getString("provider", null), ProviderType.OPENAI),
        autoSync = prefs.getBoolean("autoSync", false),
        driveAccount = prefs.getString("driveAccount", null),
        localModel = prefs.getString("localModel", null),
        localThreads = prefs.getInt("localThreads", 4),
        hwLanguage = prefs.getString("hwLanguage", null) ?: "English",
        hwEngine = prefs.getString("hwEngine", null) ?: "ON_DEVICE",
        toolbarDock = prefs.getString("toolbarDock", null) ?: "TOP",
        panelSide = prefs.getString("panelSide", null) ?: "RIGHT",
        pageNav = prefs.getString("pageNav", null) ?: "ARROWS",
        checkUpdates = prefs.getBoolean("checkUpdates", true),
        aiEnabled = prefs.getBoolean("aiEnabled", true),
        themeMode = prefs.getString("themeMode", null) ?: "SYSTEM",
        themeSeed = prefs.getInt("themeSeed", 0),
        appFont = prefs.getString("appFont", null) ?: "SYSTEM",
        editorTheme = prefs.getString("editorTheme", null) ?: "",
        pythonTool = prefs.getBoolean("pythonTool", true),
        developerMode = prefs.getBoolean("developerMode", false),
        pdfPaper = prefs.getString("pdfPaper", null) ?: "NARROW_GRID",
        pdfLockPages = prefs.getBoolean("pdfLockPages", false),
        lessonPrompt = prefs.getBoolean("lessonPrompt", true),
        examReminders = prefs.getBoolean("examReminders", true),
        mathCheck = prefs.getBoolean("mathCheck", false),
        searchIndex = prefs.getBoolean("searchIndex", false),
    )

    fun update(block: (AppSettings) -> AppSettings) {
        val s = block(_state.value)
        prefs.edit()
            .putString("fingerMode", s.fingerMode.name)
            .putString("penButton", s.penButton.name)
            .putFloat("pressureCurve", s.pressureCurve)
            .putBoolean("holdToShape", s.holdToShape)
            .putString("provider", s.provider.name)
            .putBoolean("autoSync", s.autoSync)
            .putString("driveAccount", s.driveAccount)
            .putString("localModel", s.localModel)
            .putInt("localThreads", s.localThreads)
            .putString("hwLanguage", s.hwLanguage)
            .putString("hwEngine", s.hwEngine)
            .putString("toolbarDock", s.toolbarDock)
            .putString("panelSide", s.panelSide)
            .putString("pageNav", s.pageNav)
            .putBoolean("checkUpdates", s.checkUpdates)
            .putBoolean("aiEnabled", s.aiEnabled)
            .putString("themeMode", s.themeMode)
            .putInt("themeSeed", s.themeSeed)
            .putString("appFont", s.appFont)
            .putString("editorTheme", s.editorTheme)
            .putBoolean("pythonTool", s.pythonTool)
            .putBoolean("developerMode", s.developerMode)
            .putString("pdfPaper", s.pdfPaper)
            .putBoolean("pdfLockPages", s.pdfLockPages)
            .putBoolean("lessonPrompt", s.lessonPrompt)
            .putBoolean("examReminders", s.examReminders)
            .putBoolean("mathCheck", s.mathCheck)
            .putBoolean("searchIndex", s.searchIndex)
            .apply()
        _state.value = s
    }

    // Per-provider configuration -------------------------------------------------------------

    fun model(p: ProviderType): String = prefs.getString("model_${p.name}", null) ?: p.defaultModel
    fun setModel(p: ProviderType, v: String) = prefs.edit().putString("model_${p.name}", v.trim()).apply()

    fun baseUrl(p: ProviderType): String = prefs.getString("base_${p.name}", null) ?: ""
    fun setBaseUrl(p: ProviderType, v: String) = prefs.edit().putString("base_${p.name}", v.trim()).apply()

    fun apiKey(p: ProviderType): String = secrets.getString("key_${p.name}", null) ?: ""
    fun setApiKey(p: ProviderType, v: String) = secrets.edit().putString("key_${p.name}", v.trim()).apply()

    fun secret(name: String): String? = secrets.getString(name, null)
    fun setSecret(name: String, v: String?) = secrets.edit().apply {
        if (v == null) remove(name) else putString(name, v)
    }.apply()

    private inline fun <reified T : Enum<T>> enumOr(v: String?, d: T): T =
        v?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: d
}
