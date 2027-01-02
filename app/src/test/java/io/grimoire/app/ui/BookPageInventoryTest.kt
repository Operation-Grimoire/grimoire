package io.grimoire.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** Complement the device graph walk with the outgoing links and overlays that a graph cannot describe. */
class BookPageInventoryTest {
    private val ui = File("src/main/java/io/grimoire/app/ui")

    @Test fun linksFromABookNeedAnAccessDecision() {
        val graph = ui.resolve("AppNavGraphs.kt").readText()
        val sources = linkedBookRoutes + setOf(ROUTE_NOVEL_DETAIL, ROUTE_READER, ROUTE_MIGRATE, ROUTE_UPDATE_ISSUES)
        val routes = ui.resolve("AppRoutes.kt").readLines().mapNotNull {
            Regex("""const val (ROUTE_\w+) = "([^"]+)"""").find(it)?.destructured?.let { (key, route) -> key to route }
        }.toMap()
        val blocks = graph.split(Regex("""\b(?:composable|settingsPage)\s*\(""")).drop(1).filter { block ->
            routes[Regex("""route\s*=\s*(ROUTE_\w+)""").find(block)?.groupValues?.get(1)] in sources
        }
        assertEquals(sources.size, blocks.size)
        val navigate = Regex("""\.(?:navigate|openReader)\(\s*"?([\w/]+)""")
        val destinations = blocks.flatMap { block -> navigate.findAll(block).map { it.groupValues[1] } }
            .map { if (it == "readerRoute") ROUTE_READER.substringBefore('?') else it }.toSet()
        val guarded = (sources - ROUTE_UPDATE_ISSUES).map { it.substringBefore('?').substringBefore('{') }
        // These destinations receive only a source or settings, never book data.
        val independent = setOf("settings/source/", "login/", "extensionManageRoute", "ROUTE_SETTINGS_ACCOUNT", "ROUTE_SETTINGS_TTS")
        assertEquals(guarded.toSet() + independent, destinations)
    }

    @Test fun newBookDialogsAndSheetsNeedALockReview() {
        val reviewed = mapOf(
            "NovelDetailScreen" to listOf(
                // It names the picked file's book, so BookImportFlow closes it at every lock. Behind a locked import it is not shown.
                "BookImportPreviewDialog",
                "ConfirmMigrationDialog", "DeleteDownloadsDialog", "DeleteSourceDownloadDialog", "DownloadsSheet",
                "EditDetailsSheet", "HiddenBookDialog", "JumpDialog", "LinkNovelUpdatesDialog", "LockedChapterDialog",
                "MetadataFieldEditSheet", "MigrationFailedDialog", "MissingSourceDialog", "MoveToCategorySheet",
                "NewChaptersSheet", "RateNovelDialog", "ReadingCompletionErrorDialog", "RemoveFromBookLockerDialog",
                "ShareNovelDialog",
            ),
            "ReaderScreen" to listOf("AlertDialog", "HiddenBookDialog", "ReaderExitDialog", "ReaderSettingsSheet"),
            "NovelQuickViewSheet" to listOf("DeleteDownloadsDialog", "HiddenBookDialog", "ModalBottomSheet", "MoveToCategorySheet"),
            "GlobalSearchScreen" to listOf("NovelQuickViewSheet"),
            "SourceBrowseScreen" to listOf("FilterSheet", "NovelQuickViewSheet"),
            "MigrateScreen" to emptyList(), "WebViewScreen" to emptyList(),
            "NovelUpdatesSeriesScreen" to emptyList(), "UpdateIssuesScreen" to emptyList(),
        )
        val overlay = Regex("""(?<!fun )\b(\w*(?:Dialog|Sheet))\s*[({]""")
        val files = ui.walkTopDown().filter { it.extension == "kt" && it.nameWithoutExtension in reviewed }
        assertEquals(reviewed, files.associate { file ->
            file.nameWithoutExtension to overlay.findAll(file.readText()).map { it.groupValues[1] }.sorted().toList()
        })
    }
}
