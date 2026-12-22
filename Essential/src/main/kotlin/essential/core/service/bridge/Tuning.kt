package essential.core.service.bridge

/*
 * Hardcoded tuning for the server bridge. Not in config.yaml; ships with the build, and is left out of it
 * together with the service (-PexcludeModules=bridge).
 */

internal object BridgeTuning {
    /** Longest line either side reads from the bridge socket, in characters (8 KiB). */
    const val MAX_LINE_LENGTH = 8 * 1024

    /** Longest crash report the server accepts from a client, in bytes (64 KiB). */
    const val MAX_CRASH_REPORT_LENGTH = 64 * 1024

    /** Longest line the server reads before authentication; "auth-response" and a 43 character HMAC fit. */
    const val MAX_AUTH_LINE_LENGTH = 64

    /** Lines the client may queue for sending before new ones are refused. */
    const val CLIENT_QUEUE_CAPACITY = 128

    /** Failed connections in one outage after which the client reports it as an error; it keeps retrying. */
    const val RECONNECT_ERROR_AFTER_ATTEMPTS = 5

    /** Pause before the first reconnect, in milliseconds; doubles up to [MAX_RECONNECT_DELAY_MS]. */
    const val RECONNECT_DELAY_MS = 5_000L

    /** A connection that lasted this long ends the outage before it, in milliseconds. */
    const val STABLE_CONNECTION_MS = 10_000L

    /** Longest pause between two reconnects, in milliseconds. */
    const val MAX_RECONNECT_DELAY_MS = 60_000L

    /** Timeout for the client's TCP connect, in milliseconds. */
    const val CONNECT_TIMEOUT_MS = 5_000

    /** Read timeout while the client runs the authentication handshake, in milliseconds. */
    const val AUTH_READ_TIMEOUT_MS = 10_000

    /** Longest the server lets a whole handshake take before it drops the connection, in milliseconds. */
    const val HANDSHAKE_TIMEOUT_MS = 10_000L

    /** Longest one outgoing server line may block before the peer is dropped, in milliseconds. */
    const val SEND_TIMEOUT_MS = 5_000L

    /** Broadcasts that may wait for the server's sender thread before new ones are refused. */
    const val SERVER_SEND_QUEUE_CAPACITY = 128

    /** How long the client's writer waits for a queued line before checking the connection, in milliseconds. */
    const val WRITER_POLL_MS = 100L

    /** Clients the bridge server accepts at once; more are turned away. */
    const val MAX_CLIENTS = 32

    /** Idle time before a connection thread is ended, in seconds. */
    const val SERVER_THREAD_KEEP_ALIVE_SECONDS = 60L
}
