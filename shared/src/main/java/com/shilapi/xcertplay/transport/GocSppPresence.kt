package com.shilapi.xcertplay.transport

import java.io.File

/**
 * Whether something on the head unit is listening on the gocsdk SPP socket.
 *
 * The reserved-namespace socket shows up in the unix socket table, so presence is a scan of
 * `/proc/net/unix` for a line ending in the socket's name — no round trip, no service call. A head
 * unit where the file cannot be read answers false: the caller treats that as "not listening".
 */
internal object GocSppPresence {

    private const val SOCKET_NAME = "goc_spp"

    /** True when `/proc/net/unix` has an entry ending in [SOCKET_NAME]. */
    fun isListening(): Boolean =
        try {
            File("/proc/net/unix").bufferedReader(bufferSize = 8192).useLines { lines ->
                lines.any { it.endsWith(SOCKET_NAME) }
            }
        } catch (_: Throwable) {
            false
        }
}
