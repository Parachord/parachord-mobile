package com.parachord.shared.resolver

import com.parachord.shared.platform.nfkd

/**
 * One album title, folded for comparison — desktop's
 * `sync-providers/album-title.js` (`normalizeAlbumTitle`).
 *
 * It lives beside the track matcher because [selectBestMatch] ranks a candidate
 * by its album, and the album page's own rules
 * ([com.parachord.shared.metadata.AlbumCatalog]) re-export it, exactly as
 * desktop's `src/renderer/lib/album-catalog.js` re-exports it. The rule:
 * NFKD-fold and lower-case; drop a **bracketed** edition suffix a service
 * appends and the user's request usually lacks ("(Deluxe)", "[Expanded]",
 * "(Remastered)"), and a trailing "- Single" / "- EP" / "- LP"; spell "&" as
 * "and"; drop punctuation and spaces. A dash-form edition label is **not**
 * dropped ("Help! - Remastered" folds to "helpremastered"): only the bracketed
 * ones and those three format words are.
 *
 * A title with no letters or digits at all ("÷", "+", "×") folds to nothing and
 * is then compared as written, so it can match itself (the album page could not
 * open Ed Sheeran's "÷ (Deluxe)" while main opened it, #843).
 *
 * **Byte-aligned with desktop**, so keep the ORDER of the steps: desktop folds
 * marks before lower-casing here (its `normalizeStr` lower-cases first, which is
 * why [normalizeStr] does too — a different function, a different order).
 */
private val MARKS = Regex("\\p{M}")
private val NOT_LETTER_OR_NUMBER = Regex("[^$LETTER_OR_NUMBER_CLASS]")

/** Edition words services add to a title, which MusicBrainz's and the request usually lack. */
private val EDITION = Regex(
    "\\s*[(\\[]\\s*(?:[^)\\]]*\\b(?:deluxe|expanded|remaster(?:ed)?|anniversary|edition|version|explicit|clean|bonus|reissue|mono|stereo)\\b[^)\\]]*)[)\\]]\\s*",
    RegexOption.IGNORE_CASE,
)
private val FORMAT_SUFFIX = Regex("\\s+-\\s+(?:single|ep|lp)\\s*$", RegexOption.IGNORE_CASE)
private val WHITESPACE = Regex("\\s+")

fun normalizeAlbumTitle(title: String?): String {
    val s = stripMarks(title).replace(EDITION, " ").replace(FORMAT_SUFFIX, "")
    return s.replace("&", "and").replace(NOT_LETTER_OR_NUMBER, "")
        .ifEmpty { s.trim().replace(WHITESPACE, " ") }
}

private fun stripMarks(s: String?): String = nfkd(s.orEmpty()).replace(MARKS, "").lowercase()
