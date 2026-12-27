package com.comicbox.app.translation

import android.graphics.Bitmap
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import java.io.Closeable

internal const val AUTO = "auto"
internal fun TextRegion.code() = id.substringAfter('|',"")
internal fun PageTranslation.languages() = (blocks.keys + unresolvedRegionIds)
    .map { it.substringAfter('|',"") }.filter { it in sourceLanguages }.distinct()

/** Keep only two active language packs. OCR clients are separate and do not download translators. */
internal class PageLanguages(private val mode: String) : Closeable {
    private val identifier = lazy {
        LanguageIdentification.getClient(LanguageIdentificationOptions.Builder().setConfidenceThreshold(.08f).build())
    }
    private val readers = mutableMapOf<String,LocalTranslator>()
    private val models = LinkedHashMap<String,LocalTranslator>(3,.75f,true)
    private var preferred = "en"

    private fun model(code: String): LocalTranslator {
        models[code]?.let { return it }
        if (models.size == 2) models.remove(models.keys.first())?.close()
        return LocalTranslator(code).also { models[code] = it }
    }

    private suspend fun latin(text: String): String? {
        val letters = text.count(Char::isLetter)
        if (letters < 6 || text.count { it.isLetter() && Character.UnicodeScript.of(it.code) ==
                Character.UnicodeScript.LATIN } < letters*.85) return null
        val ranks = identifier.value.identifyPossibleLanguages(text).resultAsync().sortedByDescending { it.confidence }
        val best = ranks.firstOrNull() ?: return null
        if (best.confidence < (if (letters < 12) .78f else .55f) ||
            best.confidence - (ranks.getOrNull(1)?.confidence ?: 0f) < .20f) return null
        return best.languageTag.takeIf { it in sourceLanguages && it !in listOf("ja","zh","ko","hi") }
    }

    private fun native(region: TextRegion, code: String): Boolean {
        if (region.kind == RegionKind.UNKNOWN) return false
        val text = region.source
        val count = text.count(Char::isLetter)
        if (count < 2) return false
        val kana = text.count { it in '\u3041'..'\u3096' || it in '\u30a1'..'\u30fa' }
        val han = text.count { it in '\u3400'..'\u9fff' }
        return when (code) {
            "ja" -> kana >= 2 && kana+han >= count*.65
            "zh" -> han >= 3 && han >= count*.80 && kana == 0
            "ko" -> text.count { it in '\uac00'..'\ud7af' } >= maxOf(2,count*2/3)
            "hi" -> text.count { it in '\u0900'..'\u097f' } >= maxOf(3,count*2/3)
            else -> false
        }
    }

