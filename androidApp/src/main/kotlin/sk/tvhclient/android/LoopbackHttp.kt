package sk.tvhclient.android

import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executor

/**
 * M838: the parts the two loopback HTTP servers ([DvrProxy], [LiveHttpBridge]) had as identical
 * copies: the accept loop, reading a header line and the body-less answer.
 */
internal object LoopbackHttp {
    /** Accepts connections until [s] is closed; each one is handled on [pool] and closed afterwards. */
    fun acceptLoop(s: ServerSocket, pool: Executor, handle: (Socket) -> Unit) {
        while (!s.isClosed) {
            val c = try { s.accept() } catch (_: Throwable) { break }
            pool.execute { runCatching { handle(c) }; runCatching { c.close() } }
        }
    }

    /** One line without its line end; null at the end of the stream or when it is longer than 8192 characters. */
    fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
    }

    /** An answer without a body ("HTTP/1.1 code msg", Connection: close), flushed. */
    fun simple(out: OutputStream, code: Int, msg: String) {
        out.write("HTTP/1.1 $code $msg\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }
}
