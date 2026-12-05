package com.dearded.spektralab.advisor.director

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import com.dearded.spektralab.Catalog
import com.dearded.spektralab.Edit
import com.dearded.spektralab.advisor.network.AdvisorConfigurationStore
import com.dearded.spektralab.advisor.network.AdvisorDialect
import com.dearded.spektralab.advisor.network.AdvisorHttpClient
import com.dearded.spektralab.advisor.network.AdvisorSchemaMode
import com.dearded.spektralab.advisor.network.AdvisorTransport
import com.dearded.spektralab.advisor.network.CredentialStore
import com.dearded.spektralab.advisor.network.EndpointConfig
import com.dearded.spektralab.advisor.network.ModelBinding
import com.dearded.spektralab.advisor.network.ModelCatalog
import com.dearded.spektralab.advisor.network.ProviderJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class SanitizedVisionImage(
    val mimeType: String,
    val base64: String,
    val width: Int,
    val height: Int,
    val byteLength: Int,
)

/**
 * Privacy-first in-memory downscaler (`<= 768 px`) and EXIF/GPS-free WebP encoder.
 * Never writes pixels to disk and never forwards filenames, URIs, or camera serials.
 */
object SanitizedVisionEncoder {
    const val MAX_EDGE = 768

    fun encode(bitmap: Bitmap, maxEdge: Int = MAX_EDGE, quality: Int = 80): SanitizedVisionImage {
        require(bitmap.width > 0 && bitmap.height > 0 && !bitmap.isRecycled) { "Invalid bitmap" }
        val scale = min(1.0, maxEdge.toDouble() / max(bitmap.width, bitmap.height).toDouble())
        val tw = max(16, (bitmap.width * scale).roundToInt())
        val th = max(16, (bitmap.height * scale).roundToInt())
        val clean = Bitmap.createScaledBitmap(bitmap, tw, th, true)
        val out = ByteArrayOutputStream(48 * 1024)
        val format = if (Build.VERSION.SDK_INT >= 30) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        try {
            check(clean.compress(format, quality.coerceIn(50, 92), out)) { "WebP compression failed" }
        } finally {
            if (clean !== bitmap) clean.recycle()
        }
        val bytes = out.toByteArray()
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return SanitizedVisionImage("image/webp", b64, tw, th, bytes.size)
    }
}

/**
 * Optional cloud model client for Darkroom Assistant (`schema_version = 4`).
 * Supports OpenAI Chat / OpenRouter / Generic, OpenAI Responses, Anthropic Messages,
 * and Google Gemini `generateContent`, automatically degrading to structured light/colour
 * statistics when `sendImage == false` or the selected model is text-only.
 */
