package desktop.data

import android.content.Context
import android.content.SharedPreferences
import com.prism.music.data.model.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * "Not for me" songs: kept in `prefs/dislikes.json` under the phone's own key (`dislikes`, string set `ids`),
 * so sync and a phone backup carry them both ways. The phone's rules ([LibraryRepository]):
 * - a disliked song stays out of autoplay, radio, mixes and Smart Downloads;
 * - disliking a liked song unlikes it as well (the repository does that part);
 * - every change bumps [com.prism.music.sync.SyncSignal] so sync sends it to the phone.
 *
 * [reload] reads the file again (sync wrote other devices' dislikes into it); [reloadAll] reloads every store made in
 * this run, as [com.prism.music.data.foryou.Exclusions.reloadAll] does.
 */
class Dislikes(prefs: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

    private val prefs = prefs
    private val lock = Any()
    private val _dislikedIds = MutableStateFlow(read())
    /** Songs to keep out of autoplay, radio, mixes and smart downloads. */
    val dislikedIds: StateFlow<Set<String>> = _dislikedIds.asStateFlow()

    init { synchronized(live) { live[this] = true } }

    private fun read(): Set<String> = runCatching {
        prefs.getStringSet(KEY, emptySet()).orEmpty().filter { it.isNotBlank() }.toSet()
    }.getOrDefault(emptySet())

    /** Reads the file again (sync wrote another device's dislikes into it). */
    fun reload() {
        val next = read()
        synchronized(lock) { _dislikedIds.value = next }
    }

    fun isDisliked(id: String): Boolean = id in _dislikedIds.value

    /** Marks [song] "Not for me" (or puts it back). Leaves the phone's `ids` set as a JSON list in the file. */
    fun setDisliked(song: Song, disliked: Boolean) {
        val id = song.id
        if (id.isBlank()) return
        synchronized(lock) {
            val current = _dislikedIds.value
            val next = if (disliked) current + id else current - id
            if (next == current) return
            _dislikedIds.value = next
            runCatching { prefs.edit().putStringSet(KEY, next).apply() }
        }
        com.prism.music.sync.SyncSignal.changed()
    }

    companion object {
        const val PREFS = "dislikes"
        const val KEY = "ids"

        /** Every [Dislikes] made in this run. */
        private val live = java.util.WeakHashMap<Dislikes, Boolean>()

        /** Each one reads its file again (sync wrote other devices' dislikes into it). */
        fun reloadAll() {
            synchronized(live) { live.keys.toList() }.forEach { it.reload() }
        }
    }
}
