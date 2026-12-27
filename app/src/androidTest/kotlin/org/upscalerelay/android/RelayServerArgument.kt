package org.upscalerelay.android

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue

/**
 * The relay a device test runs against, `-e auditHost <address>`. There is no
 * default, so a run never reaches a server nobody named: without it the test
 * is skipped.
 */
internal fun requiredRelayHost(): String {
    val host = argument("auditHost")
    assumeTrue("pass -e auditHost <relay server>", host != null)
    // Here and not only where they are used, which is often on the app's main thread.
    listOf("auditTier", "otherTier").forEach(::tierArgument)
    return host!!
}

/**
 * The quality level a device test plays, `-e auditTier <level>`, or [default].
 * The server lists every level, also those it cannot make: one without a GPU
 * makes lossless-hevc only.
 */
internal fun relayTier(default: String = "hevc-qp18"): String = tierArgument("auditTier") ?: default

/**
 * Two levels, for a test that changes from the first to the second:
 * `-e auditTier <level> -e otherTier <level>`. Without both it is skipped.
 */
internal fun requiredRelayTiers(): Pair<String, String> {
    val first = tierArgument("auditTier")
    val second = tierArgument("otherTier")
    assumeTrue(
        "pass -e auditTier and -e otherTier <two quality levels the server can make>",
        first != null && second != null && first != second,
    )
    return first!! to second!!
}

/** The app would keep its earlier choice for a level it does not know, and the test pass with that. */
private fun tierArgument(name: String): String? = argument(name)?.also {
    require(it in KNOWN_TIERS) { "-e $name $it: not one of $KNOWN_TIERS" }
}

/** The app takes its levels from the server, too late to catch a mistyped argument here. */
private val KNOWN_TIERS = setOf(
    "lossless-hevc", "hevc-qp2", "hevc-qp4", "hevc-qp6",
    "hevc-qp10", "hevc-qp14", "hevc-qp18", "hevc-qp26",
)

private fun argument(name: String): String? =
    InstrumentationRegistry.getArguments().getString(name)?.takeIf(String::isNotBlank)
