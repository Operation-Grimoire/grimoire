package io.grimoire.app.data.txt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WrappedLinesTest {
    private fun blocks(text: String) = text.trimIndent().trim('\n').split(Regex("\n\\s*\n"))
    private fun rejoin(blocks: List<String>) = WrappedLines.rejoin(blocks).also { joined ->
        assertEquals(blocks.size, joined.size)
        blocks.zip(joined).forEach { (before, after) -> assertEquals(before.letters(), after.letters()) }
    }
    private fun String.letters() = filterNot { it.isWhitespace() }
    private fun assertKept(text: String) = blocks(text).let { assertEquals(it, rejoin(it)) }
    /** Ends each line before [column], as text editors do. */
    private fun wrap(text: String, column: Int, indent: String = ""): String {
        val lines = mutableListOf(indent)
        for (word in text.split(' ')) {
            if (lines.last().isBlank()) lines[lines.lastIndex] += word
            else if (lines.last().length + 1 + word.length <= column) lines[lines.lastIndex] += " $word"
            else lines += word
        }
        return lines.joinToString("\n")
    }

    private val first = "It was a bright cold day in the middle of spring, and the clocks in the old town were striking noon when " +
        "the two travellers came over the last hill and saw the river below them, wide and slow and the colour of tin."
    private val second = "Neither of them had spoken since the morning. Anna walked ahead with the map folded in her coat, and Peter " +
        "followed a few steps behind her, counting the farms on the far bank because it kept his mind from everything else."
    private val third = "\"We should cross before dark,\" she said at last, without turning round. \"There is an inn on the other side, " +
        "and I would rather sleep in a bed than under a hedge again.\" He agreed that a bed would be better than a hedge."

    @Test fun `sentences broken by the file read on`() {
        for (column in listOf(60, 65, 72, 78, 100)) {
            assertEquals("$column", listOf(first, second, third), rejoin(listOf(first, second, third).map { wrap(it, column) }))
        }
    }

    @Test fun `a short chapter is enough when every line is full`() {
        assertEquals(listOf(first, second), rejoin(listOf(first, second).map { wrap(it, 72) }))
        // Two lines say nothing about the file.
        val two = listOf("He looked at the river for a long time and then he turned around\nto the road.")
        assertEquals(two, rejoin(two))
    }

    @Test fun `paragraphs with an indent and no blank line between them stay apart`() {
        val packed = listOf(first, second, third).joinToString("\n") { wrap(it, 72, "    ") }
        assertEquals(listOf("    $first\n    $second\n    $third"), rejoin(listOf(packed)))
    }

    @Test fun `paragraphs without an indent or a blank line stay apart`() {
        val packed = listOf(first, second, third).joinToString("\n") { wrap(it, 72) }
        val lines = rejoin(listOf(packed)).single().split('\n')
        assertTrue(lines.size < packed.split('\n').size / 2)
        // A break that is left is at the end of a sentence.
        lines.forEach { assertTrue(it, it.last() in ".!?\"") }
        assertTrue(lines.any { it.startsWith("Neither of them") })
        assertTrue(lines.any { it.startsWith("\"We should cross") })
    }

    @Test fun `verse in a chapter of prose keeps its lines`() {
        val verse = """
            Shall I compare thee to a summer's day?
            Thou art more lovely and more temperate:
            Rough winds do shake the darling buds of May,
            And summer's lease hath all too short a date;
        """.trimIndent()
        val long = """
            This is the forest primeval. The murmuring pines and the hemlocks,
            Bearded with moss, and in garments green, indistinct in the twilight,
            Stand like Druids of eld, with voices sad and prophetic,
            Stand like harpers hoar, with beards that rest on their bosoms.
            Loud from its rocky caverns, the deep-voiced neighboring ocean
            Speaks, and in accents disconsolate answers the wail of the forest.
        """.trimIndent()
        assertEquals(
            listOf(first, verse, second, long, third, first, second),
            rejoin(listOf(wrap(first, 72), verse, wrap(second, 72), long, wrap(third, 72), wrap(first, 72), wrap(second, 72))),
        )
        assertKept(long)
        assertKept(verse)
    }

    @Test fun `free and Latin verse keep their lines`() {
        assertKept("""
            i went down to the water when the night had only begun
            and the boats
            were asleep, each one tied to the other by a rope the colour of rain
            and nobody came
            nobody had said that they would come, and still i waited there
            with my hands in the pockets of a coat that was never mine
            until the lights went out
            one after another along the whole length of the quiet shore
        """)
        assertKept("""
            Arma virumque cano, Troiae qui primus ab oris
            Italiam, fato profugus, Laviniaque venit
            litora, multum ille et terris iactatus et alto
            vi superum saevae memorem Iunonis ob iram;
            multa quoque et bello passus, dum conderet urbem,
            inferretque deos Latio, genus unde Latinum,
            Albanique patres, atque altae moenia Romae.
        """)
    }

    @Test fun `lists letters headings and scene breaks keep their lines`() {
        val list = """
            1. A map of the river and all of the roads that lead away from it, drawn
               by hand and not to be folded.
            2. Bread, cheese and enough water for three days on the road to the
               sea.
            - A knife
        """.trimIndent()
        val letter = """
            Dear Anna,
            the house is empty now. Come when you can.
            Yours,
            Peter
        """.trimIndent()
        val heading = "PART TWO\nIN WHICH THE TRAVELLERS CROSS THE WIDE RIVER AND LEARN WHAT IS ON IT\nThe inn"
        val scene = "* * *\n-----------------------------------------------------------------"
        val joined = rejoin(listOf(wrap(first, 72), list, letter, wrap(second, 72), heading, scene, wrap(third, 72), wrap(first, 72), wrap(second, 72)))
        assertEquals(listOf(first, letter, second, heading, scene, third, first, second), joined - joined[1])
        assertEquals(
            listOf(
                "1. A map of the river and all of the roads that lead away from it, drawn by hand and not to be folded.",
                "2. Bread, cheese and enough water for three days on the road to the sea.",
                "- A knife",
            ),
            joined[1].split('\n'),
        )
        assertKept(list)
        assertKept(letter)
    }

    @Test fun `a script keeps who speaks on a line of its own`() {
        val anna = "ANNA. I have told you before that nobody crosses the river after the bells have rung in town."
        val peter = "PETER. Then we wait here until the morning comes, and you may tell me again about the inn and its beds."
        val turns = listOf(anna, peter, anna, peter)
        val joined = rejoin(listOf(turns.joinToString("\n") { wrap(it, 60) }, wrap(first, 60), wrap(second, 60)))
        assertEquals(turns, joined[0].split('\n'))
        // Said without a full stop before it, a name with a colon is a word of the sentence.
        val told = "They agreed on what the older of the two men had told the Captain: no boat leaves before the sun has come up again."
        assertEquals(listOf(first, second, told), rejoin(listOf(first, second, told).map { wrap(it, 66) }))
    }

    @Test fun `tables and quoted mail keep their lines`() {
        val table = """
            Name of the farm          Owner in that year        Acres     Bank
            Upper Hill                Widow Marsh               120       north
            Lower Hill                nobody                    80        south
        """.trimIndent()
        val quoted = "> we should cross before dark, and there is an inn on the other side\n> and I would rather sleep in a bed than under a hedge again"
        assertEquals(
            listOf(first, table, second, quoted, third),
            rejoin(listOf(wrap(first, 72), table, wrap(second, 72), quoted, wrap(third, 72))),
        )
    }

    @Test fun `one paragraph on each line stays`() {
        val lines = listOf(first, "\"No,\" he said.", second, "She laughed.", third, "The river did not care.", first, second, "\"Come.\"", third)
        assertEquals(listOf(lines.joinToString("\n")), rejoin(listOf(lines.joinToString("\n"))))
    }

    /** Only white space may change: a hyphen the file has stays, wherever it came from. */
    @Test fun `a word cut at a hyphen joins without a space and keeps the hyphen`() {
        val lines = listOf(
            "They had been walking for three days along the edge of the old well-\nknown road, and the older of the two was tired of it, though he never\n" +
                "said so; he only sat down on every wall that looked low enough--\nand there were many--to look at his boots and shake his head at the\n" +
                "state they were in, as if someone else had been walking in them all -\nor so it seemed to her.",
        )
        val joined = rejoin(lines).single()
        assertTrue(joined, "the old well-known road" in joined)
        assertTrue(joined, "enough--and there" in joined)
        assertTrue(joined, "in them all - or so" in joined)
        assertFalse(joined, '\n' in joined)
    }

    private val chinese = "那是春天里一个晴朗而寒冷的日子，老城里的钟正敲着十二点，两个旅人翻过最后一座山，看见了下面的大河，" +
        "河水又宽又慢，颜色像锡一样。他们从早上起就没有说过一句话。安娜走在前面，地图折好放在大衣里，彼得跟在她后面几步远的地方，" +
        "数着对岸的农舍，因为这样可以不去想别的事情。天黑以前我们应该过河，她终于说，没有回头。那边有一家客栈，我宁愿睡在床上，也不愿意再睡在树篱下面了。"

    @Test fun `Chinese and Japanese lines join without a space`() {
        val japanese = "それは春のよく晴れた寒い日で、古い町の時計が十二時を打っているとき、二人の旅人が最後の丘を越えて、下を流れる大きな川を見た。" +
            "川は広くてゆっくりと流れ、錫のような色をしていた。朝から二人は一言も話していなかった。アンナは地図をたたんで上着に入れ、前を歩いていた。" +
            "ペーターは数歩後ろを歩きながら、向こう岸の農家を数えていた。ほかのことを考えないですむからだった。暗くなる前に渡ろう、と彼女は言った。"
        for (text in listOf(chinese, japanese)) {
            val paragraphs = listOf("　　$text", "　　$text")
            val wrapped = paragraphs.map { it.chunked(30).joinToString("\n") }
            assertEquals(paragraphs, rejoin(wrapped))
            // The same without a blank line between the paragraphs.
            assertEquals(listOf(paragraphs.joinToString("\n")), rejoin(listOf(wrapped.joinToString("\n"))))
        }
    }

    @Test fun `Chinese paragraphs on a line each and Chinese verse stay`() {
        val sentences = chinese.split('。').filter { it.isNotEmpty() }.map { "$it。" }
        val lines = (sentences + sentences + sentences).joinToString("\n")
        assertEquals(listOf(lines), rejoin(listOf(lines)))
        val verse = List(6) { "床前明月光，疑是地上霜。\n举头望明月，低头思故乡。" }
        assertEquals(verse, rejoin(verse))
    }

    @Test fun `a writing without spaces between words is left alone`() {
        val thai = "วันนั้นเป็นวันที่อากาศแจ่มใสและหนาวเย็นในฤดูใบไม้ผลินาฬิกาในเมืองเก่ากำลังตีบอกเวลาเที่ยงเมื่อนักเดินทางสองคนข้ามเนินเขาลูกสุดท้าย".repeat(8)
        val wrapped = listOf(thai.chunked(70).joinToString("\n"))
        assertEquals(wrapped, rejoin(wrapped))
    }

    @Test fun `other writings with spaces join when nearly every line is full`() {
        val russian = "Был яркий холодный день в середине весны, и часы в старом городе били полдень, когда двое путников перевалили через последний холм и " +
            "увидели внизу реку, широкую и медленную, цвета олова. С самого утра никто из них не сказал ни слова, и только ветер шумел в сухой траве."
        assertEquals(listOf(russian, russian), rejoin(listOf(russian, russian).map { wrap(it, 72) }))
        val arabic = "كان يوما مشرقا باردا في منتصف الربيع وكانت الساعات في المدينة القديمة تدق الثانية عشرة عندما عبر المسافران التل الأخير ورأيا النهر " +
            "تحتهما واسعا وبطيئا بلون القصدير ولم يتكلم أي منهما منذ الصباح وكانت آنا تمشي في المقدمة والخريطة مطوية في معطفها وكان بيتر يتبعها على بعد خطوات"
        assertEquals(listOf(arabic, arabic, arabic), rejoin(List(3) { wrap(arabic, 72) }))
        // Korean cut in the middle of words: where a space belongs is not known.
        val korean = ("봄이 한창인 어느 맑고 추운 날이었다 오래된 마을의 시계가 정오를 치고 있을 때 두 나그네가 마지막 언덕을 넘어 아래로 흐르는 강을 보았다 " +
            "강은 넓고 느렸으며 주석 빛깔이었다 아침부터 두 사람은 한마디도 하지 않았다 ").repeat(5)
        val cut = listOf(korean.replace(" ", "").chunked(35).joinToString("\n"))
        assertEquals(cut, rejoin(cut))
    }
}