class MultimodalDirectorClient(
    private val context: Context,
    private val http: AdvisorHttpClient = AdvisorHttpClient(),
) {
    private val configStore by lazy { AdvisorConfigurationStore(context.applicationContext) }
    private val credentialStore by lazy { CredentialStore(context.applicationContext) }
    private val modelCatalog by lazy {
        context.assets.open("advisor/model-catalog.v1.json").bufferedReader().use { ModelCatalog.parse(it.readText()) }
    }

    suspend fun generateThreeStrips(
        analysis: OpticalAnalysis,
        baseEdit: Edit,
        catalog: Catalog,
        userBrief: String,
        previewBitmap: Bitmap?,
        allowSendImage: Boolean,
        previousBriefs: List<String> = emptyList(),
    ): DarkroomRecipeV4 = withContext(Dispatchers.IO) {
        val cfg = configStore.load()
        val (endpoint, binding) = cfg.selected()
            ?: throw IllegalStateException("请先在设置 → 暗房助手里配置模型服务与密钥")

        val catalogEntry = binding.catalogTemplateId?.let { modelCatalog.models[it] }
        val modelSupportsVision = catalogEntry?.imageDeclared ?: (endpoint.dialect != AdvisorDialect.DEEPSEEK)
        val vision = if (allowSendImage && modelSupportsVision && previewBitmap != null && !previewBitmap.isRecycled) {
            withContext(Dispatchers.Default) { SanitizedVisionEncoder.encode(previewBitmap) }
        } else null

        // Gemini Interactions currently uses text steps; upgrade to generateContent or text fallback cleanly
        val effectiveEndpoint = if (endpoint.transport == AdvisorTransport.INTERACTIONS) {
            endpoint.copy(transport = AdvisorTransport.GENERATE_CONTENT)
        } else endpoint

        val systemPrompt = buildSystemInstruction(catalog, vision != null)
        val userPayload = buildUserContextJson(analysis, baseEdit, userBrief, previousBriefs)
        val wireBody = encodeWireRequest(effectiveEndpoint, binding, systemPrompt, userPayload, vision)
        val rawResponse = http.post(effectiveEndpoint, binding, wireBody, credentialStore)
        val assistantText = extractAssistantText(effectiveEndpoint.transport, rawResponse)
        DarkroomRecipeV4Parser.parse(assistantText, baseEdit, catalog, analysis)
    }

    companion object {
        internal fun buildSystemInstruction(catalog: Catalog, hasVision: Boolean): String {
            val filmIds = catalog.films.joinToString(", ") { it.id }
            val paperIds = catalog.papers.joinToString(", ") { it.id }
            val modeNote = if (hasVision) {
                "A downscaled 768px WebP preview (EXIF stripped) is attached alongside measured exposure and colour balance statistics."
            } else {
                "No image pixels are attached; rely strictly on the supplied brightness distribution, white-balance cast, and detected face/sky regions."
            }
            return """
                You are an experienced darkroom printer and colourist.
                $modeNote
                Propose 3 distinct, physically grounded contact-sheet test strips ("natural", "cinema", "auteur") in JSON matching schema_version 4.
                Write `overall_critique`, `title`, and `critique` in plain, natural photographer Chinese — NEVER use pretentious jargon or buzzwords such as "亚当十区", "Zone V", "空间锚点", "最优传输", "多模态", or "暗房大脑".
                Available film_stock IDs: [$filmIds].
                Available print_stock IDs: [$paperIds].
                Available local mask region IDs: ["anchor:face_0", "anchor:sky", "anchor:subject"].
                Output ONLY a single valid JSON object (no markdown fences) with exact top-level keys:
                {
                  "schema_version": 4,
                  "overall_critique": "<concise Chinese photographic light/color diagnosis <= 80 chars>",
                  "strips": [
                    {
                      "id": "natural",
                      "title": "<Chinese title <= 8 chars>",
                      "critique": "<Chinese darkroom recipe note <= 60 chars>",
                      "film_stock": "<valid film_stock>",
                      "print_stock": "<valid print_stock>",
                      "exposure_ev": 0.0,
                      "print_exposure": 1.0,
                      "y_shift": 0.0,
                      "m_shift": 0.0,
                      "grain_amount": 1.0,
                      "halation_amount": 1.0,
                      "camera_filter": "",
                      "look": {
                        "exposure": 0.0, "contrast": 0.0, "highlights": 0.0, "shadows": 0.0,
                        "temperature": 0.0, "tint": 0.0, "saturation": 0.0, "vibrance": 0.0,
                        "fade": 0.0, "vignette": 0.0
                      },
                      "anchor_masks": [
                        {"anchor_id": "anchor:face_0", "exposure": 0.2, "contrast": 0.0, "highlights": 0.0, "shadows": 10.0, "temperature": 0.0, "inverted": false}
                      ]
                    }
                  ]
                }
            """.trimIndent()
        }

        internal fun buildUserContextJson(
            analysis: OpticalAnalysis,
            baseEdit: Edit,
            userBrief: String,
            previousBriefs: List<String> = emptyList(),
        ): String {
            val root = JSONObject()
            root.put("schema_version", 4)
            root.put("creative_brief", userBrief.trim().take(400).ifEmpty { "给出自然日常、电影冷暖、黑白银盐三种差异化试冲小样方案" })
            if (previousBriefs.isNotEmpty()) {
                root.put("previous_turns", JSONArray(previousBriefs.takeLast(5)))
            }
            root.put("current_film", if (baseEdit.noFilm) "none" else baseEdit.film)
            root.put("current_paper", baseEdit.paper)
            root.put("optical_telemetry", JSONObject().apply {
                put("dynamic_range_stops", round3(analysis.dynamicRangeStops))
                put("median_luma", round3(analysis.medianLuma))
                put("highlight_clip_fraction", round3(analysis.highlightClipFraction))
                put("shadow_clip_fraction", round3(analysis.shadowClipFraction))
                put("mired_shift", round3(analysis.miredShift))
                put("tint_shift", round3(analysis.tintShift))
                put("scene_mood", analysis.mood.wire)
                put("zones_0_to_9", JSONArray(analysis.zoneFractions.map(::round3)))
            })
            val anchorsArr = JSONArray()
            for (a in analysis.anchors) {
                anchorsArr.put(JSONObject().apply {
                    put("id", a.id)
                    put("kind", a.kind.name.lowercase(Locale.ROOT))
                    put("center", JSONArray(listOf(round3(a.cx), round3(a.cy))))
                    put("mean_luma", round3(a.meanLuma))
                    put("confidence", round3(a.confidence))
                })
            }
            root.put("spatial_anchors", anchorsArr)
            return root.toString()
        }

        internal fun encodeWireRequest(
            endpoint: EndpointConfig,
            binding: ModelBinding,
            systemPrompt: String,
            userJson: String,
            vision: SanitizedVisionImage?,
        ): String = when (endpoint.transport) {
            AdvisorTransport.CHAT -> {
                val userContent: Any = if (vision != null) {
                    listOf(
                        mapOf("type" to "text", "text" to userJson),
                        mapOf("type" to "image_url", "image_url" to mapOf("url" to "data:${vision.mimeType};base64,${vision.base64}")),
                    )
                } else userJson
                val body = linkedMapOf<String, Any?>(
                    "model" to binding.remoteModelId,
                    "stream" to false,
                    "messages" to listOf(
                        mapOf("role" to "system", "content" to systemPrompt),
                        mapOf("role" to "user", "content" to userContent),
                    ),
                )
                when (endpoint.dialect) {
                    AdvisorDialect.DEEPSEEK -> body["max_tokens"] = max(2048, binding.maxOutputTokens)
                    AdvisorDialect.GENERIC_CHAT -> body[(endpoint.chatOutputLimit?.wire ?: "max_tokens")] = max(2048, binding.maxOutputTokens)
                    else -> body["max_completion_tokens"] = max(2048, binding.maxOutputTokens)
                }
                if (endpoint.schemaMode == AdvisorSchemaMode.JSON_OBJECT) {
                    body["response_format"] = mapOf("type" to "json_object")
                }
                ProviderJson.encode(body)
            }
            AdvisorTransport.RESPONSES -> {
                val contentParts = ArrayList<Map<String, Any?>>()
                contentParts += mapOf("type" to "input_text", "text" to userJson)
                if (vision != null) {
                    contentParts += mapOf(
                        "type" to "input_image",
                        "image_url" to "data:${vision.mimeType};base64,${vision.base64}",
                    )
                }
                val body = linkedMapOf<String, Any?>(
                    "model" to binding.remoteModelId,
                    "instructions" to systemPrompt,
                    "input" to listOf(mapOf("role" to "user", "content" to contentParts)),
                    "max_output_tokens" to max(2048, binding.maxOutputTokens),
                    "store" to false,
                    "stream" to false,
                    "text" to mapOf("format" to mapOf("type" to "json_object")),
                )
                ProviderJson.encode(body)
            }
            AdvisorTransport.MESSAGES -> {
                val contentParts = ArrayList<Map<String, Any?>>()
                if (vision != null) {
                    contentParts += mapOf(
                        "type" to "image",
                        "source" to mapOf(
                            "type" to "base64",
                            "media_type" to vision.mimeType,
                            "data" to vision.base64,
                        ),
                    )
                }
                contentParts += mapOf("type" to "text", "text" to userJson)
                val body = linkedMapOf<String, Any?>(
                    "model" to binding.remoteModelId,
                    "max_tokens" to max(2048, binding.maxOutputTokens),
                    "stream" to false,
                    "system" to systemPrompt,
                    "messages" to listOf(mapOf("role" to "user", "content" to contentParts)),
                )
                ProviderJson.encode(body)
            }
            AdvisorTransport.GENERATE_CONTENT, AdvisorTransport.INTERACTIONS -> {
                val parts = ArrayList<Map<String, Any?>>()
                parts += mapOf("text" to userJson)
                if (vision != null) {
                    parts += mapOf(
                        "inlineData" to mapOf(
                            "mimeType" to vision.mimeType,
                            "data" to vision.base64,
                        )
                    )
                }
                val body = linkedMapOf<String, Any?>(
                    "systemInstruction" to mapOf("parts" to listOf(mapOf("text" to systemPrompt))),
                    "contents" to listOf(mapOf("role" to "user", "parts" to parts)),
                    "generationConfig" to mapOf(
                        "maxOutputTokens" to max(2048, binding.maxOutputTokens),
                        "responseMimeType" to "application/json",
                    ),
                )
                ProviderJson.encode(body)
            }
        }

        internal fun extractAssistantText(transport: AdvisorTransport, rawJson: String): String {
            val root = JSONObject(rawJson)
            return when (transport) {
                AdvisorTransport.CHAT -> {
                    root.getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").getString("content")
                }
                AdvisorTransport.RESPONSES -> {
                    val out = root.getJSONArray("output")
                    val sb = StringBuilder()
                    for (i in 0 until out.length()) {
                        val item = out.getJSONObject(i)
                        if (item.optString("type") == "message") {
                            val content = item.optJSONArray("content") ?: continue
                            for (j in 0 until content.length()) {
                                val part = content.getJSONObject(j)
                                if (part.optString("type") == "output_text") sb.append(part.optString("text"))
                            }
                        }
                    }
                    sb.toString()
                }
                AdvisorTransport.MESSAGES -> {
                    val content = root.getJSONArray("content")
                    val sb = StringBuilder()
                    for (i in 0 until content.length()) {
                        val part = content.getJSONObject(i)
                        if (part.optString("type") == "text") sb.append(part.optString("text"))
                    }
                    sb.toString()
                }
                AdvisorTransport.GENERATE_CONTENT, AdvisorTransport.INTERACTIONS -> {
                    val parts = root.getJSONArray("candidates").getJSONObject(0)
                        .getJSONObject("content").getJSONArray("parts")
                    val sb = StringBuilder()
                    for (i in 0 until parts.length()) {
                        val part = parts.getJSONObject(i)
                        if (!part.optBoolean("thought", false) && part.has("text")) {
                            sb.append(part.getString("text"))
                        }
                    }
                    sb.toString()
                }
            }
        }

        private fun round3(v: Double): Double = (v * 1000.0).roundToInt() / 1000.0
    }
}
