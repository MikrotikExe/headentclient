package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf

/**
 * MXD1: "Archive by server folders" (Settings -> Archive).
 *
 * Adds a "By folder" view to the archive (phone, modern and classic TV): the recordings as they
 * are stored on the server's disk. It only makes sense for whoever sorts the recordings into
 * folders of their own on the server, so it is off by default. The view needs the file paths the
 * server sends with the recordings; see DvrFolders.
 */
object ArchiveFolderPref {
    private val pref = BoolPref("archive_by_folder", false)

    fun get(context: Context): Boolean = pref.get(context)

    /** Compose state shared by every screen, so a change in the Settings shows up at once. */
    fun stateOf(context: Context): MutableState<Boolean> = pref.stateOf(context)

    fun set(context: Context, enabled: Boolean) {
        pref.set(context, enabled)
    }

    /**
     * Whether the recordings of a server come with file paths: server id to yes/no, written by
     * DvrViewModel from whatever it loaded (the archive, a part of it or a page — a server either
     * sends the paths or it does not). null = not known (nothing loaded yet, or no recordings).
     */
    val serverPaths: MutableState<Pair<String, Boolean>?> = mutableStateOf(null)

    /** Recordings of server [serverId] are loaded and none of them has a file path. */
    fun noPaths(serverId: String?): Boolean =
        serverPaths.value?.let { it.first == serverId && !it.second } ?: false
}
