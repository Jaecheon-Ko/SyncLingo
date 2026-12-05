package com.synclingo.app.data

import org.json.JSONObject
import java.io.File

data class Word(val text: String, val startMs: Long)

data class Cue(val startMs: Long, val endMs: Long, val text: String, val words: List<Word>)

data class Sentence(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val words: List<Word>,
    val translation: String? = null,
)

/** Parsed subtitle track. wordLevel = true when the file carries per-word timings (YouTube auto captions). */
data class Track(val cues: List<Cue>, val wordLevel: Boolean)

object Subtitles {

    private val TIME_TAG = Regex("""<(\d{1,2}:)?\d{2}:\d{2}[.,]\d{3}>""")
    private val ANY_TAG = Regex("""<[^>]+>""")
    private val SPACES = Regex("""\s+""")
    private val SENTENCE_END = Regex("""[.?!…]["'”’)\]]*$""")

    fun parse(file: File): Track? = try {
        val text = file.readText(Charsets.UTF_8).removePrefix("﻿")
        when {
            file.name.endsWith(".json3") || text.trimStart().startsWith("{") -> parseJson3(text)
            text.trimStart().startsWith("WEBVTT") || file.name.endsWith(".vtt") -> parseVtt(text)
            else -> parseSrt(text)
        }
    } catch (e: Exception) {
        null
    }

    // ---------------- json3 (YouTube timed text) ----------------
    private fun parseJson3(text: String): Track {
        val events = JSONObject(text).optJSONArray("events") ?: return Track(emptyList(), false)
        val cues = ArrayList<Cue>()
        var multiSegEvents = 0
        var segEvents = 0
        for (i in 0 until events.length()) {
            val ev = events.getJSONObject(i)
            val segs = ev.optJSONArray("segs") ?: continue
            val start = ev.optLong("tStartMs", 0)
            val dur = ev.optLong("dDurationMs", 0)
            val words = ArrayList<Word>()
            val sb = StringBuilder()
            var withOffset = 0
            for (j in 0 until segs.length()) {
                val seg = segs.getJSONObject(j)
                val t = seg.optString("utf8", "")
                sb.append(t)
                if (seg.has("tOffsetMs")) withOffset++
                val clean = t.replace('\n', ' ').trim()
                if (clean.isNotEmpty()) {
                    for (piece in clean.split(SPACES)) {
                        if (piece.isNotEmpty()) words.add(Word(piece, start + seg.optLong("tOffsetMs", 0)))
                    }
                }
            }
            val full = sb.toString().replace('\n', ' ').replace(SPACES, " ").trim()
            if (full.isEmpty()) continue
            segEvents++
            if (withOffset > 0) multiSegEvents++
            cues.add(Cue(start, start + dur, full, words))
        }
        val wordLevel = segEvents > 0 && multiSegEvents * 2 >= segEvents
        return Track(cues, wordLevel)
    }

    // ---------------- WebVTT ----------------
    private fun parseVttTime(s: String): Long {
        val p = s.trim().replace(',', '.').split(":")
        val (h, m, sec) = when (p.size) {
            3 -> Triple(p[0].toLong(), p[1].toLong(), p[2])
            2 -> Triple(0L, p[0].toLong(), p[1])
            else -> return 0
        }
        val sp = sec.split(".")
        val ms = sp.getOrNull(1)?.padEnd(3, '0')?.take(3)?.toLong() ?: 0
        return ((h * 60 + m) * 60 + sp[0].toLong()) * 1000 + ms
    }

    private fun parseVtt(text: String): Track {
        val blocks = text.replace("\r", "").split(Regex("\n{2,}"))
        val hasWordTags = TIME_TAG.containsMatchIn(text)
        val cues = ArrayList<Cue>()
        for (b in blocks) {
            val lines = b.split("\n")
            val ti = lines.indexOfFirst { it.contains("-->") }
            if (ti < 0) continue
            val parts = lines[ti].split("-->")
            val start = parseVttTime(parts[0])
            val end = parseVttTime(parts[1].trim().split(" ")[0])
            val body = lines.drop(ti + 1).filter { it.isNotBlank() }
            if (body.isEmpty()) continue
            if (hasWordTags) {
                // YouTube auto-caption VTT: only lines carrying timing tags hold new words
                val words = ArrayList<Word>()
                for (line in body) {
                    if (!TIME_TAG.containsMatchIn(line)) continue
                    var cursor = start
                    var last = 0
                    val segments = ArrayList<Pair<Long, String>>()
                    for (m in TIME_TAG.findAll(line)) {
                        segments.add(cursor to line.substring(last, m.range.first))
                        cursor = parseVttTime(m.value.trim('<', '>'))
                        last = m.range.last + 1
                    }
                    segments.add(cursor to line.substring(last))
                    for ((t, raw) in segments) {
                        val clean = raw.replace(ANY_TAG, "").trim()
                        if (clean.isEmpty()) continue
                        for (piece in clean.split(SPACES)) if (piece.isNotEmpty()) words.add(Word(piece, t))
                    }
                }
                if (words.isNotEmpty()) cues.add(Cue(start, end, words.joinToString(" ") { it.text }, words))
            } else {
                val t = body.joinToString(" ").replace(ANY_TAG, "").replace(SPACES, " ").trim()
                    .let { decodeEntities(it) }
                if (t.isEmpty()) continue
                if (cues.isNotEmpty() && cues.last().text == t) continue
                cues.add(Cue(start, end, t, emptyList()))
            }
        }
        return Track(cues, hasWordTags)
    }

