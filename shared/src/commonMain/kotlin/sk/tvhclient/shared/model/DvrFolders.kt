package sk.tvhclient.shared.model

/**
 * MXD1: one folder of the archive as the server keeps it on disk. [folders] = its sub-folders
 * sorted by name, [entries] = the recordings stored right in it, newest first, [total] = the
 * recordings in it and in everything below, [size] / [totalSize] = the bytes of [entries] / of
 * everything below (0 = the server gave no sizes).
 */
class DvrFolder(
    val name: String,
    val folders: List<DvrFolder>,
    val entries: List<DvrEntry>,
    val total: Int,
    val size: Long,
    val totalSize: Long
)

/**
 * MXD1: the folder tree of one loaded archive. [source] = the list it was made from, [hasPaths] =
 * at least one recording came with a file path (false = the server gave none, there is no tree
 * to show). Not a data class on purpose: comparing two of them must not walk the whole archive.
 */
class DvrFolderTree(
    val source: List<DvrEntry>,
    val root: DvrFolder,
    val hasPaths: Boolean
)

/**
 * MXD1: the archive by the folders of the server's disk, built from the file path of every
 * recording ([DvrEntry.filePath]).
 *
 * The app does not know the server's recording directory (asking for it needs admin rights), and
 * the path is absolute over the HTTP API and relative over HTSP. So the directories every path
 * shares are cut off: the tree starts at the first level where the recordings differ. With one
 * recording, or all of them in one directory, the root simply lists the recordings. A recording
 * without a path stays at the root, so nothing disappears from the view.
 */
object DvrFolders {

    /** True when at least one of [entries] has a file path. */
    fun hasPaths(entries: List<DvrEntry>): Boolean = entries.any { it.filePath.isNotBlank() }

    /** The directories of a file path: both separators, empty segments and the file name left out. */
    private fun dirsOf(path: String): List<String> {
        val parts = path.replace('\\', '/').split('/').filter { it.isNotBlank() }
        return if (parts.size <= 1) emptyList() else parts.subList(0, parts.size - 1)
    }

    private class Node(val name: String) {
        val children = LinkedHashMap<String, Node>()
        val entries = ArrayList<DvrEntry>()
    }

    /** One pass to split the paths, one to place the recordings, one sort per folder. */
    fun build(entries: List<DvrEntry>): DvrFolderTree {
        var hasPaths = false
        var common: List<String>? = null
        var commonLen = 0
        val dirs = arrayOfNulls<List<String>>(entries.size)
        for ((i, e) in entries.withIndex()) {
            if (e.filePath.isBlank()) continue
            hasPaths = true
            val d = dirsOf(e.filePath)
            dirs[i] = d
            val c = common
            if (c == null) {
                common = d
                commonLen = d.size
            } else {
                var n = 0
                val max = minOf(commonLen, d.size)
                while (n < max && c[n] == d[n]) n++
                commonLen = n
            }
        }
        val root = Node("")
        for ((i, e) in entries.withIndex()) {
            var node = root
            val d = dirs[i]
            if (d != null) {
                for (k in commonLen until d.size) {
                    val seg = d[k]
                    node = node.children.getOrPut(seg) { Node(seg) }
                }
            }
            node.entries.add(e)
        }
        return DvrFolderTree(entries, freeze(root), hasPaths)
    }

    private val byName = object : Comparator<DvrFolder> {
        override fun compare(a: DvrFolder, b: DvrFolder): Int = compareNames(a.name, b.name)
    }

    private fun freeze(n: Node): DvrFolder {
        val subs = n.children.values.map { freeze(it) }.sortedWith(byName)
        val own = n.entries.sortedByDescending { it.start }
        var size = 0L
        for (e in own) size += e.fileSize.coerceAtLeast(0L)
        var total = own.size
        var totalSize = size
        for (s in subs) {
            total += s.total
            totalSize += s.totalSize
        }
        return DvrFolder(n.name, subs, own, total, size, totalSize)
    }

    /**
     * The folders along [path] (names from the root down) as far as they exist — a refresh may
     * have removed the one that was open, then the trail ends at its deepest surviving parent.
     */
    fun trail(root: DvrFolder, path: List<String>): List<DvrFolder> {
        val out = ArrayList<DvrFolder>(path.size)
        var cur = root
        for (name in path) {
            cur = cur.folders.firstOrNull { it.name == name } ?: break
            out.add(cur)
        }
        return out
    }

    private fun isDigit(c: Char): Boolean = c in '0'..'9'

    /**
     * Folder names in the order a file manager shows them: letter case ignored, runs of digits
     * compared as numbers ("2" before "10"), the same in every locale.
     */
    fun compareNames(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            if (isDigit(a[i]) && isDigit(b[j])) {
                var si = i
                while (si < a.length && a[si] == '0') si++
                var sj = j
                while (sj < b.length && b[sj] == '0') sj++
                var ei = si
                while (ei < a.length && isDigit(a[ei])) ei++
                var ej = sj
                while (ej < b.length && isDigit(b[ej])) ej++
                if (ei - si != ej - sj) return (ei - si).compareTo(ej - sj)
                for (k in 0 until ei - si) {
                    val d = a[si + k].compareTo(b[sj + k])
                    if (d != 0) return d
                }
                i = ei
                j = ej
            } else {
                val d = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                if (d != 0) return d
                i++
                j++
            }
        }
        val rest = (a.length - i).compareTo(b.length - j)
        return if (rest != 0) rest else a.compareTo(b)
    }
}
