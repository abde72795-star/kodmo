package eu.kanade.tachiyomi.ui.reader.translate.flow

/**
 * Packs several texts into one string for engines that translate a single text per request, and unpacks the
 * reply. Every text starts with a numbered marker; if the reply does not contain every marker once and in
 * order, [decode] returns null and the caller translates the texts one by one instead.
 */
object BatchCodec {
    private val marker = Regex("""⟦\s*(\d+)\s*⟧""")

    fun encode(texts: List<String>): String = texts.mapIndexed { i, t -> "⟦${i + 1}⟧ ${oneLine(t)}" }.joinToString("\n")

    fun decode(reply: String, expected: Int): List<String>? {
        val found = marker.findAll(reply).toList()
        if (found.size != expected) return null
        val out = ArrayList<String>(expected)
        for ((i, m) in found.withIndex()) {
            if (m.groupValues[1].toIntOrNull() != i + 1) return null
            val end = if (i + 1 < found.size) found[i + 1].range.first else reply.length
            out.add(reply.substring(m.range.last + 1, end).trim())
        }
        return out
    }

    fun oneLine(text: String) = text.replace('\n', ' ').replace(Regex("\\s{2,}"), " ").trim()
}

/** Cuts a text that is too long for one engine request at sentence ends, then at spaces, then anywhere. */
object TextSplitter {
    private val sentenceEnd = Regex("(?<=[.!?。！？…])\\s*")

    fun split(text: String, max: Int): List<String> {
        if (text.length <= max || max <= 0) return listOf(text)
        val pieces = ArrayList<String>()
        var current = StringBuilder()
        fun push() {
            if (current.isNotBlank()) pieces.add(current.toString())
            current = StringBuilder()
        }
        for (sentence in text.split(sentenceEnd).filter { it.isNotEmpty() }) {
            if (sentence.length > max) {
                push()
                pieces.addAll(hardCut(sentence, max))
            } else {
                if (current.length + sentence.length + 1 > max) push()
                if (current.isNotEmpty()) current.append(' ')
                current.append(sentence)
            }
        }
        push()
        return pieces
    }

    private fun hardCut(text: String, max: Int): List<String> {
        val out = ArrayList<String>()
        var rest = text
        while (rest.length > max) {
            val space = rest.lastIndexOf(' ', max)
            val cut = if (space > max / 2) space else max
            out.add(rest.substring(0, cut).trim())
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out
    }
}
