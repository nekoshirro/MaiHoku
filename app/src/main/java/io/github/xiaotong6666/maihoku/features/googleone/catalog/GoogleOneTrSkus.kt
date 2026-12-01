package io.github.xiaotong6666.maihoku.features.googleone.catalog

/**
 * Turkey / iOS in-app-purchase parity SKUs.
 *
 * Mirrors the two Shadowrocket HTTP response body rewrites applied to
 * `^https://one.google.com/ai\?.*$` from:
 * https://www.iamlay.com/post/turkey-gemini-ultra-ios-subscription
 * Snapshot: 2026-12-01.
 *
 * These are plain Play Billing subscriptions queried by product ID. The
 * module does not MITM HTTPS; actual prices still follow the Play account
 * region, not the SKU name.
 */
internal object GoogleOneTrSkus {
    /** Source SKU in the page body to its rewritten `.m` SKU. */
    val rewritePairs: List<Pair<String, String>> = listOf(
        "g1.30tb.ai.pro.m" to "g1.30tb.m",
        "g1.20tb.m.v2" to "g1.20tb.m",
    )

    /** Rewritten SKUs plus plausible `.m` variants; deduped and sorted. */
    val productIds: List<String> = (
        rewritePairs.map { it.second } + listOf(
            "g1.20tb.m",
            "g1.30tb.m",
            "g1.20tb.m.v2",
            "g1.20tb.m.annual",
            "g1.20tb.m.1month_eft",
            "g1.20tb.m.3months_ip_75p.acq",
            "g1.30tb.m.1month_eft",
            "g1.30tb.m.annual",
        )
        ).distinct().sorted()

    /** Maps a source SKU to its rewritten `.m` SKU, or null if not covered. */
    fun rewriteOf(id: String): String? = rewritePairs.firstOrNull { it.first == id }?.second
}
