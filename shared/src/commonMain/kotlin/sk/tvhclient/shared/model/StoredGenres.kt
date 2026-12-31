package sk.tvhclient.shared.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * M936: genres of titles stored on the device by versions before build 68, which looked them up
 * online. The lookup is gone - nothing is requested from anywhere any more; what is already in the
 * file is only read, so that an updated app does not lose the genres it knew.
 */
object StoredGenres {
    private val json = Json { ignoreUnknownKeys = true }

    /** canonical title -> genre; replaced as a whole, read from the classifier's threads. */
    @kotlin.concurrent.Volatile private var genres: Map<String, String> = emptyMap()

    fun genreOf(title: String): String? {
        if (genres.isEmpty()) return null
        val key = DvrClassifier.canonicalForImdb(title)
        return if (key.isEmpty()) null else genres[key]
    }

    fun importJson(text: String) {
        try {
            val m = HashMap<String, String>()
            for ((k, v) in json.parseToJsonElement(text).jsonObject) {
                val sub = ((v as? JsonObject)?.get("sub") as? JsonPrimitive)?.contentOrNull ?: continue
                m[k] = sub
            }
            genres = m
        } catch (e: Exception) {
        }
    }
}
