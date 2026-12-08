package com.parachord.shared.playback

import kotlin.random.Random

/**
 * Where a shuffled play with no track picked ([PLAY_ALL_START]) starts in its
 * [trackCount] tracks: anywhere, at random. [QueueManager.setQueue] then
 * shuffles every other track behind it, which is desktop's whole-list shuffle.
 */
fun shufflePlayStartIndex(trackCount: Int, random: Random = Random.Default): Int =
    if (trackCount <= 1) 0 else random.nextInt(trackCount)

/**
 * The start index for a play with no track picked: a Play or Shuffle button
 * or row, an album or playlist card, an artist's top songs, Collection Radio.
 * [QueueManager.setQueue] starts it at a random track when shuffling
 * ([shufflePlayStartIndex]) with every other track shuffled behind it, else at
 * the first. With 0, shuffle always played the list's first track first. A
 * tapped track passes its own index and plays first either way.
 */
const val PLAY_ALL_START: Int = -1
