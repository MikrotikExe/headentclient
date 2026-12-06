package sk.tvhclient.android

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import sk.tvhclient.shared.epg.ProgrammeSearch

/**
 * M828: "Search links for programmes (ČSFD, IMDb)" (Settings -> General -> EPG).
 *
 * Adds two buttons to the detail of a programme and of a recording; they open the system
 * browser with the site's search for the title. Nothing is downloaded into the app. Off by default.
 */
object ProgrammeSearchPref {
    private const val PREFS = "app_prefs"
    private const val KEY = "programme_search_links"

    private var state: MutableState<Boolean>? = null

    fun get(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)

    /** Compose state shared by every screen, so a change in the Settings shows up at once. */
    fun stateOf(context: Context): MutableState<Boolean> =
        state ?: mutableStateOf(get(context)).also { state = it }

    fun set(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY, enabled).apply()
        stateOf(context).value = enabled
    }
}

/** M828: the two search addresses of one programme title. */
internal class ProgrammeSearchTargets(val csfdUrl: String, val imdbUrl: String)

internal object ProgrammeSearchLinks {
    private fun viewIntent(url: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)

    /**
     * M828: is there an app that opens a web address? A TV box usually has no browser; some
     * only carry a system stub that answers the intent with a "no app" toast — that does not count.
     * (Android 11+: the manifest declares the matching <queries> entry.)
     */
    @Suppress("DEPRECATION")
    fun canOpenWeb(context: Context): Boolean = runCatching {
        context.packageManager
            .queryIntentActivities(viewIntent("https://www.csfd.cz/"), PackageManager.MATCH_DEFAULT_ONLY)
            .any { it.activityInfo?.packageName?.contains("frameworkpackagestubs") == false }
    }.getOrDefault(false)

    /** M828: hands the address to the system browser; a failure is silent (nothing to open it with). */
    fun open(context: Context, url: String) {
        if (url.isEmpty()) return
        runCatching {
            // NEW_TASK: the context need not be an activity (a dialog's wrapped context)
            context.startActivity(viewIntent(url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

/**
 * M828: the search addresses for [title], or null when the buttons must not be shown — the
 * setting is off, the title is empty or no app on the device opens a web address.
 */
@Composable
internal fun rememberProgrammeSearch(title: String): ProgrammeSearchTargets? {
    val ctx = LocalContext.current
    if (!ProgrammeSearchPref.stateOf(ctx).value) return null
    val canOpen = remember { ProgrammeSearchLinks.canOpenWeb(ctx) }
    if (!canOpen) return null
    return remember(title) {
        val csfd = ProgrammeSearch.csfdUrl(title)
        if (csfd.isEmpty()) null else ProgrammeSearchTargets(csfd, ProgrammeSearch.imdbUrl(title))
    }
}

/**
 * M828: the "More about the programme" block of a programme detail — a small heading and two
 * outlined buttons side by side, focusable with the D-pad like the detail's other buttons.
 * Draws nothing (not even the leading [spaceBefore]) when the links are not available.
 */
@Composable
internal fun ProgrammeSearchBlock(title: String, spaceBefore: Int = 16) {
    val targets = rememberProgrammeSearch(title) ?: return
    val ctx = LocalContext.current
    val shape = RoundedCornerShape(20.dp)
    Column(Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(spaceBefore.dp))
        Text(
            stringResource(R.string.search_links_heading),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { ProgrammeSearchLinks.open(ctx, targets.csfdUrl) },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f).dpadFocusable(shape)
            ) {
                Text(stringResource(R.string.search_on_csfd), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(
                onClick = { ProgrammeSearchLinks.open(ctx, targets.imdbUrl) },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f).dpadFocusable(shape)
            ) {
                Text(stringResource(R.string.search_on_imdb), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
