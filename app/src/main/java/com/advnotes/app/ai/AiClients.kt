package com.advnotes.app.ai

import com.advnotes.app.i18n.tr

import android.util.Base64
import com.advnotes.app.data.ProviderType
import com.advnotes.app.data.SettingsStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** One chat turn. [images] are PNG bytes (only sent on user turns). */
data class ChatMessage(val fromUser: Boolean, val text: String, val images: List<ByteArray> = emptyList())

/**
 * A request to a vision-capable model: instructions plus a conversation. With [tools], providers that
 * support function calling let the model call them (see AiTools.kt); [onTool] reports each call.
 */
data class VisionRequest(
    val system: String,
    val messages: List<ChatMessage>,
    val tools: List<AiTool> = emptyList(),
    val onTool: (ToolEvent) -> Unit = {},
) {
    /** Single-turn convenience: one prompt and an optional image. */
    constructor(system: String, prompt: String, png: ByteArray?) :
        this(system, listOf(ChatMessage(true, prompt, listOfNotNull(png))))

    val lastImage: ByteArray? get() = messages.lastOrNull { it.images.isNotEmpty() }?.images?.last()
}

interface AiClient {
    /** Streams text through [onText] and returns the full answer. */
    suspend fun complete(req: VisionRequest, onText: (String) -> Unit): String
}

private val JSON = "application/json".toMediaType()

object AiClients {
    /** Used when AI features are switched off in Settings: refuses every request, so nothing is ever sent. */
    private object Disabled : AiClient {
        override suspend fun complete(req: VisionRequest, onText: (String) -> Unit): String =
            throw AiException(com.advnotes.app.i18n.tr("AI features are turned off in Settings."))
    }

    fun forProvider(
        p: ProviderType,
        s: SettingsStore,
        chatGpt: ChatGptAuth,
        claudeCode: ClaudeCodeAuth,
        local: LocalLlama,
    ): AiClient =
        if (!s.state.value.aiEnabled) Disabled else when (p) {
        ProviderType.OPENAI -> OpenAiChatClient("https://api.openai.com/v1", s.apiKey(p), s.model(p), official = true)
        ProviderType.OPENROUTER -> OpenAiChatClient("https://openrouter.ai/api/v1", s.apiKey(p), s.model(p), official = false)
        ProviderType.CUSTOM_OPENAI -> OpenAiChatClient(s.baseUrl(p), s.apiKey(p), s.model(p), official = false)
        ProviderType.ANTHROPIC -> AnthropicClient("https://api.anthropic.com", s.apiKey(p), s.model(p), official = true)
        ProviderType.CUSTOM_ANTHROPIC -> AnthropicClient(s.baseUrl(p), s.apiKey(p), s.model(p), official = false)
        ProviderType.CHATGPT -> ChatGptCodexClient(chatGpt, s.model(p))
        ProviderType.CLAUDE_CODE -> ClaudeCodeClient(claudeCode, s.model(p))
        ProviderType.LOCAL -> local
    }

