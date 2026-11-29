package com.parachord.shared.sync

/**
 * What an add-only playlist (Apple Music's library playlists) needs appended to
 * hold a list. Apple refuses a replace of a library playlist, so a push can only
 * append; appending the whole list again duplicated every track on every push
 * (#802: a ListenBrainz-sourced playlist's Apple Music copy reached 1,182 entries
 * of 341 songs).
 */
object AppendOnlyPush {

    /**
     * What a push to an add-only playlist does: [toAppend] when it can only
     * append, [replaceIds] when a replace runs (the intended list, with each
     * song Apple already lists under another id kept under Apple's id, so a
     * replace doesn't swap it back and forth).
     */
    data class Plan(val toAppend: List<String>, val replaceIds: List<String>)

    /**
     * [plan] for [intended] against what the playlist holds ([present]), in
     * order, counting repeats. An intended id the playlist lacks still counts as
     * present when a remote track has its name ([PushedTrack.nameKey]): Apple can
     * list a posted song under another release's id, and comparing ids alone
     * appended that song again on every push (#883, desktop parachord#1706: one
     * song reached 353 entries). A remote track stands in for at most one
     * intended id, and only when its own id isn't on the intended list.
     */
    fun plan(present: List<PushedTrack>, intended: List<PushedTrack>): Plan {
        val left = present.groupingBy { it.id }.eachCount().toMutableMap()
        val wantedIds = intended.mapTo(HashSet()) { it.id }
        // Remote tracks that may stand in for another id, by name, each once.
        val standIns = HashMap<String, ArrayDeque<String>>()
        for (r in present) {
            val key = r.nameKey ?: continue
            if (r.id in wantedIds) continue
            standIns.getOrPut(key) { ArrayDeque() }.addLast(r.id)
        }
        val toAppend = ArrayList<String>()
        val replaceIds = ArrayList<String>(intended.size)
        for (t in intended) {
            val n = left[t.id] ?: 0
            if (n > 0) {
                left[t.id] = n - 1
                replaceIds += t.id
                continue
            }
            val alias = t.nameKey?.let { standIns[it]?.removeFirstOrNull() }
            if (alias != null) {
                replaceIds += alias
            } else {
                toAppend += t.id
                replaceIds += t.id
            }
        }
        return Plan(toAppend, replaceIds)
    }

    /**
     * The tracks of [intended], in order, that [present] doesn't already hold,
     * counting repeats: a track listed twice in [intended] and once in [present]
     * is appended once. Tracks on the remote that [intended] doesn't list stay
     * (an add-only playlist can't remove them).
     */
    fun missingIds(present: List<String>, intended: List<String>): List<String> {
        val left = present.groupingBy { it }.eachCount().toMutableMap()
        return intended.filter { id ->
            val n = left[id] ?: 0
            if (n > 0) {
                left[id] = n - 1
                false
            } else {
                true
            }
        }
    }
}

/** A track a push sends: its id on the service and its [trackNameKey] (null when unknown). */
data class PushedTrack(val id: String, val nameKey: String?)
