package org.upscalerelay.android

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue

/**
 * The relay a device test runs against, `-e auditHost <address>`. There is no
 * default, so a run never reaches a server nobody named: without it the test
 * is skipped.
 */
internal fun requiredRelayHost(): String {
    val host = InstrumentationRegistry.getArguments().getString("auditHost")
    assumeTrue("pass -e auditHost <relay server>", !host.isNullOrBlank())
    return host!!
}