    /** Lists models from the provider's models endpoint, where one exists. */
    suspend fun listModels(p: ProviderType, s: SettingsStore, force: Boolean = false): List<ModelInfo> {
        if (!force) ModelCache.get(p, s)?.let { return it }
        val key = s.apiKey(p)
        val req = when (p) {
            ProviderType.OPENAI -> Request.Builder().url("https://api.openai.com/v1/models").header("Authorization", "Bearer $key")
            ProviderType.OPENROUTER -> Request.Builder().url("https://openrouter.ai/api/v1/models")
            ProviderType.CUSTOM_OPENAI -> Request.Builder().url(s.baseUrl(p).trimEnd('/') + "/models").apply {
                if (key.isNotBlank()) header("Authorization", "Bearer $key")
            }
            ProviderType.ANTHROPIC, ProviderType.CUSTOM_ANTHROPIC -> {
                val base = if (p == ProviderType.ANTHROPIC) "https://api.anthropic.com" else s.baseUrl(p)
                Request.Builder().url(AnthropicClient.endpoint(base, "models") + "?limit=1000")
                    .header("x-api-key", key)
                    .header("anthropic-version", if (p == ProviderType.ANTHROPIC) AnthropicClient.VERSION else AnthropicClient.COMPAT_VERSION)
                    .apply { if (p == ProviderType.CUSTOM_ANTHROPIC && key.isNotBlank()) header("Authorization", "Bearer $key") }
            }
            ProviderType.CHATGPT -> {
                val auth = com.advnotes.app.AdvNotesApp.instance.chatGpt
                // Signed out this is only the bundled fallback catalog; caching it would keep
                // showing that stale list for 30 minutes after the user signs in.
                return ChatGptCodexClient.listModels(auth)
                    .also { if (auth.isSignedIn()) ModelCache.put(p, s, it) }
            }
            ProviderType.CLAUDE_CODE -> return ClaudeCodeClient.KNOWN_MODELS.map { ModelInfo(it, it, vision = true) }
            ProviderType.LOCAL -> return emptyList()
        }.build()
        val resp = Http.client.newCall(req).await()
        val list = resp.use { r ->
            val body = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw AiException(errorMessage(r.code, body))
            val arr = Http.json.parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: JsonArray(emptyList())
            arr.mapNotNull { it.obj()?.let { o -> ModelInfo.parse(o) } }
        }
        ModelCache.put(p, s, list)
        return list
    }
}

/**
 * A model offered by a provider. OpenRouter also reports what it accepts and what it costs;
 * other providers only give the id (and Anthropic a display name).
 */
