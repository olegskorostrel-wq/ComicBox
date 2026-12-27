package com.comicbox.app.translation

import com.google.mlkit.common.MlKitException

private val beside = Regex("""[\u3400-\u9fff]{1,5}旁有[\u3400-\u9fff]{1,12}[。！!]?""")
private val location = Regex("""(?i)(?:^|\s)(?:рядом с|возле|около|у|подле)\s""")
private val waitRequest = Regex("""(^|[。！？!?]\s*)(在[\u3400-\u9fff]{1,6}等我)(?=[。！!]|$)""")
private val erroneousPerson = Regex("""(?i)(?:^|[.!?]\s*)жду меня(?:[.!?\s]|$)""")
private val requestInRussian = Regex("""(?i)(?:^|\s)(?:подождите|подожди|ждите|жди) меня(?:[.!?\s]|$)""")
private val teForm = Regex("""[\u3041-\u3096\u3400-\u9fff]{1,8}[てで][！!。]""")
private val infinitive = Regex("""(?i)[а-яё]+ть[.!]?""")
private val imperative = Regex("""(?i)[а-яё]+(?:йте|ите|ьте|й|и|ь)""")

/** One optional, on-device retry for specific grammatical failures. No changes
 * to OCR, the original transcript or the number/order of translated blocks. */
internal suspend fun refineDialogue(
    language: String, source: String, first: String, translate: suspend (String) -> String
): String {
    val text = source.trim()
    return try {
        when {
            language == "zh" && beside.matches(text) && !text.startsWith("在") &&
                !location.containsMatchIn(first) -> {
                // In short location captions the preposition 在 can be implicit.
                translate("在$text").takeIf { location.containsMatchIn(it) } ?: first
            }
            language == "zh" && erroneousPerson.containsMatchIn(first) && waitRequest.containsMatchIn(text) -> {
                // Mark the imperative explicitly only if the model changed the speaker.
                val alternative = translate(waitRequest.replace(text) { it.groupValues[1]+"请"+it.groupValues[2] })
                if (!erroneousPerson.containsMatchIn(alternative) && requestInRussian.containsMatchIn(alternative) &&
                    alternative.count { it in ".!?" } == first.count { it in ".!?" }) alternative else first
            }
            language == "ja" && teForm.matches(text) && infinitive.matches(first) -> {
                val word = translate(text.dropLast(1))
                if (imperative.matches(word) && !infinitive.matches(word))
                    word + (if (text.last() == '。') "." else "!") else first
            }
            else -> first
        }
    } catch (_: MlKitException) {
        first
    }
}
