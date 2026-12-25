package sk.tvhclient.shared.api

/**
 * Issue #110: continuing a download without ever losing what is already on the disk.
 *
 * Tvheadend does not answer 416 to a Range that starts at the end of the file: http_serve_file()
 * (webui.c) returns 200 with a short HTML page. Taken as "the Range was ignored, here is the whole
 * file", that page replaced a complete recording.
 */
object DownloadResume {
    /**
     * Where to continue from with [have] bytes on the disk. One byte is asked for again, so that a
     * complete file gets a normal 206 with the real total instead of the answer above.
     */
    fun offset(have: Long): Long = if (have > 1) have - 1 else 0L

    /**
     * May a 200 to a request with a Range replace the [have] bytes on the disk? Only the whole
     * recording may: not a web page, and nothing that is known to be shorter than what we have.
     */
    fun mayRestart(have: Long, contentType: String?, contentLength: Long?): Boolean {
        if (have <= 0) return true
        if (contentType?.trim()?.startsWith("text/html", ignoreCase = true) == true) return false
        return contentLength == null || contentLength >= have
    }
}
