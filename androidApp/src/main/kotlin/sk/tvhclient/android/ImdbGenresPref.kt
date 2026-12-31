package sk.tvhclient.android

import android.content.Context
import androidx.compose.runtime.MutableState

/**
 * M935: the Archive may look up the genre of films and series online, on IMDb - it sends the titles
 * of those recordings there. Off by default; nothing is sent to IMDb unless the user turns it on.
 * Genres found earlier stay in the local cache and are used either way.
 */
object ImdbGenresPref {
    private val pref = BoolPref("imdb_genres_online", false)

    fun get(context: Context): Boolean = pref.get(context)

    fun stateOf(context: Context): MutableState<Boolean> = pref.stateOf(context)

    fun set(context: Context, enabled: Boolean) = pref.set(context, enabled)
}