    // ---------------- SRT ----------------
    // Tolerant parser: works even when line breaks were lost (e.g. text copied out of a chatbot app),
    // by locating "[n] hh:mm:ss,mmm --> hh:mm:ss,mmm" anywhere in the text.
    private val SRT_TIMING = Regex(
        """(?<![\d:,.])(?:\d+\s+)?(\d{1,2}:\d{2}:\d{2}[,.]\d{1,3})\s*-->\s*(\d{1,2}:\d{2}:\d{2}[,.]\d{1,3})"""
    )

    private fun parseSrt(text: String): Track {
        val src = text.replace("\r", "")
        val matches = SRT_TIMING.findAll(src).toList()
        val cues = ArrayList<Cue>()
        for ((i, m) in matches.withIndex()) {
            val start = parseVttTime(m.groupValues[1])
            val end = parseVttTime(m.groupValues[2])
            val bodyEnd = if (i + 1 < matches.size) matches[i + 1].range.first else src.length
            val t = src.substring(m.range.last + 1, bodyEnd)
                .replace(ANY_TAG, "").replace(SPACES, " ").trim()
                .let { decodeEntities(it) }
            if (t.isNotEmpty()) cues.add(Cue(start, end, t, emptyList()))
        }
        return Track(cues, false)
    }

    private fun decodeEntities(s: String) = s
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ")

    // ---------------- sentence building ----------------
    // Sentences end at . ? ! whenever the text has punctuation. YouTube auto captions often have none;
    // then we split at speech pauses (and the user can restore punctuation with an AI, see applyPunctuation).

    private val ABBREVIATIONS = setOf("mr.", "mrs.", "ms.", "dr.", "prof.", "st.", "vs.", "e.g.", "i.e.", "jr.", "sr.", "u.s.", "u.k.", "no.")

    fun endsSentence(token: String): Boolean =
        SENTENCE_END.containsMatchIn(token) && token.lowercase().trimEnd('"', '\'', '”', '’', ')') !in ABBREVIATIONS

    /** True when most sentences end with real sentence punctuation. */
    fun isPunctuated(sentences: List<Sentence>): Boolean =
        sentences.isNotEmpty() && sentences.count { endsSentence(it.text) } * 10 >= sentences.size * 6

    fun buildSentences(track: Track, punctuated: String? = null): List<Sentence> {
        var words: List<Word> =
            if (track.wordLevel) track.cues.flatMap { it.words }.sortedBy { it.startMs }
            else interpolate(track.cues)
        if (punctuated != null) words = applyPunctuation(words, punctuated).first
        val ends = words.count { endsSentence(it.text) }
        val hasPunct = words.isNotEmpty() && ends * 60 >= words.size
        val raw = when {
            hasPunct -> splitByPunctuation(words)
            track.wordLevel -> mergeFragments(splitByPauses(words))
            else -> track.cues.map { c -> Sentence(0, c.startMs, c.endMs, c.text, interpolate(listOf(c))) }
        }
        return raw.mapIndexed { i, s -> s.copy(index = i) }
    }

    private fun sentenceOf(cur: List<Word>, nextStart: Long?): Sentence {
        val lastStart = cur.last().startMs
        val end = if (nextStart != null && nextStart - lastStart < 3000) nextStart else lastStart + 900
        return Sentence(0, cur.first().startMs, end, cur.joinToString(" ") { it.text }, cur.toList())
    }

    private fun splitByPunctuation(words: List<Word>): List<Sentence> {
        val out = ArrayList<Sentence>()
        var cur = ArrayList<Word>()
        for (i in words.indices) {
            val w = words[i]
            cur.add(w)
            val next = words.getOrNull(i + 1)
            val gap = if (next != null) next.startMs - w.startMs else Long.MAX_VALUE
            val safety =
                (cur.size >= 30 && gap >= 1000) ||                                  // long run without punctuation
                (cur.size >= 45 && (w.text.endsWith(",") || w.text.endsWith(";") || w.text.endsWith(":"))) ||
                cur.size >= 70 ||
                (gap > 4000 && cur.size >= 3)
            if (endsSentence(w.text) || safety || next == null) {
                out.add(sentenceOf(cur, next?.startMs))
                cur = ArrayList()
            }
        }
        return out
    }

