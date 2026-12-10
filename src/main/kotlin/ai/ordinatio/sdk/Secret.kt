package ai.ordinatio.sdk

/** A key or token held by the client. It never prints: string templates, logs and a debugger show a mask. */
internal class Secret(val value: String) {
    override fun toString(): String = "•••"
}
