package com.nmoi.agent.ui

import android.content.Context
import org.json.JSONObject

/**
 * 多端点的端点解析（D644）：纯函数，可单测。
 *
 * 同一个模型 ID 落在哪个端点，按用户定的优先级算：
 * ① Gemini（名字含 gemini / gemma）→ ② Anthropic 且名字含 claude → ③ OPENAI(Response)
 * → ④ OPENAI兼容；只配了一个端点就用它（不管名字）；都没有 = 无端点。
 * Vertex 与 Gemini 同族：Gemini 在列时 Gemini 优先，只有 Vertex 就用 Vertex。
 *
 * 这是**发请求前现算**的，不落库——端点改了，解析结果立刻跟着变。
 */
internal object EndpointResolver {
    const val WHY_FOLLOW = "跟随供应商设置"
    const val WHY_UNIQUE = "该端点独有"
    const val WHY_PRIORITY = "多端点都有 · 按优先级"
    const val WHY_NONE = "没有端点列出这个模型"

    data class Pick(val endpoint: ProviderEndpoint?, val why: String)

    fun resolve(provider: ProviderEntry, modelId: String): Pick {
        if (!provider.multiEndpoint) {
            val single = ProviderEndpoint(
                kind = provider.kind,
                baseUrl = provider.baseUrl,
                apiPath = provider.apiPath,
            )
            return Pick(single, WHY_FOLLOW)
        }
        val endpoints = provider.endpoints
        if (endpoints.isEmpty()) return Pick(null, WHY_NONE)
        if (endpoints.size == 1) return Pick(endpoints.first(), WHY_UNIQUE)
        val byKind = endpoints.associateBy { it.kind }
        val lower = modelId.lowercase()
        val geminiNamed = lower.contains("gemini") || lower.contains("gemma")
        if (geminiNamed) {
            byKind[ProviderKinds.WIRE_GEMINI]?.let { return Pick(it, WHY_PRIORITY) }
            byKind[ProviderKinds.WIRE_VERTEX]?.let { return Pick(it, WHY_PRIORITY) }
        }
        if (lower.contains("claude")) {
            byKind[ProviderKinds.WIRE_ANTHROPIC]?.let { return Pick(it, WHY_PRIORITY) }
        }
        byKind[ProviderKinds.WIRE_RESPONSES]?.let { return Pick(it, WHY_PRIORITY) }
        byKind[ProviderKinds.WIRE_OPENAI]?.let { return Pick(it, WHY_PRIORITY) }
        byKind[ProviderKinds.WIRE_VERTEX]?.let { return Pick(it, WHY_PRIORITY) }
        return Pick(null, WHY_NONE)
    }
}

/**
 * 一次请求的**统一出口**（D644）：Kind / Base URL / API 路径 / KEY 全在这里算完。
 *
 * 生效顺序：模型自定义 > 端点自定义 > 供应商级（Base URL / 路径 / KEY 同理）。
 * 四个下发点（聊天、重试、压缩、角色旁路、补描述）都走这里，别再各拼一份——
 * 各拼一份的话，加了多端点之后总有一处还发着供应商级那个地址。
 */
internal object ProviderWire {

    /** 算好的那一份。`poolScope` / `poolKeyId` 非空 = 密钥来自池（401/403 要标这一把）。 */
    data class Wire(
        val kind: String,
        val baseUrl: String,
        val apiPath: String,
        val project: String,
        val region: String,
        val apiKey: String?,
        val poolScope: String?,
        val poolKeyId: String?,
        val why: String,
    )

    /** `null` = 多端点里没有端点能接这个模型。 */
    fun of(context: Context, provider: ProviderEntry, modelId: String): Wire? {
        val pick = EndpointResolver.resolve(provider, modelId)
        val endpoint = pick.endpoint ?: return null
        val customBase = ModelPrefs.endpointBase(context, provider.id, modelId)
        val customPath = ModelPrefs.apiPath(context, provider.id, modelId)
        val customKey = ModelPrefs.keyMode(context, provider.id, modelId)

        var key: String? = null
        var poolScope: String? = null
        var poolKeyId: String? = null
        when (customKey) {
            EndpointKeyModes.SINGLE ->
                key = Vault.loadScope(context, KeyScopes.model(provider.id, modelId))
            EndpointKeyModes.MULTI -> {
                val scope = KeyScopes.model(provider.id, modelId)
                val picked = KeyPool.pick(context, scope)
                key = picked?.value
                if (picked != null) {
                    poolScope = scope
                    poolKeyId = picked.id
                }
            }
            else -> when (endpoint.keyMode) {
                EndpointKeyModes.SINGLE ->
                    key = Vault.loadScope(context, KeyScopes.endpoint(provider.id, endpoint.kind))
                EndpointKeyModes.MULTI -> {
                    val scope = KeyScopes.endpoint(provider.id, endpoint.kind)
                    val picked = KeyPool.pick(context, scope)
                    key = picked?.value
                    if (picked != null) {
                        poolScope = scope
                        poolKeyId = picked.id
                    }
                }
                else -> if (provider.multiKey) {
                    val scope = KeyScopes.provider(provider.id)
                    val picked = KeyPool.pick(context, scope)
                    key = picked?.value
                    if (picked != null) {
                        poolScope = scope
                        poolKeyId = picked.id
                    }
                } else {
                    key = Vault.load(context, provider.id)
                }
            }
        }

        return Wire(
            kind = endpoint.kind,
            baseUrl = customBase ?: endpoint.baseUrl.trim(),
            apiPath = customPath ?: endpoint.apiPath.trim(),
            project = endpoint.project.trim(),
            region = endpoint.region.trim(),
            apiKey = key,
            poolScope = poolScope,
            poolKeyId = poolKeyId,
            why = pick.why,
        )
    }

    /** 递给 FFI 的那一段 `provider`。空字段不发（老调用方与 core 的默认值才不会被空串顶掉）。 */
    fun providerJson(providerId: String, wire: Wire): JSONObject = JSONObject()
        .put("id", providerId)
        .put("kind", wire.kind)
        .put("base_url", wire.baseUrl.trim())
        .also { row -> if (wire.apiPath.isNotBlank()) row.put("api_path", wire.apiPath.trim()) }
        .also { row -> if (wire.project.isNotBlank()) row.put("project", wire.project) }
        .also { row -> if (wire.region.isNotBlank()) row.put("region", wire.region) }
        .also { row -> if (!wire.apiKey.isNullOrBlank()) row.put("api_key", wire.apiKey) }

    /** 删一个模型：它的三项自定义、单 Key、池一起清。 */
    fun clearModel(context: Context, providerId: String, modelId: String) {
        ModelPrefs.clearModel(context, providerId, modelId)
        val scope = KeyScopes.model(providerId, modelId)
        Vault.clearScope(context, scope)
        Vault.clearPoolScope(context, scope)
    }

    /** 删一个供应商：每个端点的单 Key / 池、每个模型的自定义一起清。 */
    fun clearProvider(context: Context, provider: ProviderEntry) {
        ModelPrefs.clearProvider(context, provider.id)
        provider.endpoints.forEach { endpoint ->
            val scope = KeyScopes.endpoint(provider.id, endpoint.kind)
            Vault.clearScope(context, scope)
            Vault.clearPoolScope(context, scope)
        }
        provider.models.forEach { model ->
            val scope = KeyScopes.model(provider.id, model.id)
            Vault.clearScope(context, scope)
            Vault.clearPoolScope(context, scope)
        }
    }
}
