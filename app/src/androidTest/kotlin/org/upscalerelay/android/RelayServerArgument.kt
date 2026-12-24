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
    return host!!
}

/**
 * The quality level a device test plays, `-e auditTier <level>`, or [default].
 * The server lists every level, also those it cannot make: one without a GPU
 * makes lossless-hevc only.
 */
internal fun relayTier(default: String = "hevc-qp18"): String = argument("auditTier") ?: default

/**
 * Two levels, for a test that changes from the first to the second:
 * `-e auditTier <level> -e otherTier <level>`. Without both it is skipped.
 */
internal fun requiredRelayTiers(): Pair<String, String> {
    val first = argument("auditTier")
    val second = argument("otherTier")
    assumeTrue(
        "pass -e auditTier and -e otherTier <two quality levels the server can make>",
        first != null && second != null && first != second,
    )
    return first!! to second!!
}

private fun argument(name: String): String? =
    InstrumentationRegistry.getArguments().getString(name)?.takeIf(String::isNotBlank)
