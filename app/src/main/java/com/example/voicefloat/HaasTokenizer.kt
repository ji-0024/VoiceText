package com.example.voicefloat

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Exact SentencePiece + NeMo detokenizer matching `Haas-ASR/ondevice/common/runtime.py`.
 */
class HaasTokenizer(
    private val pieces: List<String>,
    private val punctuation: Set<Char>,
    private val controlPieces: Set<String>
) {

    fun decode(ids: List<Int>): String {
        if (ids.isEmpty()) return ""
        val sb = StringBuilder(ids.size * 2)
        val byteRun = ByteArrayOutputStream()

        fun flushBytes() {
            if (byteRun.size() > 0) {
                sb.append(decodeUtf8SentencePiece(byteRun.toByteArray()))
                byteRun.reset()
            }
        }

        for (id in ids) {
            if (id < 0 || id >= pieces.size) continue
            val piece = pieces[id]
            val byteVal = parseBytePiece(piece)
            if (byteVal >= 0) {
                byteRun.write(byteVal)
                continue
            }
            flushBytes()
            when {
                piece == UNKNOWN_PIECE -> sb.append(UNKNOWN_TEXT)
                piece in controlPieces -> Unit
                else -> sb.append(piece.replace(WORD_START, ' '))
            }
        }
        flushBytes()

        val raw = sb.toString()
        if (raw.isEmpty()) return ""
        val cleaned = StringBuilder(raw.length)
        for (i in raw.indices) {
            val c = raw[i]
            if (c.isWhitespace() && i + 1 < raw.length && raw[i + 1] in punctuation) {
                continue
            }
            cleaned.append(c)
        }
        return cleaned.toString().trim()
    }

    companion object {
        private const val WORD_START = '\u2581' // ▁
        private const val UNKNOWN_PIECE = "<unk>"
        private const val UNKNOWN_TEXT = " ⁇ "
        private val DEFAULT_CONTROL_PIECES = setOf("<s>", "</s>", "<pad>")

        fun fromDirectory(directory: File, punctuationList: List<String>): HaasTokenizer {
            val vocabFile = File(directory, "vocab.json")
            val vocabArr = JSONArray(vocabFile.readText(Charsets.UTF_8))
            val pieces = ArrayList<String>(vocabArr.length())
            for (i in 0 until vocabArr.length()) {
                pieces.add(vocabArr.getString(i))
            }
            val punctuation = punctuationList
                .filter { it.length == 1 }
                .map { it[0] }
                .toSet()
            val control = readControlPieces(directory)
            return HaasTokenizer(pieces, punctuation, control)
        }

        private fun readControlPieces(directory: File): Set<String> {
            val tokFile = File(directory, "tokenizer.json")
            if (!tokFile.isFile) return DEFAULT_CONTROL_PIECES
            return try {
                val root = JSONObject(tokFile.readText(Charsets.UTF_8))
                val arr = root.optJSONArray("pieces") ?: return DEFAULT_CONTROL_PIECES
                val controls = HashSet<String>()
                for (i in 0 until arr.length()) {
                    val entry = arr.optJSONArray(i) ?: continue
                    if (entry.length() >= 3 && entry.optString(2) == "control") {
                        controls.add(entry.optString(0))
                    }
                }
                controls
            } catch (_: Throwable) {
                DEFAULT_CONTROL_PIECES
            }
        }

        internal fun parseBytePiece(piece: String): Int {
            // Exact match for "<0xNN>"
            if (piece.length != 6) return -1
            if (piece[0] != '<' || piece[1] != '0' || piece[2] != 'x' || piece[5] != '>') return -1
            val hi = hexDigit(piece[3])
            val lo = hexDigit(piece[4])
            if (hi < 0 || lo < 0) return -1
            return (hi shl 4) or lo
        }

        private fun hexDigit(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        /**
         * UTF-8 decoding with one U+FFFD per byte that does not start a valid UTF-8 sequence,
         * matching SentencePiece and `runtime.py:decode_utf8`.
         */
        internal fun decodeUtf8SentencePiece(data: ByteArray): String {
            if (data.isEmpty()) return ""
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val sb = StringBuilder(data.size)
            var i = 0
            while (i < data.size) {
                val lead = data[i].toInt() and 0xFF
                val size = when {
                    lead < 0x80 -> 1
                    lead < 0xE0 -> 2
                    lead < 0xF0 -> 3
                    else -> 4
                }
                if (i + size <= data.size) {
                    try {
                        decoder.reset()
                        val chars = decoder.decode(ByteBuffer.wrap(data, i, size))
                        sb.append(chars)
                        i += size
                        continue
                    } catch (_: CharacterCodingException) {
                        // Fall through to emit replacement char for this single byte
                    }
                }
                sb.append('\uFFFD')
                i += 1
            }
            return sb.toString()
        }
    }
}