    suspend fun recognize(page: Bitmap): List<TextRegion> {
        val primary = SpeechAreas.find(page)
        val evidence = mutableMapOf<String,List<LocalTranslator.LineEvidence>>()
        val areas = primary.toMutableList()
        if (primary.size < 2) {
            // A single detected frame can be a decoration. Look for uncovered lines too.
            val scripts = if (mode == AUTO) listOf(preferred,"ja","en","zh","ko").distinct() else listOf(mode)
            for (code in scripts) {
                val lines = readers.getOrPut(code) { LocalTranslator(code) }.locate(page)
                evidence[code] = lines
                val extra = SpeechAreas.fromLines(page,evidence.values.flatten().map { it.box })
                for (area in extra) {
                    if (areas.none { android.graphics.Rect.intersects(it.rect,area.rect) ||
                            android.graphics.Rect.intersects(it.lettering,area.lettering) }) areas.add(area)
                }
                if (areas.size >= 2 && ("en" in evidence && "ja" in evidence)) break
            }
            areas.sortBy { it.rect.top }
        }
        suspend fun read(code: String, indices: List<Int>) =
            readers.getOrPut(code) { LocalTranslator(code) }.recognize(page,indices.map { areas[it] },evidence[code].orEmpty())
        if (mode != AUTO) {
            val manual = read(mode,areas.indices.toList())
            if (manual.any { it.kind == RegionKind.DIALOGUE || it.kind == RegionKind.CAPTION } ||
                manual.isNotEmpty() && manual.all { it.kind == RegionKind.SFX }) return manual
            // A saved language may belong to a different chapter. Keep the preference,
            // but try other scripts on this page before caching an empty result.
            return PageLanguages(AUTO).use { it.recognize(page) }
        }
        val chosen = arrayOfNulls<TextRegion>(areas.size)
        val latinCandidates = mutableMapOf<Int,TextRegion>()
        val hanCandidates = mutableMapOf<Int,TextRegion>()
        val brief = mutableMapOf<Int,MutableMap<String,TextRegion>>()
        fun choose(i: Int,r: TextRegion,code: String) {
            chosen[i] = r.copy(id = r.id+"|"+code)
        }
        // Previous page chooses the order of probes only. Never copy a language onto unseen text.
        for (code in listOf(preferred,"en","ko","ja","zh","hi").distinct()) {
            val indices = areas.indices.filter { chosen[it] == null }
            if (indices.isEmpty()) break
            val results = read(code,indices)
            for ((j,r) in results.withIndex()) {
                val i = indices[j]
                if (r.kind == RegionKind.SFX) { chosen[i] = r; continue }
                if (r.kind == RegionKind.UNKNOWN) continue
                if (code in listOf("ja","zh") && r.source.count(Char::isLetter) in 2..5)
                    brief.getOrPut(i) { mutableMapOf() }[code] = r
                when {
                    code == "en" -> {
                        latinCandidates[i] = r
                        latin(r.source)?.let { choose(i,r,it) }
                    }
                    code == "zh" && native(r,code) -> hanCandidates[i] = r
                    native(r,code) -> choose(i,r,code)
                }
            }
        }
        val japanese = chosen.any { it?.code() == "ja" }
        // Han alone can occur in either language. Require independent language evidence.
        for ((i,r) in hanCandidates) if (chosen[i] == null) {
            val match = identifier.value.identifyPossibleLanguages(r.source).resultAsync().maxByOrNull { it.confidence }
            if (match != null && match.languageTag.startsWith("zh") && match.confidence >= .55f &&
                (!japanese || r.source.count(Char::isLetter) >= 6)) choose(i,r,"zh")
        }
        // Two Han characters alone do not identify a language. Require a second,
        // unambiguous region on this page and matching OCR for the same script.
        val contextCode = chosen.mapNotNull { it?.code() }.filter { it in listOf("ja","zh") }.distinct().singleOrNull()
        if (contextCode != null) for ((i,options) in brief) if (chosen[i] == null) {
            val r = options[contextCode] ?: continue
            if (r.source.filter(Char::isLetter).all { it in '\u3400'..'\u9fff' ||
                    (contextCode == "ja" && it in '\u3040'..'\u30ff') }) choose(i,r,contextCode)
        }
        val latinBlocks = latinCandidates.filterKeys { chosen[it] == null || chosen[it]?.code() !in listOf("ja","zh","hi","ko") }
        val context = latinBlocks.keys.mapNotNull { chosen[it]?.code() }.distinct()
        if (latinBlocks.size >= 2 && context.size <= 1) {
            val combined = latin(latinBlocks.values.joinToString(" ") { it.source })
            if (combined != null && (context.isEmpty() || combined == context.single())) {
                for ((i,r) in latinBlocks) if (chosen[i] == null && r.source.count(Char::isLetter) >= 5) choose(i,r,combined)
            }
        }
        chosen.filterNotNull().map { it.code() }.filter { it in sourceLanguages }.groupingBy { it }
            .eachCount().maxByOrNull { it.value }?.key?.let { preferred = if (it in listOf("ja","ko","hi")) it else "en" }
        return areas.mapIndexed { i,area ->
            chosen[i] ?: TextRegion(Placement(page.width,page.height,area.rect,area.color,
                RegionKind.UNKNOWN,area.lettering).id(),RegionKind.UNKNOWN,"")
        }
    }

    private fun groups(regions: List<TextRegion>) = regions.filter {
        it.kind == RegionKind.CAPTION || it.kind == RegionKind.DIALOGUE
    }.groupBy { it.code().ifEmpty { mode } }

    suspend fun prepare(regions: List<TextRegion>) {
        for (code in groups(regions).keys) model(code).prepare()
    }

    suspend fun translate(regions: List<TextRegion>): PageTranslation {
        val unknown = regions.filter { it.kind == RegionKind.UNKNOWN }.map { it.id }.toMutableSet()
        val out = mutableMapOf<String,String>()
        for ((code,group) in groups(regions)) {
            val value = model(code).translate(group)
            out.putAll(value.blocks)
            unknown.addAll(value.unresolvedRegionIds)
        }
        val ordered = regions.mapNotNull { r -> out[r.id]?.let { r.id to it } }.toMap()
        return PageTranslation.fromStorage(ordered,unknown)
    }

    override fun close() {
        readers.values.forEach { it.close() }
        models.values.forEach { it.close() }
        if (identifier.isInitialized()) identifier.value.close()
    }
}
