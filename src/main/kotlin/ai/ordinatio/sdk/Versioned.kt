package ai.ordinatio.sdk

/**
 * Changes a record that carries a version without overwriting someone else's change: read the record and its version, change it with the version just read,
 * and when the server says the record moved on (409), read again and try a few more times.
 *
 * @param maxRounds Rounds in total, the first included. Default 3.
 * @param read Reads the record and returns its current version.
 * @param write Makes the change with that version. A 409 from this call starts the next round.
 */
public suspend fun <T> updateWithVersion(maxRounds: Int = 3, read: suspend () -> Long, write: suspend (version: Long) -> T): T {
    var round = 1
    while (true) {
        val version = read()
        try {
            return write(version)
        } catch (error: OrdinatioApiException) {
            if (!error.isConflict || round >= maxRounds) throw error
            round += 1
        }
    }
}
