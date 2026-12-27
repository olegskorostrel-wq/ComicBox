package com.comicbox.app

import android.os.Bundle
import com.comicbox.app.translation.*

/** Only neutral, authored samples. Test both successful repairs and cases where
 * the ordinary translation must remain intact. */
internal suspend fun dialogueChecks(result: Bundle) {
    val samples = listOf("窗旁有一盆花","桌旁有一只猫","在这里等我。","在那里等我。","在门口等我。",
        "在学校等我。","在這裡等我。","我在这里等你。","門開著。在這裡等我。")
    LocalTranslator("zh").use { engine ->
        val blocks = samples.mapIndexed { i,text -> TextRegion("$i",RegionKind.DIALOGUE,text) }
        val ru = engine.translate(blocks).blocks
        result.putString("zh",ru.toString())
        check(ru.size == blocks.size)
        check(listOf("цвет","окн").all { it in ru.getValue("0").lowercase() })
        check("кош" in ru.getValue("1").lowercase() && "стол" in ru.getValue("1").lowercase())
        for (i in listOf(2,3,4,5,6,8)) check("подождите меня" in ru.getValue("$i").lowercase())
        check("жду тебя" in ru.getValue("7").lowercase())
        check("дверь" in ru.getValue("8").lowercase())
    }
    for (text in listOf("BOOM!", "BAM!", "ドン！", "砰!", "쾅!")) check(SpeechAreas.sound.matches(text))
    check(refineDialogue("zh","我在这里等你。","Я жду тебя здесь.") { error("Unnecessary retry") } == "Я жду тебя здесь.")
    check(refineDialogue("zh","在家等我","Жду меня дома") { "Пожалуйста, подождите дома" } == "Жду меня дома")
    check(refineDialogue("ja","待って！","Подождите!") { error("Unnecessary retry") } == "Подождите!")
    check(refineDialogue("ja","待って？","Ждать?") { error("Unnecessary retry") } == "Ждать?")
    check(refineDialogue("ja","走って！","Бежать!") { "Работать" } == "Бежать!")
    result.putBoolean("guards",true)
    val page = android.graphics.Bitmap.createBitmap(900,900,android.graphics.Bitmap.Config.ARGB_8888)
    try {
        val canvas = android.graphics.Canvas(page)
        canvas.drawColor(0xff304464.toInt())
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            textSize = 62f
        }
        for ((i,word) in listOf("BOOM!", "BAM!").withIndex()) {
            val y=240f+i*400
            paint.color = android.graphics.Color.WHITE
            canvas.drawOval(125f,y-120,775f,y+120,paint)
            paint.color = android.graphics.Color.BLACK
            canvas.drawText(word,450f,y+20,paint)
        }
        PageLanguages(AUTO).use { engine ->
            val effects = engine.recognize(page)
            result.putString("effects",effects.map { it.kind }.toString())
            check(effects.size==2 && effects.all { it.kind==RegionKind.SFX })
            check(engine.translate(effects).blocks.isEmpty())
        }
    } finally { page.recycle() }
}
