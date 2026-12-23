package sk.tvhclient.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import sk.tvhclient.shared.model.DvrClassifier
import sk.tvhclient.shared.model.DvrEntry
import java.lang.ref.WeakReference

/**
 * M907 (issue #80): the recordings of one genre sorted into its sub-genres, worked out off the main
 * thread. [source] = the list of the genre it was made from, [key] = what else the result depends on
 * (the title corpus, the IMDb data), [bySub] = sub-genre -> its recordings in the order of [source],
 * [seriesOf] = sub-genre -> series title -> its recordings (series-like genres only).
 * Not a data class on purpose: comparing two of them must not walk the archive.
 */
internal class DvrSubs(
    val source: List<DvrEntry>,
    val cat: String,
    val key: Any,
    val bySub: Map<String, List<DvrEntry>>,
    val seriesOf: Map<String, Map<String, List<DvrEntry>>>
)

/** The result shown last - all three levels of a genre (folders, sub-genre, series) use the same one. */
@Volatile private var lastSubs: WeakReference<DvrSubs>? = null

/**
 * The sub-genres of [entries] (the recordings of the genre [cat]); null until they are ready for the
 * first time. After a refresh the previous result stays until the new one replaces it, so the
 * folders do not flash empty and the focus on TV is not lost. One more level into the genre finds
 * the result ready at once.
 */
@Composable
internal fun rememberDvrSubs(entries: List<DvrEntry>, cat: String, key: Any): DvrSubs? {
    var res by remember(cat) {
        // the same list with older corpus / IMDb data is still better than nothing for a moment
        mutableStateOf(lastSubs?.get()?.takeIf { it.cat == cat && it.source == entries })
    }
    LaunchedEffect(entries, cat, key) {
        val have = lastSubs?.get()?.takeIf { it.cat == cat && it.source == entries && it.key == key }
        if (have != null) { res = have; return@LaunchedEffect }
        val made = withContext(Dispatchers.Default) {
            val consensus = DvrClassifier.consensusSubgenres(entries, cat)
            ensureActive()
            val bySub = LinkedHashMap<String, MutableList<DvrEntry>>()
            for ((i, e) in entries.withIndex()) {
                if (i and 0xFF == 0) ensureActive()
                bySub.getOrPut(DvrClassifier.subgenreOf(e, cat, consensus)) { ArrayList() }.add(e)
            }
            val series = if (!DvrClassifier.isSeriesLike(cat)) emptyMap() else
                bySub.mapValues { (_, l) -> l.groupBy { DvrClassifier.seriesCanonicalTitle(it.title) } }
            DvrSubs(entries, cat, key, bySub, series)
        }
        lastSubs = WeakReference(made)
        res = made
    }
    return res
}
