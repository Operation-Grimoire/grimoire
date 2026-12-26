package io.grimoire.ui.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class NovelActionRowLayoutTest {

    // Approximate Roboto Medium labelMedium (12sp) advance at 1px/dp: ~6.8px per Latin/Cyrillic
    // glyph and ~12px per CJK glyph. Used to simulate realistic 2-line word wrapping in JVM tests.
    private fun simulateMeasure(
        label: String,
        scale: Float,
        maxWidthPx: Int,
        fontScale: Float = 1f,
    ): NovelActionLabelMeasurement {
        val effScale = scale * fontScale
        fun charWidth(ch: Char): Float {
            val code = ch.code
            val isWide = code in 0x3040..0x30FF ||
                code in 0x3400..0x9FFF ||
                code in 0xAC00..0xD7AF
            return when {
                ch.isWhitespace() -> 3.5f * effScale
                isWide -> 12.0f * effScale
                else -> 6.8f * effScale
            }
        }
        fun wordWidth(word: String): Float = word.fold(0f) { acc, c -> acc + charWidth(c) }

        val words = label.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val minIntrinsic = words.maxOfOrNull { word ->
            // Spaceless scripts break between characters/words rather than requiring the whole token.
            if (word.any { ch ->
                    val code = ch.code
                    code in 0x3040..0x30FF || code in 0x3400..0x9FFF || code in 0x0E00..0x0E7F
                }
            ) {
                word.maxOf { charWidth(it) }
            } else {
                wordWidth(word)
            }
        } ?: 0f

        // Simulate greedy 2-line wrap identical to Compose Text(maxLines = 2).
        var lineCount = 1
        var lineWidth = 0f
        var breaksInsideWord = false
        var overflow = false
        var idx = 0
        while (idx < label.length) {
            if (label[idx].isWhitespace()) {
                val spaceW = charWidth(label[idx])
                if (lineWidth + spaceW <= maxWidthPx) {
                    lineWidth += spaceW
                }
                idx++
                continue
            }
            // Read next token (either one spaceless-script char or a non-space word).
            val start = idx
            val isSpaceless = label[idx].code.let { code ->
                code in 0x3040..0x30FF || code in 0x3400..0x9FFF || code in 0x0E00..0x0E7F
            }
            if (isSpaceless) {
                idx++
            } else {
                while (idx < label.length && !label[idx].isWhitespace()) idx++
            }
            val token = label.substring(start, idx)
            val w = wordWidth(token)
            if (lineWidth == 0f && w <= maxWidthPx) {
                lineWidth = w
            } else if (lineWidth > 0f && lineWidth + w <= maxWidthPx) {
                lineWidth += w
            } else if (w <= maxWidthPx) {
                // Wraps cleanly at whitespace / spaceless boundary onto next line.
                lineCount++
                if (lineCount > 2) {
                    overflow = true
                    break
                }
                lineWidth = w
            } else {
                // Single word exceeds maxWidthPx: breaks inside the word if on line 1,
                // or overflows on line 2.
                if (lineCount == 1) {
                    if (lineWidth > 0f) {
                        // Preceding short word sits on line 1; long word moves to line 2 and ellipsizes.
                        lineCount = 2
                        overflow = true
                        break
                    } else {
                        // Breaks right inside this word across line 1 -> line 2.
                        var splitAt = start
                        var acc = 0f
                        while (splitAt < idx && acc + charWidth(label[splitAt]) <= maxWidthPx) {
                            acc += charWidth(label[splitAt])
                            splitAt++
                        }
                        if (splitAt == start) splitAt = (start + 1).coerceAtMost(idx)
                        breaksInsideWord = isMidWordBreak(label, splitAt)
                        lineCount = 2
                        val remW = wordWidth(label.substring(splitAt, idx))
                        if (remW > maxWidthPx) overflow = true
                        lineWidth = remW
                    }
                } else {
                    overflow = true
                    break
                }
            }
        }
        return NovelActionLabelMeasurement(
            minIntrinsicWidthPx = minIntrinsic,
            hasVisualOverflow = overflow,
            breaksInsideWord = breaksInsideWord,
        )
    }

    @Test
    fun `uncategorized on 360dp small phone shrinks row gently instead of breaking mid-word`() {
        val labels = listOf("Uncategorized", "In library", "Website", "Rate")
        // 360dp phone minus 16dp outer horizontal padding = 344dp.
        val plan = planNovelActionRow(
            labels = labels,
            availableWidthPx = 344,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 12f,
        ) { label, scale, maxWidth -> simulateMeasure(label, scale, maxWidth) }

        assertEquals(4, plan.columns)
        assertTrue("Expected slight uniform shrink for Uncategorized, got ${plan.scale}", plan.scale < 1.0f)
        assertTrue("Expected scale to stay readable (>= 0.80), got ${plan.scale}", plan.scale >= 0.80f)
        assertEquals(listOf(false, false, false, false), plan.singleLineLabels)
    }

    @Test
    fun `standard 411dp phone keeps full size for 4 actions`() {
        val labels = listOf("Uncategorized", "In library", "Website", "Rate")
        // 411dp phone minus 16dp outer horizontal padding = 395dp -> 95dp slot, 91dp text width.
        val plan = planNovelActionRow(
            labels = labels,
            availableWidthPx = 395,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 12f,
        ) { label, scale, maxWidth -> simulateMeasure(label, scale, maxWidth) }

        assertEquals(4, plan.columns)
        assertEquals(1.0f, plan.scale, 0.0001f)
        assertEquals(listOf(false, false, false, false), plan.singleLineLabels)
    }

    @Test
    fun `three actions on 360dp small phone fit at full size without shrinking`() {
        val labels = listOf("Uncategorized", "In library", "Rated 10/10")
        val plan = planNovelActionRow(
            labels = labels,
            availableWidthPx = 344,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 12f,
        ) { label, scale, maxWidth -> simulateMeasure(label, scale, maxWidth) }

        assertEquals(3, plan.columns)
        assertEquals(1.0f, plan.scale, 0.0001f)
        assertEquals(listOf(false, false, false), plan.singleLineLabels)
    }

    @Test
    fun `multi-word label wraps at space onto two lines at full size`() {
        val labels = listOf("Currently Reading", "In library", "Website", "Rated 9/10")
        val plan = planNovelActionRow(
            labels = labels,
            availableWidthPx = 344,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 12f,
        ) { label, scale, maxWidth -> simulateMeasure(label, scale, maxWidth) }

        assertEquals(4, plan.columns)
        assertEquals(1.0f, plan.scale, 0.0001f)
        assertEquals(listOf(false, false, false, false), plan.singleLineLabels)
    }

    @Test
    fun `very long multi-word category wraps at spaces without shrinking the row`() {
        val labels = listOf("My Favorite Ongoing Sci Fi Web Novels", "In library", "Website", "Rate")
        val plan = planNovelActionRow(
            labels = labels,
            availableWidthPx = 344,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 12f,
        ) { label, scale, maxWidth -> simulateMeasure(label, scale, maxWidth) }

        assertEquals(4, plan.columns)
        assertEquals(1.0f, plan.scale, 0.0001f)
        assertEquals(listOf(false, false, false, false), plan.singleLineLabels)
    }

    @Test
    fun `single extra-long word shrinks to minimum scale and then ellipsizes on one line`() {
        val labels = listOf("Supercalifragilisticexpialidocious", "In library", "Website", "Rate")
        val plan = planNovelActionRow(
            labels = labels,
            availableWidthPx = 344,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 12f,
        ) { label, scale, maxWidth -> simulateMeasure(label, scale, maxWidth) }

        assertEquals(4, plan.columns)
        assertEquals(NOVEL_ACTION_LABEL_SCALES.last(), plan.scale, 0.0001f)
        assertEquals(listOf(true, false, false, false), plan.singleLineLabels)
    }

    @Test
    fun `multi-word label starting with extra-long word uses single-line ellipsis instead of mid-word wrap`() {
        val labels = listOf("Supercalifragilistic Favorites", "In library", "Website", "Rate")
        val plan = planNovelActionRow(
            labels = labels,
            availableWidthPx = 344,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 12f,
        ) { label, scale, maxWidth -> simulateMeasure(label, scale, maxWidth) }

        assertEquals(4, plan.columns)
        assertEquals(NOVEL_ACTION_LABEL_SCALES.last(), plan.scale, 0.0001f)
        assertEquals(listOf(true, false, false, false), plan.singleLineLabels)
    }

    @Test
    fun `multi-word label with short first word and extra-long second word wraps at space and ellipsizes line two`() {
        val labels = listOf("My Supercalifragilistic", "In library", "Website", "Rate")
        val plan = planNovelActionRow(
            labels = labels,
            availableWidthPx = 344,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 12f,
        ) { label, scale, maxWidth -> simulateMeasure(label, scale, maxWidth) }

        assertEquals(4, plan.columns)
        assertEquals(NOVEL_ACTION_LABEL_SCALES.last(), plan.scale, 0.0001f)
        assertEquals(listOf(false, false, false, false), plan.singleLineLabels)
    }

    @Test
    fun `200 percent text wraps into two balanced columns on phones`() {
        val labels4 = listOf("Uncategorized", "In library", "Website", "Rated 10/10")
        val plan4Standard = planNovelActionRow(
            labels = labels4,
            availableWidthPx = 395,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 24f,
        ) { label, scale, maxWidth -> simulateMeasure(label, scale, maxWidth, fontScale = 2f) }

        assertEquals(2, plan4Standard.columns)
        assertEquals(1.0f, plan4Standard.scale, 0.0001f)
        assertEquals(listOf(false, false, false, false), plan4Standard.singleLineLabels)

        val plan4Small = planNovelActionRow(
            labels = labels4,
            availableWidthPx = 344,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 24f,
        ) { label, scale, maxWidth -> simulateMeasure(label, scale, maxWidth, fontScale = 2f) }

        assertEquals(2, plan4Small.columns)
        assertTrue(plan4Small.scale >= 0.85f)
        assertEquals(listOf(false, false, false, false), plan4Small.singleLineLabels)

        val labels3 = listOf("Uncategorized", "In library", "Rate")
        val plan3 = planNovelActionRow(
            labels = labels3,
            availableWidthPx = 395,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 24f,
        ) { label, scale, maxWidth -> simulateMeasure(label, scale, maxWidth, fontScale = 2f) }

        assertEquals(2, plan3.columns)
        assertEquals(1.0f, plan3.scale, 0.0001f)
    }

    @Test
    fun `tablet width stays single row even at 200 percent text`() {
        assertEquals(
            4,
            chooseNovelActionColumns(
                actionCount = 4,
                availableWidthPx = 784,
                gapPx = 4,
                baseFontSizePx = 24f,
            ),
        )
    }

    @Test
    fun `isMidWordBreak distinguishes word splits from spaces hyphens slashes and spaceless scripts`() {
        assertTrue(isMidWordBreak("Uncategorized", 12))
        assertFalse(isMidWordBreak("In library", 2))
        assertFalse(isMidWordBreak("Sci-Fi", 4))
        assertFalse(isMidWordBreak("Action/Adventure", 7))
        assertTrue(isMidWordBreak("Rated 10/10", 9))
        assertFalse(isMidWordBreak("ライブラリに追加済み", 6))
        assertFalse(isMidWordBreak("ไม่มีหมวดหมู่", 5))
        assertTrue(isMidWordBreak("بدونفئة", 4))
        assertFalse(isMidWordBreak("بدون فئة", 4))
    }

    @Test
    fun `slash-separated category wraps cleanly after slash without shrinking row`() {
        val labels = listOf("Action/Adventure", "In library", "Website", "Rate")
        val plan = planNovelActionRow(
            labels = labels,
            availableWidthPx = 344,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 12f,
        ) { label, scale, maxWidth ->
            // Simulate Android StaticLayout breaking cleanly after '/' into "Action/" + "Adventure".
            if (label == "Action/Adventure") {
                val maxTokenWidth = maxOf("Action/".length, "Adventure".length) * 6.8f * scale
                NovelActionLabelMeasurement(
                    minIntrinsicWidthPx = maxTokenWidth,
                    hasVisualOverflow = false,
                    breaksInsideWord = isMidWordBreak(label, 7),
                )
            } else {
                simulateMeasure(label, scale, maxWidth)
            }
        }
        assertEquals(4, plan.columns)
        assertEquals(1.0f, plan.scale, 0.0001f)
        assertEquals(listOf(false, false, false, false), plan.singleLineLabels)
    }

    @Test
    fun `planNovelActionRow stops measuring once full scale fits cleanly`() {
        val labels = listOf("Uncategorized", "In library", "Website", "Rate")
        var measureCalls = 0
        val plan = planNovelActionRow(
            labels = labels,
            availableWidthPx = 395,
            gapPx = 4,
            buttonHorizontalPaddingPx = 2,
            baseFontSizePx = 12f,
        ) { label, scale, maxWidth ->
            measureCalls++
            simulateMeasure(label, scale, maxWidth)
        }
        assertEquals(1.0f, plan.scale, 0.0001f)
        assertEquals("Should only measure once per label at 1.0f when it already fits", labels.size, measureCalls)
    }

    @Test
    fun `all 19 locales plan cleanly without mid-word breaks on 360dp small phone and 200 percent text`() {
        val repoRoot = locateRepoRoot()
        val sharedRes = File(repoRoot, "shared-ui/src/commonMain/composeResources")
        val appRes = File(repoRoot, "app/src/main/res")
        val localeDirs = sharedRes.listFiles { f -> f.isDirectory && f.name.startsWith("values") }
            ?.sortedBy { it.name }
            ?: error("Could not locate shared-ui composeResources under $repoRoot")

        assertEquals("Expected all 19 locales", 19, localeDirs.size)

        for (dir in localeDirs) {
            val sharedStrings = parseStrings(File(dir, "strings.xml"))
            val appStrings = parseStrings(File(appRes, "${dir.name}/strings.xml"))
            val uncategorized = appStrings["category_uncategorized"]
                ?: error("Missing category_uncategorized in ${dir.name}")
            val inLibrary = sharedStrings["novel_action_in_library"]
                ?: error("Missing novel_action_in_library in ${dir.name}")
            val webView = sharedStrings["novel_action_webview"]
                ?: error("Missing novel_action_webview in ${dir.name}")
            val rated = (sharedStrings["novel_action_rated"]
                ?: error("Missing novel_action_rated in ${dir.name}")).replace("%1\$d", "10")

            val fourActions = listOf(uncategorized, inLibrary, webView, rated)
            val threeActions = listOf(uncategorized, inLibrary, rated)

            for ((width, fontScale) in listOf(344 to 1f, 395 to 1f, 395 to 2f, 344 to 2f)) {
                for (actions in listOf(fourActions, threeActions)) {
                    val plan = planNovelActionRow(
                        labels = actions,
                        availableWidthPx = width,
                        gapPx = 4,
                        buttonHorizontalPaddingPx = 2,
                        baseFontSizePx = 12f * fontScale,
                    ) { label, scale, maxWidth ->
                        simulateMeasure(label, scale, maxWidth, fontScale = fontScale)
                    }
                    val slotWidth = novelActionSlotTextWidthPx(
                        availableWidthPx = width,
                        columns = plan.columns,
                        gapPx = 4,
                        buttonHorizontalPaddingPx = 2,
                    )
                    actions.forEachIndexed { idx, label ->
                        val finalMeasure = simulateMeasure(label, plan.scale, slotWidth, fontScale = fontScale)
                        assertFalse(
                            "Mid-word break for locale=${dir.name} label='$label' width=$width fontScale=$fontScale scale=${plan.scale}",
                            finalMeasure.breaksInsideWord && !plan.singleLineLabels[idx],
                        )
                    }
                }
            }
        }
    }

    private fun locateRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "shared-ui/src/commonMain/composeResources").isDirectory) return dir
            dir = dir.parentFile
        }
        error("Could not find repo root from ${System.getProperty("user.dir")}")
    }

    private fun parseStrings(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        return buildMap {
            for (i in 0 until nodes.length) {
                val el = nodes.item(i)
                val name = el.attributes?.getNamedItem("name")?.nodeValue ?: continue
                put(name, el.textContent ?: "")
            }
        }
    }
}
