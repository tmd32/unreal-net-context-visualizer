package com.uncv.engine.analysis

import com.uncv.engine.model.Region

/** A run of consecutive lines (0-based, inclusive) owned by one region. */
data class LineSegment(val startLine: Int, val endLine: Int, val region: Region)

object RegionLayout {
    /**
     * Flattens nested regions into non-overlapping line segments: on every line the innermost (smallest) region wins.
     * Hidden regions must still be passed in and filtered afterwards — an innermost "Unknown" lambda region masks the
     * enclosing Server region so that the lambda is never painted with a context it does not have.
     */
    fun flatten(regions: List<Region>, lines: LineIndex): List<LineSegment> {
        if (regions.isEmpty()) return emptyList()
        val owner = IntArray(lines.lineCount) { -1 }
        val span = IntArray(lines.lineCount) { Int.MAX_VALUE }
        // Larger regions first so smaller ones overwrite; on equal size the later-starting region wins.
        val order = regions.indices.sortedWith(compareByDescending<Int> { regions[it].endOffset - regions[it].startOffset }.thenBy { regions[it].startOffset })
        for (i in order) {
            val r = regions[i]
            val a = lines.lineOf(r.startOffset)
            val b = lines.lineOf(maxOf(r.startOffset, r.endOffset - 1))
            val size = r.endOffset - r.startOffset
            for (l in a..b) {
                if (size <= span[l]) { owner[l] = i; span[l] = size }
            }
        }
        val out = ArrayList<LineSegment>()
        var l = 0
        while (l < owner.size) {
            val o = owner[l]
            if (o < 0) { l++; continue }
            var e = l
            while (e + 1 < owner.size && owner[e + 1] == o) e++
            out += LineSegment(l, e, regions[o])
            l = e + 1
        }
        return out
    }
}
