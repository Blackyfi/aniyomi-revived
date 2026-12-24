package eu.kanade.tachiyomi.data.download.manga

import eu.kanade.tachiyomi.util.storage.DiskUtil.NOMEDIA_FILE
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import java.util.Locale

/**
 * Tells what the files in the temporary folder of a chapter are worth.
 *
 * A page is saved as `012.jpg`, or as `012__001.jpg`, `012__002.jpg`, ... once it's been split. The
 * original of a split page is deleted last, so parts found next to it come from a split that was
 * interrupted and can't be trusted.
 *
 * @param names the names of the files in the folder.
 * @param pageCount the number of pages of the chapter.
 */
internal class MangaPageFiles(names: Collection<String>, pageCount: Int) {

    /**
     * The file to use for every page that is already saved, by page number. It's the first part for a
     * page that was split.
     */
    val saved: Map<Int, String>

    /**
     * Files that don't belong to a saved page: unfinished downloads, leftovers of an interrupted split
     * and copies made by the system because of a name conflict.
     */
    val stale: Set<String>

    /**
     * The numbers of the pages that still have to be downloaded.
     */
    val missing: List<Int>

    init {
        val digits = digitCount(pageCount)
        val originals = mutableMapOf<Int, String>()
        val parts = mutableMapOf<Int, MutableMap<Int, String>>()

        names.sorted().forEach { name ->
            val match = PAGE_FILE_REGEX.matchEntire(name) ?: return@forEach
            val (number, part, extension) = match.destructured
            val page = number.toInt()
            if (number.length != digits || page !in 1..pageCount || extension == TMP_EXTENSION) return@forEach

            if (part.isEmpty()) {
                originals.putIfAbsent(page, name)
            } else {
                parts.getOrPut(page) { mutableMapOf() }[part.toInt()] = name
            }
        }

        val splitPages = parts.filter { (page, files) ->
            page !in originals && (1..files.size).all { it in files }
        }

        saved = originals + splitPages.mapValues { (_, files) -> files.getValue(1) }
        stale = names.toSet() -
            originals.values.toSet() -
            splitPages.values.flatMap { it.values }.toSet() -
            setOf(COMIC_INFO_FILE, NOMEDIA_FILE)
        missing = (1..pageCount).filterNot { it in saved }
    }

    companion object {
        const val TMP_EXTENSION = "tmp"

        private val PAGE_FILE_REGEX = Regex("""(\d{3,9})(?:__(\d{3}))?\.([^.]+)""")

        /**
         * Returns the name without extension of the file that holds a page.
         */
        fun pageName(pageNumber: Int, pageCount: Int): String {
            return "%0${digitCount(pageCount)}d".format(Locale.ENGLISH, pageNumber)
        }

        /**
         * Whether the file is a page, or a part of one, that was saved in full.
         */
        fun isPage(name: String): Boolean {
            val extension = PAGE_FILE_REGEX.matchEntire(name)?.groupValues?.last()
            return extension != null && extension != TMP_EXTENSION
        }

        /**
         * Whether the file is a part of a page.
         */
        fun isSplit(name: String): Boolean {
            return PAGE_FILE_REGEX.matchEntire(name)?.groupValues?.get(2).orEmpty().isNotEmpty()
        }

        private fun digitCount(pageCount: Int) = pageCount.toString().length.coerceAtLeast(3)
    }
}
