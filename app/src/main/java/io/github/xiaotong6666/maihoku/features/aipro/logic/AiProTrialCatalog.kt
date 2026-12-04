package io.github.xiaotong6666.maihoku.features.aipro.logic

import io.github.xiaotong6666.maihoku.features.googleone.billing.OfferPhase
import kotlin.math.abs

/** Immutable offer shape shared by the billing session and the pure catalog tests. */
internal data class AiProOfferSnapshot(
    val productId: String,
    val offerId: String,
    val offerToken: String,
    val phases: List<OfferPhase>,
)

internal data class AiProTrial(
    val productId: String,
    val offerId: String,
    val offerToken: String,
    val period: String,
    val months: Double,
)

/**
 * Candidate list and filtering rules copied from the Frida `pro_trials.py` script.
 * The 15-month tier is excluded because Play rejects it when the checkout is launched.
 */
internal object AiProTrialCatalog {
    const val EXCLUDED_MONTHS = 15.0

    val candidateSkus = listOf(
        "g1.2tb.ai.18months_eft",
        "g1.2tb.ai.12months_eft",
        "g1.2tb.ai.9months_eft",
        "g1.2tb.ai.6months_eft",
        "g1.2tb.ai.4months_eft",
        "g1.2tb.ai.3months_eft",
        "g1.2tb.ai.2months_eft",
        "g1.2tb.ai.1month_eft",
        "g1.2tb.ai.subs_variant",
        "g1.5tb.ai.12months_eft",
        "g1.5tb.ai.6months_eft",
        "g1.30tb.ai.12months_eft",
        "g1.play.2tb.ai",
        "g1.play.2tb.ai.student",
        "g1.play.ai",
        "g1.ai.2tb.12months_eft",
        "g1.ai.5tb.12months_eft",
        "g1.gemini.2tb.12months_eft",
    )

    private val periodPattern = Regex("^P(?:(\\d+)Y)?(?:(\\d+)M)?(?:(\\d+)W)?(?:(\\d+)D)?$")

    /** Mirrors `period_to_months` in the source script. */
    fun months(period: String?): Double {
        if (period.isNullOrBlank()) return 0.0
        val match = periodPattern.matchEntire(period.trim()) ?: return 0.0
        val years = match.groupValues[1].ifEmpty { "0" }.toIntOrNull() ?: 0
        val months = match.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: 0
        val weeks = match.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: 0
        val days = match.groupValues[4].ifEmpty { "0" }.toIntOrNull() ?: 0
        return years * 12.0 + months + weeks * 7.0 / 30.0 + days / 30.0
    }

    fun select(offers: List<AiProOfferSnapshot>): List<AiProTrial> {
        val seen = mutableSetOf<String>()
        return offers.asSequence()
            .mapNotNull { offer ->
                val first = offer.phases.firstOrNull() ?: return@mapNotNull null
                if (first.amountMicros != 0L) return@mapNotNull null
                val months = months(first.billingPeriod)
                if (months <= 0.0) return@mapNotNull null
                AiProTrial(
                    productId = offer.productId,
                    offerId = offer.offerId,
                    offerToken = offer.offerToken,
                    period = first.billingPeriod,
                    months = months,
                )
            }
            .filter { abs(it.months - EXCLUDED_MONTHS) >= 0.01 }
            .filter { seen.add(it.productId) }
            .sortedWith(compareBy({ it.months }, { it.productId }))
            .toList()
    }
}
