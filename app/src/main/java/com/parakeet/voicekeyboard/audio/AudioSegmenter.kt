package com.parakeet.voicekeyboard.audio

/**
 * Splits a long recording into pieces no longer than a model can handle, cutting at the quietest
 * moment near the limit so words are not sliced in half. Pure logic, no Android dependencies.
 */
object AudioSegmenter {

    /** Sample range [start, end). */
    data class Segment(val start: Int, val end: Int) {
        val length: Int get() = end - start
    }

    /**
     * @param maxSeconds longest allowed piece.
     * @param searchSeconds how far back from the limit to look for a pause.
     */
    fun split(
        samples: FloatArray,
        sampleRate: Int,
        maxSeconds: Int,
        searchSeconds: Int = 6,
    ): List<Segment> {
        val total = samples.size
        if (total == 0) return emptyList()
        val maxLen = maxSeconds * sampleRate
        if (maxLen <= 0 || total <= maxLen) return listOf(Segment(0, total))

        val searchLen = minOf(searchSeconds * sampleRate, maxLen / 2)
        val window = sampleRate / 10 // 100 ms
        val step = sampleRate / 50 // 20 ms
        val minTail = sampleRate / 4 // never leave a sliver shorter than 0.25 s

        val segments = ArrayList<Segment>()
        var start = 0
        while (total - start > maxLen) {
            val limit = start + maxLen
            val searchFrom = limit - searchLen
            val searchTo = limit - window
            var bestPos = searchTo
            var bestEnergy = Double.MAX_VALUE
            var pos = searchFrom
            while (pos <= searchTo) {
                var e = 0.0
                var i = pos
                val stop = pos + window
                while (i < stop) {
                    val v = samples[i].toDouble()
                    e += v * v
                    i += 4 // every 4th sample is plenty for an energy estimate
                }
                if (e <= bestEnergy) { // ties go to the later position: fewer, longer pieces
                    bestEnergy = e
                    bestPos = pos
                }
                pos += step
            }
            val cut = bestPos + window / 2
            segments.add(Segment(start, cut))
            start = cut
        }
        if (total - start < minTail && segments.isNotEmpty()) {
            val last = segments.removeAt(segments.size - 1)
            segments.add(Segment(last.start, total))
        } else {
            segments.add(Segment(start, total))
        }
        return segments
    }
}
