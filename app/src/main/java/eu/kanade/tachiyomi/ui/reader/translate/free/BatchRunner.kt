package eu.kanade.tachiyomi.ui.reader.translate.free

import eu.kanade.tachiyomi.ui.reader.translate.flow.BatchCodec
import eu.kanade.tachiyomi.ui.reader.translate.flow.EngineLimits
import eu.kanade.tachiyomi.ui.reader.translate.flow.TextSplitter

/**
 * Sends a group of texts to one engine in the way that engine accepts them and returns the translations in
 * the same order. Blank texts are returned untouched and never sent.
 */
object BatchRunner {
    private const val MARKER_OVERHEAD = 8

    suspend fun run(engine: FreeEngine, texts: List<String>, source: String, target: String): List<String> {
        val work = texts.indices.filter { texts[it].isNotBlank() }
        if (work.isEmpty()) return texts

        class Piece(val owner: Int, val text: String)
        val pieces = work.flatMap { i ->
            TextSplitter.split(BatchCodec.oneLine(texts[i]), engine.limits.maxItemChars).map { Piece(i, it) }
        }
        val translated = translatePieces(engine, pieces.map { it.text }, source, target)
        val parts = LinkedHashMap<Int, MutableList<String>>()
        pieces.forEachIndexed { k, piece -> parts.getOrPut(piece.owner) { ArrayList() }.add(translated[k]) }

        val out = texts.toMutableList()
        for ((owner, list) in parts) out[owner] = list.joinToString(" ")
        return out
    }

    private suspend fun translatePieces(
        engine: FreeEngine,
        texts: List<String>,
        source: String,
        target: String,
    ): List<String> = when (engine.transport) {
        Transport.NATIVE_LIST -> chunks(texts, engine.limits).flatMap { chunk ->
            val reply = engine.translateList(chunk, source, target)
            if (reply.size != chunk.size) {
                throw EngineException("${engine.displayName} returned ${reply.size} results for ${chunk.size} texts")
            }
            reply
        }
        Transport.JOINED -> chunks(texts, engine.limits).flatMap { chunk -> joined(engine, chunk, source, target) }
        Transport.PER_ITEM -> texts.map { engine.translateOne(it, source, target) }
    }

    private suspend fun joined(engine: FreeEngine, chunk: List<String>, source: String, target: String): List<String> {
        if (chunk.size == 1) return listOf(engine.translateOne(chunk[0], source, target))
        val reply = engine.translateOne(BatchCodec.encode(chunk), source, target)
        // A reply that lost or reordered a marker cannot be trusted: translate the texts one by one.
        return BatchCodec.decode(reply, chunk.size) ?: chunk.map { engine.translateOne(it, source, target) }
    }

    /** Splits into requests no larger than the engine takes; never reorders. */
    fun chunks(texts: List<String>, limits: EngineLimits): List<List<String>> {
        val out = ArrayList<List<String>>()
        var current = ArrayList<String>()
        var chars = 0
        for (text in texts) {
            val cost = text.length + MARKER_OVERHEAD
            if (current.isNotEmpty() && (current.size + 1 > limits.maxItems || chars + cost > limits.maxChars)) {
                out.add(current)
                current = ArrayList()
                chars = 0
            }
            current.add(text)
            chars += cost
        }
        if (current.isNotEmpty()) out.add(current)
        return out
    }
}
