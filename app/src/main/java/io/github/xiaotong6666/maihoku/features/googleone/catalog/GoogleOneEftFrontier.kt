package io.github.xiaotong6666.maihoku.features.googleone.catalog

/**
 * Free-trial ("eft") SKU frontier for Google One AI Pro / Ultra.
 *
 * Google already auto-refunded the old plain `_eft` / `_ip_*p` axes, so this
 * generator crosses only new axes: iOS / Play / Helium namespaces, an optional
 * `.1`..`.30` pool index, extra suffixes, and hyphenated subs_variant stacks.
 *
 * Free time itself lives in the offerId layer below a base plan. The query
 * report already prints offerId, so callers only need these candidate product
 * IDs; no report or hook changes are required.
 */
internal object GoogleOneEftFrontier {
    private data class Duration(val token: String, val months: Int)
    private data class Tier(val token: String, val ultra: Boolean)

    private data class Candidate(
        val id: String,
        val months: Int,
        val tierRank: Int,
        val suffixRank: Int,
        val poolRank: Int,
        val stackRank: Int,
    )

    private val namespaces = listOf("ios", "play", "helium")
    private val tiers = listOf(Tier("ai.ultra", true), Tier("ai.pro", false))
    private val durations = listOf(
        Duration("18months", 18),
        Duration("15months", 15),
        Duration("12months", 12),
        Duration("6months", 6),
        Duration("3months", 3),
        Duration("1month", 1),
    )

    /** Each `.N` pool entry is a separate Play offer/eligibility bucket. */
    private val pools = listOf("") + (1..30).map { ".$it" }

    /** `.acq` is ranked ahead of the plain SKU. */
    private val extraSuffixes = listOf(".acq", "", ".wb", ".sep", ".ss-2026", "_trial", "_intro")

    /** Hyphenated subs_variant stacking under the same base plan. */
    private val subsStacks = listOf("-eft", "-eft-2", "-eft-ss-2026")

    /** offerId layer tokens, mirrored as SKU hints since Play queries by product ID. */
    private val offerLayerTokens = listOf(
        "eft-1month", "eft-3month", "eft-6month", "eft-12month",
        "eft-1mo", "eft-3mo", "eft-6mo", "eft-12mo",
        "eft-15months", "eft-18months",
    )

    private fun rankOfSuffix(suffix: String): Int = when (suffix) {
        ".acq" -> 0
        "" -> 1
        ".wb" -> 2
        ".sep" -> 3
        ".ss-2026" -> 4
        "_trial" -> 5
        "_intro" -> 6
        else -> 7
    }

    private fun rankOfPool(pool: String): Int = if (pool.isEmpty()) 0 else pool.drop(1).toInt()

    val productIds: List<String> = buildList {
        for (ns in namespaces) {
            for (tier in tiers) {
                val tierRank = if (tier.ultra) 0 else 1
                val prefix = "g1.$ns.${tier.token}"
                for (dur in durations) {
                    for (pool in pools) {
                        for (extra in extraSuffixes) {
                            add(
                                Candidate(
                                    id = "$prefix.${dur.token}_eft$pool$extra",
                                    months = dur.months,
                                    tierRank = tierRank,
                                    suffixRank = rankOfSuffix(extra),
                                    poolRank = rankOfPool(pool),
                                    stackRank = 0,
                                ),
                            )
                        }
                    }
                    for (index in subsStacks.indices) {
                        add(
                            Candidate(
                                id = "$prefix.${dur.token}${subsStacks[index]}",
                                months = dur.months,
                                tierRank = tierRank,
                                suffixRank = 7 + index,
                                poolRank = 0,
                                stackRank = index + 1,
                            ),
                        )
                    }
                }
                for (offer in offerLayerTokens) {
                    add(
                        Candidate(
                            id = "$prefix.$offer",
                            months = 0,
                            tierRank = tierRank,
                            suffixRank = 20,
                            poolRank = 0,
                            stackRank = 0,
                        ),
                    )
                }
            }
        }
    }
        .distinctBy { it.id }
        .sortedWith(
            compareBy<Candidate>(
                { -it.months },   // 18m > 15m > 12m > 6m > 3m > 1m
                { it.tierRank },  // Ultra > Pro
                { it.suffixRank },// .acq > plain > other extras
                { it.poolRank },  // base, .1, .2, ... .30
                { it.stackRank },
                { it.id },
            ),
        )
        .map { it.id }
}
