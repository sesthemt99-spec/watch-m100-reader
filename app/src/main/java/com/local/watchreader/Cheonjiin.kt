package com.local.watchreader

/**
 * 앱 내 천지인 입력기 (시스템 키보드 없이 검색어 입력).
 * 입력 기록(토큰)을 보관하고, 매번 처음부터 한글로 조합해 문자열을 만든다.
 */
class CheonjiinInput {

    private sealed class Tok {
        class Cons(val key: Int, var count: Int, var at: Long) : Tok()
        class Vow(val stroke: Char) : Tok()   // 'I' = ㅣ, 'D' = ·, 'E' = ㅡ
        object Space : Tok()
    }

    companion object {
        /** 자음 키 그룹 (같은 키 반복 → 다음 글자) */
        val GROUPS = arrayOf("ㄱㅋㄲ", "ㄴㄹ", "ㄷㅌㄸ", "ㅂㅍㅃ", "ㅅㅎㅆ", "ㅈㅊㅉ", "ㅇㅁ")
        const val REPEAT_MS = 900L

        private val VOWELS = mapOf(
            "I" to 'ㅣ', "ID" to 'ㅏ', "IDD" to 'ㅑ', "DI" to 'ㅓ', "DDI" to 'ㅕ',
            "DE" to 'ㅗ', "DDE" to 'ㅛ', "ED" to 'ㅜ', "EDD" to 'ㅠ', "E" to 'ㅡ',
            "EI" to 'ㅢ', "IDI" to 'ㅐ', "IDDI" to 'ㅒ', "DII" to 'ㅔ', "DDII" to 'ㅖ',
            "DEID" to 'ㅘ', "DEIDI" to 'ㅙ', "DEI" to 'ㅚ', "EDDI" to 'ㅝ', "EDDII" to 'ㅞ', "EDI" to 'ㅟ'
        )

        private const val CHO = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
        private const val JUNG = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
        private const val JONG = " ㄱㄲㄳㄴㄵㄶㄷㄹㄺㄻㄼㄽㄾㄿㅀㅁㅂㅄㅅㅆㅇㅈㅊㅋㅌㅍㅎ"
        private val DOUBLE_JONG = mapOf(
            "ㄱㅅ" to 'ㄳ', "ㄴㅈ" to 'ㄵ', "ㄴㅎ" to 'ㄶ', "ㄹㄱ" to 'ㄺ', "ㄹㅁ" to 'ㄻ',
            "ㄹㅂ" to 'ㄼ', "ㄹㅅ" to 'ㄽ', "ㄹㅌ" to 'ㄾ', "ㄹㅍ" to 'ㄿ', "ㄹㅎ" to 'ㅀ', "ㅂㅅ" to 'ㅄ'
        )
        private val SPLIT_JONG = DOUBLE_JONG.entries.associate { (k, v) -> v to k }

        private fun isConsonant(c: Char) = c in 'ㄱ'..'ㅎ'
        private fun isVowel(c: Char) = c in 'ㅏ'..'ㅣ'

        /** 한글 음절을 호환 자모로 분해 (겹받침은 두 자음으로) */
        fun toJamo(s: String): String {
            val sb = StringBuilder()
            for (ch in s) {
                if (ch in '가'..'힣') {
                    val idx = ch - '가'
                    sb.append(CHO[idx / (21 * 28)])
                    sb.append(JUNG[(idx % (21 * 28)) / 28])
                    val jong = idx % 28
                    if (jong != 0) {
                        val j = JONG[jong]
                        sb.append(SPLIT_JONG[j] ?: j.toString())
                    }
                } else {
                    val split = SPLIT_JONG[ch]
                    if (split != null) sb.append(split) else sb.append(ch.lowercaseChar())
                }
            }
            return sb.toString()
        }

        /** 초성 문자열 (한글 이외 문자는 그대로) */
        fun initials(s: String): String {
            val sb = StringBuilder()
            for (ch in s) {
                if (ch in '가'..'힣') sb.append(CHO[(ch - '가') / (21 * 28)]) else sb.append(ch.lowercaseChar())
            }
            return sb.toString()
        }

        /** 검색어 일치: 자모 단위 부분 일치, 검색어가 자음만이면 초성 부분 일치도 허용 */
        fun matches(name: String, query: String): Boolean {
            val q = query.trim()
            if (q.isEmpty()) return true
            if (name.lowercase().contains(q.lowercase())) return true
            if (toJamo(name).contains(toJamo(q))) return true
            val compact = q.replace(" ", "")
            return compact.isNotEmpty() && compact.all { isConsonant(it) } &&
                initials(name).replace(" ", "").contains(compact)
        }

        /** 호환 자모 나열을 한글 음절로 조합 */
        fun compose(jamo: List<Char>): String {
            val out = StringBuilder()
            var cho: Char? = null
            var jung: Char? = null
            var jong: Char? = null

            fun flush() {
                when {
                    cho != null && jung != null -> {
                        val c = CHO.indexOf(cho!!)
                        val v = JUNG.indexOf(jung!!)
                        val t = if (jong == null) 0 else JONG.indexOf(jong!!)
                        if (c >= 0 && v >= 0 && t >= 0) out.append('가' + (c * 21 + v) * 28 + t)
                        else { out.append(cho); out.append(jung); jong?.let { out.append(it) } }
                    }
                    cho != null -> out.append(cho)
                    jung != null -> out.append(jung)
                }
                cho = null; jung = null; jong = null
            }

            for (c in jamo) {
                when {
                    isConsonant(c) -> when {
                        cho != null && jung != null && jong == null && JONG.indexOf(c) > 0 -> jong = c
                        cho != null && jung != null && jong != null && DOUBLE_JONG["$jong$c"] != null ->
                            jong = DOUBLE_JONG["$jong$c"]
                        else -> { flush(); cho = c }
                    }
                    isVowel(c) -> when {
                        cho != null && jung == null && CHO.indexOf(cho!!) >= 0 -> jung = c
                        jong != null -> {
                            val split = SPLIT_JONG[jong!!]
                            val next: Char
                            if (split != null) { jong = split[0]; next = split[1] } else { next = jong!!; jong = null }
                            flush()
                            cho = next; jung = c
                        }
                        else -> { flush(); out.append(c) }
                    }
                    else -> { flush(); out.append(c) }
                }
            }
            flush()
            return out.toString()
        }
    }