data class ModelInfo(
    val id: String,
    val name: String,
    /** Accepts image input; null when the provider doesn't say. */
    val vision: Boolean? = null,
    val contextLength: Long? = null,
    /** USD per million input / output tokens. */
    val inputPerM: Double? = null,
    val outputPerM: Double? = null,
    /** Unix seconds; used for "newest" sorting. */
    val created: Long = 0,
    /** Routers (e.g. openrouter/auto) bill whatever model they pick. */
    val variablePrice: Boolean = false,
) {
    val free get() = inputPerM == 0.0 && outputPerM == 0.0

    /** "$0.04 / $0.18 per 1M tokens" or "Free". */
    val priceLabel: String?
        get() = when {
            variablePrice -> "Price depends on the model it routes to"
            inputPerM == null || outputPerM == null -> null
            free -> "Free"
            else -> "${usd(inputPerM)} in · ${usd(outputPerM)} out per 1M tokens"
        }

    val contextLabel: String?
        get() = contextLength?.takeIf { it > 0 }?.let { if (it >= 1_000_000) "${"%.1f".format(it / 1e6).removeSuffix(".0")}M context" else "${it / 1000}k context" }

    companion object {
        private fun usd(v: Double) = when {
            v >= 10 -> "$%.0f".format(v)
            v >= 0.1 -> "$%.2f".format(v)
            else -> "$%.3f".format(v)
        }

        fun parse(o: kotlinx.serialization.json.JsonObject): ModelInfo? {
            val id = o["id"].str() ?: return null
            val name = o["name"].str() ?: o["display_name"].str() ?: id
            val arch = o["architecture"].obj()
            val inputs = (arch?.get("input_modalities") as? JsonArray)?.mapNotNull { it.str() }
            val pricing = o["pricing"].obj()
            fun perM(k: String) = pricing?.get(k).str()?.toDoubleOrNull()?.takeIf { it >= 0 }?.times(1_000_000)
            val created = (o["created"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
                ?: o["created_at"].str()?.let { runCatching { java.time.Instant.parse(it).epochSecond }.getOrNull() } ?: 0L
            return ModelInfo(
                id = id,
                name = name,
                vision = inputs?.contains("image"),
                contextLength = (o["context_length"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull(),
                inputPerM = perM("prompt"),
                outputPerM = perM("completion"),
                created = created,
                variablePrice = pricing?.get("prompt").str()?.toDoubleOrNull()?.let { it < 0 } == true,
            )
        }
    }
}

/** Model lists change rarely; keep them for 30 minutes per provider/key/base URL. */
private object ModelCache {
    private val cache = HashMap<String, Pair<Long, List<ModelInfo>>>()
    private fun key(p: ProviderType, s: SettingsStore): String {
        // The ChatGPT catalog depends on who is signed in, so the account is part of the key:
        // signing in (or switching accounts) must not serve the previous list from cache.
        val account = if (p == ProviderType.CHATGPT) {
            com.advnotes.app.AdvNotesApp.instance.chatGpt.let { it.accountId() ?: it.email() ?: "signed-out" }
        } else ""
        return "${p.name}|${s.baseUrl(p)}|${s.apiKey(p).hashCode()}|$account"
    }
    @Synchronized fun get(p: ProviderType, s: SettingsStore) = cache[key(p, s)]?.takeIf { System.currentTimeMillis() - it.first < 30 * 60_000 }?.second
    @Synchronized fun put(p: ProviderType, s: SettingsStore, l: List<ModelInfo>) { cache[key(p, s)] = System.currentTimeMillis() to l }
}

private fun ByteArray.b64() = Base64.encodeToString(this, Base64.NO_WRAP)

/** "image/png" or "image/jpeg" from the first bytes. */
private fun ByteArray.mime(): String = if (size > 2 && this[0] == 0xFF.toByte() && this[1] == 0xD8.toByte()) "image/jpeg" else "image/png"

private fun parseArgs(s: String): kotlinx.serialization.json.JsonObject =
    runCatching { Http.json.parseToJsonElement(s.ifBlank { "{}" }).jsonObject }.getOrElse { buildJsonObject { } }

/** Text the model wrote in earlier tool rounds stays on screen above the final answer. */
private class Transcript(private val onText: (String) -> Unit) {
    private val done = StringBuilder()
    var round = StringBuilder(); private set
    fun append(t: String) { round.append(t); onText(shown()) }
    fun endRound() { if (round.isNotBlank()) { if (done.isNotEmpty()) done.append("\n\n"); done.append(round.trim()) }; round = StringBuilder() }
    fun shown() = if (done.isEmpty()) round.toString() else if (round.isEmpty()) done.toString() else "$done\n\n$round"
    /** The answer is the last round's text (earlier rounds are usually "let me calculate…"). */
    fun answer(last: String) = last.ifBlank { done.toString() }
}

/** OpenAI Chat Completions — also used for OpenRouter and any OpenAI-compatible server. */
class OpenAiChatClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val official: Boolean,
) : AiClient {
    override suspend fun complete(req: VisionRequest, onText: (String) -> Unit): String {
        if (baseUrl.isBlank()) throw AiException(tr("Set a base URL for this provider in Settings."))
        if (model.isBlank()) throw AiException(tr("Set a model name for this provider in Settings."))
        if (official && apiKey.isBlank()) throw AiException(tr("Add your API key in Settings."))
        val msgs = ArrayList<kotlinx.serialization.json.JsonObject>()
        msgs += buildJsonObject { put("role", "system"); put("content", req.system) }
        for (m in req.messages) msgs += buildJsonObject {
            put("role", if (m.fromUser) "user" else "assistant")
            if (!m.fromUser || m.images.isEmpty()) put("content", m.text)
            else putJsonArray("content") {
                addJsonObject { put("type", "text"); put("text", m.text) }
                for (img in m.images) addJsonObject {
                    put("type", "image_url")
                    putJsonObject("image_url") { put("url", "data:${img.mime()};base64," + img.b64()) }
                }
            }
        }
        var tools = req.tools
        val t = Transcript(onText)
        var round = 0
        while (true) {
            val offer = tools.isNotEmpty() && round < MAX_TOOL_ROUNDS
            val body = buildJsonObject {
                put("model", model)
                put("stream", true)
                // Newer OpenAI models only accept max_completion_tokens; compatible servers expect max_tokens.
                put(if (official) "max_completion_tokens" else "max_tokens", 8000)
                putJsonArray("messages") { msgs.forEach { add(it) } }
                if (offer) putJsonArray("tools") {
                    for (tool in tools) addJsonObject {
                        put("type", "function")
                        putJsonObject("function") { put("name", tool.name); put("description", tool.description); put("parameters", tool.inputSchema) }
                    }
                }
            }
            val rb = Request.Builder()
                .url(baseUrl.trimEnd('/') + "/chat/completions")
                .post(body.toString().toRequestBody(JSON))
                .header("Accept", "text/event-stream")
            if (apiKey.isNotBlank()) rb.header("Authorization", "Bearer $apiKey")
            if (baseUrl.contains("openrouter.ai")) rb.header("X-Title", "Adv Notes")

            data class Call(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())
            val calls = sortedMapOf<Int, Call>()
            try {
                DevLog.add("ai", "→ $model (round ${round + 1}${if (offer) ", ${tools.size} tools" else ""})")
                streamSse(rb.build()) { _, data ->
                    val o = runCatching { Http.json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return@streamSse
                    o["error"]?.let { throw AiException(it.obj()?.get("message").str() ?: it.toString()) }
                    val delta = o["choices"]?.jsonArray?.firstOrNull()?.obj()?.get("delta").obj()
                    val text = delta?.get("content").str()
                    if (!text.isNullOrEmpty()) t.append(text)
                    (delta?.get("tool_calls") as? JsonArray)?.forEach { tc ->
                        val c = tc.obj() ?: return@forEach
                        val idx = c["index"].str()?.toIntOrNull() ?: 0
                        val call = calls.getOrPut(idx) { Call() }
                        c["id"].str()?.let { call.id = it }
                        c["function"].obj()?.let { f -> f["name"].str()?.let { call.name += it }; f["arguments"].str()?.let { call.args.append(it) } }
                    }
                }
            } catch (e: AiException) {
                // Some OpenAI-compatible models don't do tools: answer without them instead of failing.
                if (offer && round == 0 && e.message.orEmpty().contains("tool", ignoreCase = true)) {
                    DevLog.add("ai", "model refused tools, retrying without: ${e.message}"); tools = emptyList(); continue
                }
                throw e
            }
            val roundText = t.round.toString()
            if (calls.isEmpty() || !offer) return t.answer(roundText)
            t.endRound()
            msgs += buildJsonObject {
                put("role", "assistant")
                if (roundText.isNotBlank()) put("content", roundText) else put("content", kotlinx.serialization.json.JsonNull)
                putJsonArray("tool_calls") {
                    calls.values.forEachIndexed { i, c -> addJsonObject {
                        put("id", c.id.ifBlank { "call_$i" }); put("type", "function")
                        putJsonObject("function") { put("name", c.name); put("arguments", c.args.toString().ifBlank { "{}" }) }
                    } }
                }
            }
            val images = ArrayList<ByteArray>()
            calls.values.forEachIndexed { i, c ->
                val r = req.runTool(tools.firstOrNull { it.name == c.name }, c.name, parseArgs(c.args.toString()))
                images += r.images
                msgs += buildJsonObject { put("role", "tool"); put("tool_call_id", c.id.ifBlank { "call_$i" }); put("content", r.textForModel()) }
            }
            // Tool messages are text-only here, so pictures (e.g. plots) follow as a user message.
            if (images.isNotEmpty()) msgs += buildJsonObject {
                put("role", "user")
                putJsonArray("content") {
                    addJsonObject { put("type", "text"); put("text", "Images returned by the tool calls above.") }
                    for (img in images) addJsonObject { put("type", "image_url"); putJsonObject("image_url") { put("url", "data:${img.mime()};base64," + img.b64()) } }
                }
            }
            round++
        }
    }
}

/** Messages-API body pieces shared by the Anthropic and Claude-subscription clients. */
private fun anthropicMessages(req: VisionRequest): ArrayList<kotlinx.serialization.json.JsonObject> {
    val msgs = ArrayList<kotlinx.serialization.json.JsonObject>()
    for (m in req.messages) msgs += buildJsonObject {
        put("role", if (m.fromUser) "user" else "assistant")
        putJsonArray("content") {
            for (img in m.images) addJsonObject {
                put("type", "image")
                putJsonObject("source") { put("type", "base64"); put("media_type", img.mime()); put("data", img.b64()) }
            }
            addJsonObject { put("type", "text"); put("text", m.text.ifEmpty { " " }) }
        }
    }
    return msgs
}

/**
 * One Messages-API conversation with tool use: streams text, runs requested tools, sends their results
 * back and repeats until the model answers. [request] turns (messages, tools or null) into the HTTP call.
 */
private suspend fun anthropicConversation(
    req: VisionRequest,
    onText: (String) -> Unit,
    label: String,
    request: (JsonArray, JsonArray?) -> Request,
): String {
    val msgs = anthropicMessages(req)
    val toolsJson = if (req.tools.isEmpty()) null else kotlinx.serialization.json.buildJsonArray {
        for (tool in req.tools) addJsonObject { put("name", tool.name); put("description", tool.description); put("input_schema", tool.inputSchema) }
    }
    val t = Transcript(onText)
    var round = 0
    while (true) {
        val offer = toolsJson != null && round < MAX_TOOL_ROUNDS
        // content blocks of this turn, by index: text or tool_use
        class Block(val type: String, val id: String = "", val name: String = "", val buf: StringBuilder = StringBuilder())
        val blocks = sortedMapOf<Int, Block>()
        var stop: String? = null
        DevLog.add("ai", "→ $label (round ${round + 1}${if (offer) ", ${req.tools.size} tools" else ""})")
        streamSse(request(JsonArray(msgs), if (offer) toolsJson else null)) { _, data ->
            val o = runCatching { Http.json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return@streamSse
            when (o["type"].str()) {
                "content_block_start" -> {
                    val idx = o["index"].str()?.toIntOrNull() ?: blocks.size
                    val cb = o["content_block"].obj()
                    when (cb?.get("type").str()) {
                        "tool_use" -> blocks[idx] = Block("tool_use", cb?.get("id").str().orEmpty(), cb?.get("name").str().orEmpty())
                        "text" -> blocks[idx] = Block("text")
                    }
                }
                "content_block_delta" -> {
                    val idx = o["index"].str()?.toIntOrNull() ?: 0
                    val d = o["delta"].obj()
                    when (d?.get("type").str()) {
                        "text_delta" -> { val s = d?.get("text").str().orEmpty(); blocks.getOrPut(idx) { Block("text") }.buf.append(s); t.append(s) }
                        "input_json_delta" -> blocks[idx]?.buf?.append(d?.get("partial_json").str().orEmpty())
                    }
                }
                "message_delta" -> o["delta"].obj()?.get("stop_reason").str()?.let { stop = it }
                "error" -> throw AiException(o["error"].obj()?.get("message").str() ?: data)
            }
        }
        val roundText = t.round.toString()
        val uses = blocks.values.filter { it.type == "tool_use" }
        if (stop == "refusal" && t.shown().isBlank()) throw AiException(tr("The model declined to answer this request."))
        if (uses.isEmpty() || !offer) return t.answer(roundText)
        t.endRound()
        msgs += buildJsonObject {
            put("role", "assistant")
            putJsonArray("content") {
                for (b in blocks.values) when (b.type) {
                    "text" -> if (b.buf.isNotBlank()) addJsonObject { put("type", "text"); put("text", b.buf.toString()) }
                    "tool_use" -> addJsonObject { put("type", "tool_use"); put("id", b.id); put("name", b.name); put("input", parseArgs(b.buf.toString())) }
                }
            }
        }
        val results = uses.map { u -> u to req.runTool(req.tools.firstOrNull { it.name == u.name }, u.name, parseArgs(u.buf.toString())) }
        msgs += buildJsonObject {
            put("role", "user")
            putJsonArray("content") {
                for ((u, r) in results) addJsonObject {
                    put("type", "tool_result"); put("tool_use_id", u.id)
                    if (r.isError) put("is_error", true)
                    putJsonArray("content") {
                        addJsonObject { put("type", "text"); put("text", r.textForModel()) }
                        for (img in r.images) addJsonObject {
                            put("type", "image")
                            putJsonObject("source") { put("type", "base64"); put("media_type", img.mime()); put("data", img.b64()) }
                        }
                    }
                }
            }
        }
        round++
    }
}

/** Anthropic Messages API (raw HTTP so custom Anthropic-compatible base URLs work too). */
class AnthropicClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val official: Boolean,
) : AiClient {
    companion object {
        const val VERSION = "2026-10-21"
        /** Older version string that third-party Anthropic-compatible servers widely accept. */
        const val COMPAT_VERSION = "2023-06-01"

        fun endpoint(base: String, path: String): String {
            val b = base.trimEnd('/')
            return if (b.endsWith("/v1")) "$b/$path" else "$b/v1/$path"
        }

        /** Models that support server-side refusal fallbacks. */
        private val FALLBACK_MODELS = listOf("claude-fable-5", "claude-opus-5", "claude-sonnet-5-5")
    }

    override suspend fun complete(req: VisionRequest, onText: (String) -> Unit): String {
        if (baseUrl.isBlank()) throw AiException(tr("Set a base URL for this provider in Settings."))
        if (model.isBlank()) throw AiException(tr("Set a model name for this provider in Settings."))
        if (official && apiKey.isBlank()) throw AiException(tr("Add your Anthropic API key in Settings."))
        val useFallbacks = official && FALLBACK_MODELS.any { model.startsWith(it) }
        return anthropicConversation(req, onText, model) { messages, tools ->
            val body = buildJsonObject {
                put("model", model)
                put("max_tokens", 16000)
                put("stream", true)
                put("system", req.system)
                if (useFallbacks) put("fallbacks", "default")
                put("messages", messages)
                if (tools != null) put("tools", tools)
            }
            val rb = Request.Builder()
                .url(endpoint(baseUrl, "messages"))
                .post(body.toString().toRequestBody(JSON))
                .header("anthropic-version", if (official) VERSION else COMPAT_VERSION)
                .header("Accept", "text/event-stream")
            if (apiKey.isNotBlank()) {
                rb.header("x-api-key", apiKey)
                if (!official) rb.header("Authorization", "Bearer $apiKey")
            }
            if (useFallbacks) rb.header("anthropic-beta", "server-side-fallback-2026-07-01")
            rb.build()
        }
    }
}

/**
 * Uses a ChatGPT Plus/Pro subscription through the Codex backend (the same endpoint the Codex CLI
 * uses after "Sign in with ChatGPT"). Unofficial: OpenAI may change it at any time.
 */
class ChatGptCodexClient(private val auth: ChatGptAuth, private val model: String) : AiClient {
    companion object {
        /**
         * Fallback when the model list can't be fetched (the Codex CLI 0.179 bundled catalog,
         * visible models only, newest first). Keep in step with `codex debug models`:
         * gpt-5.5 is gone and gpt-5.6-sol/terra retire on 2026-12-23, so none of them belong here.
         */
        val KNOWN_MODELS = listOf(
            "gpt-6.3-astra", "gpt-6.2-astra", "gpt-6.2-sol", "gpt-6.1-terra", "gpt-6.1-sol",
            "gpt-6-astra", "gpt-6-sol", "gpt-6-luna", "gpt-5.6-luna",
        )
        const val DEFAULT_MODEL = "gpt-6.2-sol"
        /** Models the Codex backend no longer serves, mapped to their replacement. */
        private val MIGRATIONS = mapOf(
            "gpt-5" to DEFAULT_MODEL, "gpt-5-codex" to DEFAULT_MODEL, "gpt-5.1" to DEFAULT_MODEL,
            "gpt-5.1-codex" to DEFAULT_MODEL, "gpt-5-codex-mini" to DEFAULT_MODEL,
            "gpt-5.1-codex-mini" to DEFAULT_MODEL, "gpt-5.1-codex-max" to DEFAULT_MODEL,
            "gpt-5.5" to DEFAULT_MODEL,
            "gpt-5.6-sol" to "gpt-6.2-sol", "gpt-5.6-terra" to "gpt-6.1-terra",
        )
        private const val URL = "https://chatgpt.com/backend-api/codex/responses"
        private const val MODELS_URL = "https://chatgpt.com/backend-api/codex/models"
        /** Sent as client_version: the backend only lists models this Codex CLI version supports. */
        private const val CLIENT_VERSION = "0.179.0"

        fun effectiveModel(model: String): String {
            val m = model.trim()
            return MIGRATIONS[m] ?: m.ifBlank { DEFAULT_MODEL }
        }

        /**
         * The models this ChatGPT account can use, from the same catalog endpoint the Codex CLI reads
         * (visible ones only, in the backend's order). Falls back to [KNOWN_MODELS] when signed out
         * or the request fails.
         */
        suspend fun listModels(auth: ChatGptAuth): List<ModelInfo> {
            val fallback = KNOWN_MODELS.map { ModelInfo(it, it, vision = true) }
            val token = runCatching { auth.validAccessToken() }.getOrNull() ?: return fallback
            return runCatching {
                val rb = Request.Builder().url("$MODELS_URL?client_version=$CLIENT_VERSION")
                    .header("Authorization", "Bearer $token")
                    .header("originator", "codex_cli_rs")
                auth.accountId()?.let { rb.header("chatgpt-account-id", it) }
                Http.client.newCall(rb.build()).await().use { r ->
                    val body = r.body?.string().orEmpty()
                    if (!r.isSuccessful) throw AiException(errorMessage(r.code, body))
                    val arr = Http.json.parseToJsonElement(body).jsonObject["models"]?.jsonArray ?: JsonArray(emptyList())
                    arr.mapNotNull { it.obj() }
                        .filter { (it["visibility"].str() ?: "list") == "list" }
                        .filter { it["slug"].str() !in MIGRATIONS }
                        .sortedBy { it["priority"].str()?.toIntOrNull() ?: Int.MAX_VALUE }
                        .mapNotNull { o ->
                            val id = o["slug"].str() ?: return@mapNotNull null
                            val mods = o["input_modalities"]?.let { m -> runCatching { m.jsonArray.mapNotNull { x -> x.str() } }.getOrNull() }
                            ModelInfo(id, o["display_name"].str()?.ifBlank { null } ?: id, vision = mods?.contains("image") ?: true)
                        }
                }
            }.onFailure { DevLog.add("ai", "codex models: ${it.message}") }
                .getOrNull()?.takeIf { it.isNotEmpty() } ?: fallback
        }
    }

    override suspend fun complete(req: VisionRequest, onText: (String) -> Unit): String {
        val token = auth.validAccessToken() ?: throw AiException(tr("Sign in with ChatGPT in Settings first."))
        val account = auth.accountId()
        val input = ArrayList<kotlinx.serialization.json.JsonObject>()
        for (m in req.messages) input += buildJsonObject {
            put("type", "message")
            put("role", if (m.fromUser) "user" else "assistant")
            putJsonArray("content") {
                if (m.fromUser) {
                    addJsonObject { put("type", "input_text"); put("text", m.text) }
                    for (img in m.images) addJsonObject { put("type", "input_image"); put("image_url", "data:${img.mime()};base64," + img.b64()) }
                } else addJsonObject { put("type", "output_text"); put("text", m.text) }
            }
        }
        val t = Transcript(onText)
        var round = 0
        while (true) {
            val offer = req.tools.isNotEmpty() && round < MAX_TOOL_ROUNDS
            val body = buildJsonObject {
                put("model", effectiveModel(model))
                put("instructions", req.system)
                put("stream", true)
                put("store", false)
                putJsonArray("input") { input.forEach { add(it) } }
                if (offer) putJsonArray("tools") {
                    for (tool in req.tools) addJsonObject {
                        put("type", "function"); put("name", tool.name); put("description", tool.description); put("parameters", tool.inputSchema)
                    }
                }
                putJsonArray("include") { add("reasoning.encrypted_content") }
            }
            val rb = Request.Builder().url(URL)
                .post(body.toString().toRequestBody(JSON))
                .header("Authorization", "Bearer $token")
                .header("OpenAI-Beta", "responses=experimental")
                .header("originator", "codex_cli_rs")
                .header("Accept", "text/event-stream")
            if (account != null) rb.header("chatgpt-account-id", account)

            data class Call(val callId: String, val name: String, val args: String)
            val calls = ArrayList<Call>()
            DevLog.add("ai", "→ ${effectiveModel(model)} (round ${round + 1}${if (offer) ", ${req.tools.size} tools" else ""})")
            streamSse(rb.build()) { _, data ->
                val o = runCatching { Http.json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return@streamSse
                when (o["type"].str()) {
                    "response.output_text.delta" -> t.append(o["delta"].str().orEmpty())
                    "response.output_item.done" -> {
                        val item = o["item"].obj()
                        if (item?.get("type").str() == "function_call") calls += Call(
                            item?.get("call_id").str().orEmpty(), item?.get("name").str().orEmpty(), item?.get("arguments").str().orEmpty(),
                        )
                    }
                    "response.failed", "error" -> {
                        val msg = o["response"].obj()?.get("error").obj()?.get("message").str()
                            ?: o["error"].obj()?.get("message").str() ?: o["message"].str() ?: data
                        throw AiException(msg)
                    }
                }
            }
            val roundText = t.round.toString()
            if (calls.isEmpty() || !offer) return t.answer(roundText)
            t.endRound()
            if (roundText.isNotBlank()) input += buildJsonObject {
                put("type", "message"); put("role", "assistant")
                putJsonArray("content") { addJsonObject { put("type", "output_text"); put("text", roundText) } }
            }
            val images = ArrayList<ByteArray>()
            for (c in calls) {
                input += buildJsonObject { put("type", "function_call"); put("call_id", c.callId); put("name", c.name); put("arguments", c.args.ifBlank { "{}" }) }
                val r = req.runTool(req.tools.firstOrNull { it.name == c.name }, c.name, parseArgs(c.args))
                images += r.images
                input += buildJsonObject { put("type", "function_call_output"); put("call_id", c.callId); put("output", r.textForModel()) }
            }
            if (images.isNotEmpty()) input += buildJsonObject {
                put("type", "message"); put("role", "user")
                putJsonArray("content") {
                    addJsonObject { put("type", "input_text"); put("text", "Images returned by the tool calls above.") }
                    for (img in images) addJsonObject { put("type", "input_image"); put("image_url", "data:${img.mime()};base64," + img.b64()) }
                }
            }
            round++
        }
    }
}

/**
 * Uses a Claude Pro/Max/Team/Enterprise subscription through the Claude Code OAuth sign-in
 * (the same public client and headers the Claude Code CLI uses). Unofficial: Anthropic may
 * change the backend at any time.
 */
class ClaudeCodeClient(private val auth: ClaudeCodeAuth, private val model: String) : AiClient {
    companion object {
        val KNOWN_MODELS = listOf(
            "claude-opus-5-5",
            "claude-sonnet-5-5",
            "claude-haiku-5-5",
            "claude-fable-5",
        )
        private const val URL = "https://api.anthropic.com/v1/messages?beta=true"
        private const val IDENTITY = "You are Claude Code, Anthropic's official CLI for Claude."
    }

    override suspend fun complete(req: VisionRequest, onText: (String) -> Unit): String {
        val token = auth.validAccessToken() ?: throw AiException(tr("Sign in with Claude in Settings first."))
        val m = model.ifBlank { "claude-opus-5-5" }
        return anthropicConversation(req, onText, m) { messages, tools ->
            val body = buildJsonObject {
                put("model", m)
                put("max_tokens", 16000)
                put("stream", true)
                // OAuth tokens are gated to the Claude Code identity, which must be the first system block.
                putJsonArray("system") {
                    addJsonObject { put("type", "text"); put("text", IDENTITY) }
                    if (req.system.isNotBlank()) addJsonObject { put("type", "text"); put("text", req.system) }
                }
                put("messages", messages)
                if (tools != null) put("tools", tools)
            }
            Request.Builder()
                .url(URL)
                .post(body.toString().toRequestBody(JSON))
                .header("Authorization", "Bearer $token")
                .header("anthropic-version", "2023-06-01")
                .header("anthropic-beta", "claude-code-20250219," + ClaudeCodeAuth.OAUTH_BETA)
                .header("user-agent", ClaudeCodeAuth.USER_AGENT)
                .header("x-app", "cli")
                .header("Accept", "text/event-stream")
                .build()
        }
    }
}
