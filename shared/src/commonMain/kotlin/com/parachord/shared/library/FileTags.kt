package com.parachord.shared.library

/**
 * The disc and track numbers of a local file, as the scanners read them (#713).
 * Both platforms use the same rules, so they live here.
 */
data class DiscTrack(val disc: Int?, val track: Int?)

/**
 * Android's MediaStore `TRACK` column holds the disc and the track together:
 * `disc * 1000 + track` (CD 3, track 5 is 3005). A plain track number below
 * 1000 has no disc. Zero means unset, never a real number.
 */
object MediaStoreTrackNumber {
    fun split(raw: Int?): DiscTrack {
        if (raw == null || raw <= 0) return DiscTrack(null, null)
        val disc = raw / 1000
        val track = raw % 1000
        return DiscTrack(disc = disc.takeIf { it > 0 }, track = track.takeIf { it > 0 })
    }
}

/** A tag number from a file: zero or negative is unset (iOS's AVAsset gives 0 for none). */
fun tagNumberOrNull(raw: Int?): Int? = raw?.takeIf { it > 0 }

/** A four-digit year from a tag or release date text ("2019", "2019-05-03"), else null. */
fun tagYearOrNull(raw: String?): Int? {
    val head = raw?.trim()?.take(4) ?: return null
    if (head.length != 4 || !head.all { it in '0'..'9' }) return null
    return head.toInt().takeIf { it > 0 }
}