    private val toks = ArrayList<Tok>()

    fun pressConsonant(key: Int, now: Long = System.currentTimeMillis()) {
        val last = toks.lastOrNull()
        if (last is Tok.Cons && last.key == key && now - last.at < REPEAT_MS) {
            last.count++
            last.at = now
        } else {
            toks.add(Tok.Cons(key, 0, now))
        }
    }

    fun pressVowel(stroke: Char) { toks.add(Tok.Vow(stroke)) }
    fun space() { toks.add(Tok.Space) }
    fun backspace() { if (toks.isNotEmpty()) toks.removeAt(toks.size - 1) }
    fun clear() { toks.clear() }
    fun isEmpty() = toks.isEmpty()

    fun text(): String {
        val jamo = ArrayList<Char>()
        var i = 0
        while (i < toks.size) {
            when (val t = toks[i]) {
                is Tok.Cons -> { val g = GROUPS[t.key]; jamo.add(g[t.count % g.length]); i++ }
                is Tok.Space -> { jamo.add(' '); i++ }
                is Tok.Vow -> {
                    val sb = StringBuilder()
                    while (i < toks.size && toks[i] is Tok.Vow) { sb.append((toks[i] as Tok.Vow).stroke); i++ }
                    var s = sb.toString()
                    while (s.isNotEmpty()) {
                        var matched = false
                        for (len in minOf(5, s.length) downTo 1) {
                            val v = VOWELS[s.substring(0, len)]
                            if (v != null) { jamo.add(v); s = s.substring(len); matched = true; break }
                        }
                        if (!matched) {
                            // 미완성 아래아(·, ‥)
                            val dots = s.takeWhile { it == 'D' }.length.coerceAtLeast(1)
                            jamo.add(if (dots >= 2) '‥' else '·')
                            s = s.substring(dots.coerceAtMost(s.length))
                        }
                    }
                }
            }
        }
        return compose(jamo)
    }
}
