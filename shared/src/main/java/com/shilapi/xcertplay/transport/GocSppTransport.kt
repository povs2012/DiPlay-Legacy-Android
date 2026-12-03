package com.shilapi.xcertplay.transport

import android.net.LocalSocketAddress
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale

/**
 * The raw byte pipe to gocsdk's SPP listener.
 *
 * There is no framing here on purpose - gocsdk hands out RFCOMM bytes exactly as the iPhone sent them,
 * so this side only moves bytes and marks who owns each direction at a time. A recv that times out says so by returning null;
 * an empty array says the phone hung up.
 */
internal class GocSppTransport private constructor(private val socketSocketHolder: AndroidGocSppSocket) :
    BlockingDuplexByteStream {

    private val input = socketSocketHolder.socket.getInputStream()
    private val output = socketSocketHolder.socket.getOutputStream()
    private val closedLock = Any()
    private val recvLock = Any()
    private val sendLock = Any()
    private var closed = false

    private fun isClosed(): Boolean = synchronized(closedLock) { closed }

    override fun close() {
        val shouldClose = synchronized(closedLock) {
            if (closed) {
                false
            } else {
                closed = true
                true
            }
        }
        if (shouldClose) socketSocketHolder.close()
    }

    /** Closes on the way out, folding a secondary close failure into [error] rather than over it. */
    private fun closeAndSuppress(error: IOException) {
        try {
            close()
        } catch (t: Throwable) {
            if (t is Error) throw t
            if (t !== error) error.addSuppressed(t)
        }
    }

    override fun send(data: ByteArray) {
        synchronized(sendLock) {
            if (isClosed()) throw IOException("GOC SPP transport is closed")
            try {
                output.write(data)
                output.flush()
            } catch (e: IOException) {
                closeAndSuppress(e)
                throw e
            }
        }
    }

    /**
     * Reads up to [maxBytes] within [timeoutMillis].
     *
     * Null means the timeout expired with nothing to deliver - the ordinary answer between frames, and
     * the one the link pump polls on. Empty means the peer ended its output. A read failure that is
     * neither a timeout nor a transient EAGAIN closes this transport before the error leaves.
     */
    override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
        if (maxBytes <= 0) throw IllegalArgumentException("maxBytes must be positive")
        if (timeoutMillis < 0) throw IllegalArgumentException("timeoutMillis must not be negative")
        synchronized(recvLock) {
            if (isClosed()) return EMPTY
            if (timeoutMillis == 0L) {
                try {
                    if (input.available() == 0) return null
                } catch (_: SocketTimeoutException) {
                    return null
                } catch (e: IOException) {
                    if (isClosed()) return EMPTY
                    return transientOrNull(e)
                }
            }
            socketSocketHolder.socket.soTimeout =
                timeoutMillis.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            val buffer = ByteArray(maxBytes)
            val read = try {
                input.read(buffer)
            } catch (_: SocketTimeoutException) {
                return null
            } catch (e: IOException) {
                if (isClosed()) return EMPTY
                return transientOrNull(e)
            }
            return when {
                read < 0 -> EMPTY
                read == 0 -> null
                read == maxBytes -> buffer
                else -> buffer.copyOf(read)
            }
        }
    }

    /**
     * A wrapped timeout or an EAGAIN-shaped errno is this poll's "nothing yet"; anything else is a dead
     * transport - closed here, then rethrown for the pump to finish the session with.
     */
    private fun transientOrNull(e: IOException): ByteArray? {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is SocketTimeoutException) return null
            val message = cause.message ?: ""
            if (TRANSIENT_MESSAGES.any { message.endsWith(it, ignoreCase = true) }) return null
            cause = cause.cause
        }
        closeAndSuppress(e)
        throw e
    }

    companion object {
        private const val SOCKET_NAME = "goc_spp"
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_DELAY_MILLIS = 200L
        private const val ATTEMPTS_TEXT = "after 3 attempts"

        /** The address shapes a paired iPhone can arrive in: bare or colon-separated. */
        private val BARE_ADDRESS = Regex("^[0-9A-Fa-f]{12}$")
        private val COLON_ADDRESS = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        /** Errnos meaning "nobody is listening yet" - the candidate may still be coming up. */
        private val RETRYABLE_MESSAGES = listOf(
            "ENOENT",
            "ECONNREFUSED",
            "No such file or directory",
            "Connection refused",
        )

        /** Errnos meaning "try this poll again later". */
        private val TRANSIENT_MESSAGES = listOf(
            "EAGAIN",
            "EWOULDBLOCK",
            "Try again",
            "Resource temporarily unavailable",
        )

        private val EMPTY = ByteArray(0)

        /**
         * Connects to gocsdk's reserved SPP socket and tells it which phone to bridge.
         *
         * The twelve address characters go over the wire first, before any iAP2 byte: that is how the
         * patched gocsdk knows which connected iPhone this stream belongs to. A listener that is not up
         * yet - the candidate still starting - is retried briefly rather than failed outright.
         */
        fun connect(address: String): GocSppTransport {
            val trimmed = address.trim()
            if (!BARE_ADDRESS.matches(trimmed) && !COLON_ADDRESS.matches(trimmed)) {
                throw IllegalArgumentException(
                    "Bluetooth address must contain exactly 12 hexadecimal digits",
                )
            }
            val normalized = trimmed.replace(":", "").uppercase(Locale.US)
            var lastError: IOException? = null
            var attempt = 1
            while (attempt <= MAX_ATTEMPTS) {
                val socket = AndroidGocSppSocket()
                try {
                    socket.socket.connect(
                        LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.RESERVED),
                    )
                    try {
                        val transport = GocSppTransport(socket)
                        synchronized(transport.sendLock) {
                            try {
                                transport.output.write(normalized.toByteArray(Charsets.US_ASCII))
                                transport.output.flush()
                            } catch (e: IOException) {
                                transport.closeAndSuppress(e)
                                throw e
                            }
                        }
                        return transport
                    } catch (t: Throwable) {
                        try {
                            socket.close()
                        } catch (t2: Throwable) {
                            if (t2 is Error) throw t2
                            if (t2 !== t) t.addSuppressed(t2)
                        }
                        throw t
                    }
                } catch (e: IOException) {
                    try {
                        socket.close()
                    } catch (t: Throwable) {
                        if (t is Error) throw t
                        if (t !== e) e.addSuppressed(t)
                    }
                    var retryable = false
                    var cause: Throwable? = e
                    while (!retryable && cause != null) {
                        val message = cause.message ?: ""
                        retryable = RETRYABLE_MESSAGES.any { message.endsWith(it, ignoreCase = true) }
                        cause = cause.cause
                    }
                    lastError = e
                    if (!retryable || attempt == MAX_ATTEMPTS) break
                    try {
                        Thread.sleep(RETRY_DELAY_MILLIS)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Interrupted while waiting for GOC SPP socket", interrupted)
                    }
                    attempt++
                }
            }
            throw IOException("Could not connect to reserved LocalSocket goc_spp $ATTEMPTS_TEXT", lastError)
        }
    }
}
