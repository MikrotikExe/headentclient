package sk.tvhclient.shared.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** MXD1: the archive by the folders of the server's disk. */
class DvrFoldersTest {
    private fun rec(uuid: String, path: String, start: Long = 0, size: Long = 0) =
        DvrEntry(uuid = uuid, filePath = path, start = start, fileSize = size)

    @Test
    fun commonDirectoriesAreCutOff() {
        val t = DvrFolders.build(listOf(
            rec("a", "/mnt/rec/News/2026-12-05/a.ts", start = 10, size = 100),
            rec("b", "/mnt/rec/News/2026-12-05/b.ts", start = 20, size = 200),
            rec("c", "/mnt/rec/News/c.ts", start = 5, size = 50),
            rec("d", "/mnt/rec/Films/d.ts", start = 1, size = 1000)
        ))
        assertTrue(t.hasPaths)
        assertEquals(listOf("Films", "News"), t.root.folders.map { it.name })
        assertEquals(0, t.root.entries.size)
        assertEquals(4, t.root.total)
        assertEquals(1350L, t.root.totalSize)
        val news = t.root.folders[1]
        assertEquals(3, news.total)
        assertEquals(listOf("c"), news.entries.map { it.uuid })
        assertEquals(50L, news.size)
        assertEquals(350L, news.totalSize)
        // newest first
        assertEquals(listOf("b", "a"), news.folders.single().entries.map { it.uuid })
    }

    @Test
    fun relativeAndWindowsPathsWork() {
        val t = DvrFolders.build(listOf(
            rec("a", "Kids\\Season 1\\a.mkv"),
            rec("b", "Kids//Season 2/b.mkv"),
            rec("c", "c.mkv")
        ))
        assertEquals(listOf("Kids"), t.root.folders.map { it.name })
        assertEquals(listOf("c"), t.root.entries.map { it.uuid })
        assertEquals(listOf("Season 1", "Season 2"), t.root.folders.single().folders.map { it.name })
    }

    @Test
    fun oneFolderOrOneRecordingListsTheRecordings() {
        val one = DvrFolders.build(listOf(rec("a", "/rec/News/a.ts")))
        assertTrue(one.root.folders.isEmpty())
        assertEquals(listOf("a"), one.root.entries.map { it.uuid })
        val same = DvrFolders.build(listOf(rec("a", "/rec/News/a.ts", start = 1), rec("b", "/rec/News/b.ts", start = 2)))
        assertTrue(same.root.folders.isEmpty())
        assertEquals(listOf("b", "a"), same.root.entries.map { it.uuid })
    }

    @Test
    fun recordingWithoutPathStaysAtRoot() {
        val t = DvrFolders.build(listOf(
            rec("a", "/rec/News/a.ts"),
            rec("b", "/rec/Films/b.ts"),
            rec("x", "")
        ))
        assertEquals(listOf("x"), t.root.entries.map { it.uuid })
        assertEquals(3, t.root.total)
        // a recording without a path does not shorten the common part
        assertEquals(listOf("Films", "News"), t.root.folders.map { it.name })
    }

    @Test
    fun noPathsAtAll() {
        val t = DvrFolders.build(listOf(rec("a", ""), rec("b", "")))
        assertFalse(t.hasPaths)
        assertFalse(DvrFolders.hasPaths(t.source))
        assertEquals(2, t.root.entries.size)
        assertTrue(DvrFolders.build(emptyList()).root.entries.isEmpty())
    }

    @Test
    fun foldersSortNaturallyIgnoringCase() {
        val t = DvrFolders.build(listOf(
            rec("a", "/r/Season 10/a.ts"),
            rec("b", "/r/season 2/b.ts"),
            rec("c", "/r/alpha/c.ts"),
            rec("d", "/r/Beta/d.ts"),
            rec("e", "/r/Season 02/e.ts")
        ))
        assertEquals(listOf("alpha", "Beta", "Season 02", "season 2", "Season 10"), t.root.folders.map { it.name })
        assertTrue(DvrFolders.compareNames("2", "10") < 0)
        assertTrue(DvrFolders.compareNames("a", "B") < 0)
        assertEquals(0, DvrFolders.compareNames("x1", "x1"))
    }

    @Test
    fun trailStopsAtTheDeepestExistingFolder() {
        val t = DvrFolders.build(listOf(
            rec("a", "/r/News/2026/a.ts"),
            rec("b", "/r/Films/b.ts")
        ))
        assertEquals(listOf("News", "2026"), DvrFolders.trail(t.root, listOf("News", "2026")).map { it.name })
        assertEquals(listOf("News"), DvrFolders.trail(t.root, listOf("News", "gone", "2026")).map { it.name })
        assertTrue(DvrFolders.trail(t.root, emptyList()).isEmpty())
    }
}
