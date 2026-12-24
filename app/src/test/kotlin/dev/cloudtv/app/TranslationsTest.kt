package dev.cloudtv.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Lint did not report a removed translation in this setup, so the files are compared here. */
class TranslationsTest {
    private val placeholder = Regex("""%\d+\$[a-z]""")

    /** Maps each string or plural name to the placeholders that all of its texts use. */
    private fun read(file: File): Map<String, Set<List<String>>> {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        val entries = (0 until root.childNodes.length).map(root.childNodes::item).filterIsInstance<Element>()
        return entries.associate { entry ->
            val items = entry.getElementsByTagName("item")
            val texts = if (items.length == 0) listOf(entry.textContent) else (0 until items.length).map { items.item(it).textContent }
            entry.getAttribute("name") to texts.map { text -> placeholder.findAll(text).map { it.value }.sorted().toList() }.toSet()
        }
    }

    @Test
    fun `every translation has the same entries and placeholders as English`() {
        var compared = 0
        for (sourceSet in listOf("src/main/res", "src/debug/res")) {
            val english = read(File(sourceSet, "values/strings.xml"))
            assertTrue(english.isNotEmpty())
            val translations = File(sourceSet).listFiles().orEmpty()
                .filter { it.name.startsWith("values-") }.map { File(it, "strings.xml") }.filter(File::exists)
            for (translation in translations) {
                assertEquals(translation.path, english, read(translation))
                compared++
            }
        }
        assertTrue("no translation was found", compared > 0)
    }
}