    private fun splitByPauses(words: List<Word>): List<Sentence> {
        val out = ArrayList<Sentence>()
        var cur = ArrayList<Word>()
        for (i in words.indices) {
            val w = words[i]
            cur.add(w)
            val next = words.getOrNull(i + 1)
            val gap = if (next != null) next.startMs - w.startMs else Long.MAX_VALUE
            if (next == null || (gap >= 1200 && cur.size >= 4) || (gap >= 800 && cur.size >= 8)) {
                out.add(sentenceOf(cur, next?.startMs))
                cur = ArrayList()
            } else if (cur.size >= 25) {
                // too long: split at the biggest pause, keeping both parts reasonably sized
                var best = 9
                var bestGap = -1L
                for (k in 9..cur.size - 4) {
                    val g = cur[k + 1].startMs - cur[k].startMs
                    if (g > bestGap) { bestGap = g; best = k }
                }
                val head = cur.subList(0, best + 1).toList()
                val tail = cur.subList(best + 1, cur.size).toList()
                out.add(sentenceOf(head, tail.first().startMs))
                cur = ArrayList(tail)
            }
        }
        return out
    }

    /** Glue 1–3 word fragments onto a neighbour so a sentence never ends with a dangling word or two. */
    private fun mergeFragments(input: List<Sentence>): List<Sentence> {
        val out = ArrayList<Sentence>()
        for (s in input) {
            val prev = out.lastOrNull()
            if (prev != null && (s.words.size < 4 || prev.words.size < 4) && prev.words.size + s.words.size <= 32) {
                val w = prev.words + s.words
                out[out.size - 1] = Sentence(0, prev.startMs, s.endMs, w.joinToString(" ") { it.text }, w)
            } else out.add(s)
        }
        return out
    }

    private fun norm(t: String) = t.lowercase().filter { it.isLetterOrDigit() }

    /**
     * Copies punctuation/capitalisation from an AI-punctuated transcript onto timed words.
     * Returns the new words and the fraction of words that were matched.
     */
    fun applyPunctuation(words: List<Word>, text: String): Pair<List<Word>, Float> {
        val tokens = ArrayList<String>()
        for (t in text.split(SPACES)) {
            if (t.isEmpty()) continue
            if (norm(t).isEmpty()) { if (tokens.isNotEmpty()) tokens[tokens.size - 1] += t } else tokens.add(t)
        }
        val a = tokens.map { norm(it) }
        val out = words.toMutableList()
        var i = 0
        var j = 0
        var matched = 0
        fun tail(t: String) = t.takeLastWhile { !it.isLetterOrDigit() }
        while (i < words.size && j < tokens.size) {
            val w = norm(words[i].text)
            if (w.isEmpty()) { i++; continue }
            if (w == a[j]) {
                out[i] = words[i].copy(text = tokens[j]); matched++; i++; j++; continue
            }
            // look ahead for a resync point (AI added/removed a few words)
            var k = 1
            var done = false
            while (k <= 6 && !done) {
                if (j + k < a.size && a[j + k] == w) { j += k; done = true }
                else if (i + k < words.size && norm(words[i + k].text) == a[j]) { i += k; done = true }
                k++
            }
            if (!done) {
                // substitution: keep the spoken word, borrow the punctuation
                val p = tail(tokens[j])
                out[i] = words[i].copy(text = words[i].text.trimEnd { !it.isLetterOrDigit() } + p)
                i++; j++
            }
        }
        val total = words.count { norm(it.text).isNotEmpty() }.coerceAtLeast(1)
        return out to matched.toFloat() / total
    }

    /** Approximate per-word timing inside cues by character length. */
    private fun interpolate(cues: List<Cue>): List<Word> {
        val out = ArrayList<Word>()
        for (c in cues) {
            if (c.words.isNotEmpty()) { out.addAll(c.words); continue }
            val pieces = c.text.split(SPACES).filter { it.isNotEmpty() }
            val total = pieces.sumOf { it.length + 1 }.coerceAtLeast(1)
            val dur = (c.endMs - c.startMs).coerceAtLeast(1)
            var acc = 0
            for (p in pieces) {
                out.add(Word(p, c.startMs + dur * acc / total))
                acc += p.length + 1
            }
        }
        return out
    }

    /** Attach translated text (cue-level) to sentences by start time. */
    fun attachTranslation(sentences: List<Sentence>, translation: Track?): List<Sentence> {
        if (translation == null || sentences.isEmpty()) return sentences
        val buckets = Array(sentences.size) { StringBuilder() }
        val seen = HashSet<String>()
        for (c in translation.cues) {
            val t = c.text.trim()
            if (t.isEmpty()) continue
            val key = "${c.startMs}|$t"
            if (!seen.add(key)) continue
            val idx = indexAt(sentences, c.startMs + 200).coerceAtLeast(0)
            if (buckets[idx].isNotEmpty()) buckets[idx].append(' ')
            buckets[idx].append(t)
        }
        return sentences.mapIndexed { i, s ->
            val t = buckets[i].toString().trim()
            if (t.isEmpty()) s else s.copy(translation = t)
        }
    }

    /** Index of the last sentence whose start <= t, or -1. */
    fun indexAt(sentences: List<Sentence>, t: Long): Int {
        var lo = 0
        var hi = sentences.size - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (sentences[mid].startMs <= t) { ans = mid; lo = mid + 1 } else hi = mid - 1
        }
        return ans
    }
}
