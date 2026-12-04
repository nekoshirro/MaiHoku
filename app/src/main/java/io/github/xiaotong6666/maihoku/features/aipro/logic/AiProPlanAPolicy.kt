package io.github.xiaotong6666.maihoku.features.aipro.logic

/** Pure port of the staged Plan A rules from `multiline_ultra.py`. */
internal data class AiProPlanAState(
    val latestToken: String = "",
    val products: Set<String> = emptySet(),
    val offerTokens: Map<String, String> = emptyMap(),
    val lastStage: String = "",
)

internal data class AiProPurchaseSnapshot(
    val products: Set<String>,
    val token: String,
    val purchaseTime: Long,
    val purchaseState: Int,
)

internal data class AiProPlanAItem(
    val productId: String,
    val offerToken: String,
    val keep: Boolean,
    val replaceFrom: String? = null,
    val replacementMode: Int = 0,
)

internal data class AiProPlanAMessage(
    val stage: String,
    val oldToken: String,
    val items: List<AiProPlanAItem>,
) {
    val expectedProducts: Set<String> get() = items.map { it.productId }.toSet()
}

internal class AiProPlanAException(val reason: Reason) : IllegalArgumentException(reason.name) {
    enum class Reason { MISSING_OFFER, INVALID_STATE }
}

internal object AiProPlanAPolicy {
    const val STAGE_INITIAL = "initial"
    const val STAGE_ADD_ULTRA = "add-ultra"
    const val STAGE_STRIP_BASE = "strip-base"

    const val BASE_SKU = "g1.30gb"
    const val GMAIL_SKU = "g1.workspace_addon"
    const val ULTRA_SKU = "g1.2tb.ai.annual"

    /** Same numeric value as Billing's WITHOUT_PRORATION replacement mode. */
    const val WITHOUT_PRORATION = 3

    fun productsForQuery(stage: String): List<String> = when (stage) {
        STAGE_INITIAL -> listOf(BASE_SKU, GMAIL_SKU)
        STAGE_ADD_ULTRA -> listOf(BASE_SKU, ULTRA_SKU)
        STAGE_STRIP_BASE -> listOf(ULTRA_SKU)
        else -> listOf(BASE_SKU, GMAIL_SKU, ULTRA_SKU)
    }

    fun validateStage(stage: String, state: AiProPlanAState) {
        when (stage) {
            STAGE_ADD_ULTRA -> {
                if (state.lastStage != STAGE_INITIAL ||
                    state.products != setOf(BASE_SKU, GMAIL_SKU)
                ) {
                    throw AiProPlanAException(AiProPlanAException.Reason.INVALID_STATE)
                }
            }

            STAGE_STRIP_BASE -> {
                if (state.lastStage != STAGE_ADD_ULTRA ||
                    state.products != setOf(BASE_SKU, ULTRA_SKU)
                ) {
                    throw AiProPlanAException(AiProPlanAException.Reason.INVALID_STATE)
                }
            }
        }
    }

    fun buildMessage(
        stage: String,
        offers: List<AiProOfferSnapshot>,
        state: AiProPlanAState,
    ): AiProPlanAMessage {
        validateStage(stage, state)
        val oldToken = if (stage == STAGE_INITIAL) {
            ""
        } else {
            state.latestToken.ifBlank {
                throw AiProPlanAException(AiProPlanAException.Reason.INVALID_STATE)
            }
        }
        val items = when (stage) {
            STAGE_INITIAL -> listOf(
                AiProPlanAItem(
                    BASE_SKU,
                    selectRegularOffer(offers, BASE_SKU).offerToken,
                    keep = false,
                ),
                AiProPlanAItem(
                    GMAIL_SKU,
                    selectRegularOffer(offers, GMAIL_SKU).offerToken,
                    keep = false,
                ),
            )

            STAGE_ADD_ULTRA -> {
                val baseToken = state.offerTokens[BASE_SKU]?.takeIf { it.isNotBlank() }
                    ?: throw AiProPlanAException(AiProPlanAException.Reason.MISSING_OFFER)
                listOf(
                    AiProPlanAItem(BASE_SKU, baseToken, keep = true),
                    AiProPlanAItem(
                        ULTRA_SKU,
                        selectRegularOffer(offers, ULTRA_SKU).offerToken,
                        keep = false,
                        replaceFrom = GMAIL_SKU,
                        replacementMode = WITHOUT_PRORATION,
                    ),
                )
            }

            STAGE_STRIP_BASE -> {
                val ultraToken = state.offerTokens[ULTRA_SKU]?.takeIf { it.isNotBlank() }
                    ?: throw AiProPlanAException(AiProPlanAException.Reason.MISSING_OFFER)
                listOf(AiProPlanAItem(ULTRA_SKU, ultraToken, keep = true))
            }

            else -> throw AiProPlanAException(AiProPlanAException.Reason.INVALID_STATE)
        }
        return AiProPlanAMessage(stage, oldToken, items)
    }

    fun selectRegularOffer(offers: List<AiProOfferSnapshot>, productId: String): AiProOfferSnapshot {
        val regular = offers.filter { offer ->
            offer.productId == productId &&
                offer.offerToken.isNotBlank() &&
                offer.phases.size == 1 &&
                offer.phases[0].amountMicros > 0L &&
                offer.phases[0].billingPeriod in setOf("P1M", "P1Y")
        }
        return regular.firstOrNull { it.phases[0].billingPeriod == "P1Y" }
            ?: regular.firstOrNull()
            ?: throw AiProPlanAException(AiProPlanAException.Reason.MISSING_OFFER)
    }

    fun selectStagePurchase(
        purchases: List<AiProPurchaseSnapshot>,
        expectedProducts: Set<String>,
        previousToken: String,
    ): AiProPurchaseSnapshot? = purchases
        .filter {
            it.purchaseState == 1 &&
                it.token.isNotBlank() &&
                it.token != previousToken &&
                it.products == expectedProducts
        }
        .maxByOrNull { it.purchaseTime }

    fun selectStripBasePurchase(
        purchases: List<AiProPurchaseSnapshot>,
        previousToken: String,
    ): AiProPurchaseSnapshot? = selectStagePurchase(purchases, setOf(ULTRA_SKU), previousToken)
        ?: purchases.firstOrNull {
            it.purchaseState == 1 &&
                it.token == previousToken &&
                it.products == setOf(BASE_SKU, ULTRA_SKU)
        }
}
