package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf

/**
 * M792: "Recordings per page" (Settings -> General -> Recordings): 50 / 100 / 200 / all.
 *
 * "All" (the default) is the behaviour up to now: the whole archive is loaded at once. With a
 * page size, "All recordings" in the archive shows one page at a time. Over the HTTP API the page
 * comes from the server (grid_finished with start/limit), and the app then loads only the
 * recordings of the last days for the programme guide plus the ones being watched; the whole
 * archive is loaded only when a section that needs it is opened (genres, by channel, search).
 * Over HTSP the server always sends the whole list, so there the pages are cut from it locally.
 */
object ArchivePagePref {
    private const val PREFS = "app_prefs"
    private const val KEY = "archive_page_size"

    const val ALL = "all"
    val options = listOf("50", "100", "200", ALL)

    private var state: MutableState<String>? = null

    fun get(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, ALL)
            ?.takeIf { it in options } ?: ALL

    /** The page size, 0 = no paging. */
    fun size(context: Context): Int = get(context).toIntOrNull() ?: 0

    /** Compose state shared by every screen, so a change in the Settings shows up at once. */
    fun stateOf(context: Context): MutableState<String> =
        state ?: mutableStateOf(get(context)).also { state = it }

    fun set(context: Context, value: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, value).apply()
        stateOf(context).value = value
    }
}
