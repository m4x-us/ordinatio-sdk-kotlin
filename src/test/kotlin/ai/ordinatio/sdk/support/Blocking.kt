package ai.ordinatio.sdk.support

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A test body that runs on the real clock and gives up after 20 seconds, so a mutation that makes a call wait for ever cannot hang the build. */
fun blocking(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000) { body() } }
