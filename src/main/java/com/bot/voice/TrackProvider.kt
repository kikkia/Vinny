package com.bot.voice

import com.bot.models.enums.RepeatMode
import java.util.LinkedList
import java.util.concurrent.ConcurrentLinkedQueue

class TrackProvider {

    private var queue: LinkedList<BaseAudioTrack> = LinkedList()
    private var nowPlaying: BaseAudioTrack? = null
    private var repeatMode = RepeatMode.REPEAT_NONE

    @Synchronized
    fun addTrack(track: BaseAudioTrack) {
        if (nowPlaying == null) {
            nowPlaying = track
        } else {
            queue.add(track)
        }
    }

    @Synchronized
    fun nextTrack(skipping: Boolean) : BaseAudioTrack? {
        if (repeatMode == RepeatMode.REPEAT_ONE && !skipping) {
            return nowPlaying
        } else if (repeatMode == RepeatMode.REPEAT_ALL) {
            nowPlaying?.let { queue.add(it) }
        }

        nowPlaying = null
        if (queue.isEmpty()) {
            return null
        }
        nowPlaying = queue.poll()
        return nowPlaying
    }

    @Synchronized
    fun updateNowPlaying(np: BaseAudioTrack) {
        nowPlaying = np
    }

    @Synchronized
    fun clearAll() {
        queue.clear()
        nowPlaying = null
    }

    @Synchronized
    fun clearQueue() {
        queue.clear()
    }

    @Synchronized
    fun shuffleQueue() {
        queue = LinkedList(queue.shuffled())
    }

    @Synchronized
    fun getNowPlaying() : BaseAudioTrack? {
        return nowPlaying
    }

    @Synchronized
    fun getQueued() : List<BaseAudioTrack> {
        return queue.toList()
    }

    @Synchronized
    fun setTracks(tracks: List<BaseAudioTrack>) {
        queue = LinkedList(tracks)
    }

    @Synchronized
    fun setRepeatMode(mode: RepeatMode) {
        repeatMode = mode
    }

    @Synchronized
    fun getRepeateMode() : RepeatMode {
        return repeatMode
    }

    @Synchronized
    fun moveTrack(trackIndex: Int, newPos: Int) {
        if (trackIndex < 0 || newPos < 0 || trackIndex >= queue.size) {
            throw IllegalArgumentException("Invalid fromIndex: $trackIndex, $newPos")
        }

        val itemToMove = queue.removeAt(trackIndex)

        val newIndex = if (newPos > queue.size) queue.size else newPos

        queue.add(newIndex, itemToMove)
    }
}