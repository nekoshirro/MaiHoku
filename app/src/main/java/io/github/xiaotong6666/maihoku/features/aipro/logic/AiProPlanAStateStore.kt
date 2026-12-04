package io.github.xiaotong6666.maihoku.features.aipro.logic

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** On-device replacement for the host-side Plan A JSON state file. */
internal class AiProPlanAStateStore(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    @Synchronized
    fun load(): AiProPlanAState {
        val raw = preferences.getString(KEY_STATE, null) ?: return AiProPlanAState()
        return runCatching {
            val data = JSONObject(raw)
            AiProPlanAState(
                latestToken = data.optString("latest_token"),
                products = data.optJSONArray("products").toStringSet(),
                offerTokens = data.optJSONObject("offer_tokens").toStringMap(),
                lastStage = data.optString("last_stage"),
            )
        }.getOrDefault(AiProPlanAState())
    }

    @Synchronized
    fun record(
        purchase: AiProPurchaseSnapshot,
        offerTokens: Map<String, String>,
        stage: String,
    ): AiProPlanAState {
        val previous = load()
        val state = AiProPlanAState(
            latestToken = purchase.token,
            products = purchase.products,
            offerTokens = previous.offerTokens + offerTokens.filterValues { it.isNotBlank() },
            lastStage = stage,
        )
        preferences.edit().putString(KEY_STATE, state.toJson().toString()).apply()
        return state
    }

    @Synchronized
    fun reset() {
        preferences.edit().remove(KEY_STATE).apply()
    }

    private fun AiProPlanAState.toJson(): JSONObject = JSONObject()
        .put("latest_token", latestToken)
        .put("products", JSONArray(products.toList()))
        .put("offer_tokens", JSONObject(offerTokens))
        .put("last_stage", lastStage)

    private fun JSONArray?.toStringSet(): Set<String> {
        if (this == null) return emptySet()
        return buildSet {
            for (index in 0 until length()) {
                optString(index).takeIf { it.isNotBlank() }?.let(::add)
            }
        }
    }

    private fun JSONObject?.toStringMap(): Map<String, String> {
        if (this == null) return emptyMap()
        return buildMap {
            val keys = keys()
            while (keys.hasNext()) {
                val key = keys.next()
                optString(key).takeIf { it.isNotBlank() }?.let { put(key, it) }
            }
        }
    }

    private companion object {
        const val PREFERENCES = "maihoku_aipro_plan_a"
        const val KEY_STATE = "state"
    }
}
