package com.shilapi.xcertplay.transport

import android.net.LocalSocket

/** The real thing: a local socket to the reserved-namespace listener gocsdk holds open for us. */
internal class AndroidGocSppSocket : GocSppSocket {

    /** SOCKET_STREAM over the reserved namespace - the socket gocsdk's patched build listens on. */
    val socket = LocalSocket(LocalSocket.SOCKET_STREAM)

    override fun close() {
        socket.close()
    }
}
