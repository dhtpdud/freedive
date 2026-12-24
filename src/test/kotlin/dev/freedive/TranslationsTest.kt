package dev.freedive

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.w3c.dom.Element

class TranslationsTest {
    private val argument = Regex("""%(?:\d+\$)?[ds%]""")

    // Map each string to its format arguments. Plurals use the form every language has.
    private fun strings(source: String, directory: String): Map<String, List<String>> {
        val files = File("src/$source/res/$directory").listFiles { file -> file.extension == "xml" }.orEmpty()
        return files.flatMap { file ->
            val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
            listOf("string", "plurals").flatMap { tag ->
                val nodes = root.getElementsByTagName(tag)
                (0 until nodes.length).map { nodes.item(it) as Element }
            }.filter { it.getAttribute("translatable") != "false" }.map { node ->
                val items = node.getElementsByTagName("item")
                val text = (0 until items.length).map { items.item(it) as Element }
                    .find { it.getAttribute("quantity") == "other" } ?: node
                node.getAttribute("name") to argument.findAll(text.textContent).map { it.value }.sorted().toList()
            }
        }.toMap()
    }

    @Test fun translationsKeepEveryStringAndArgument() {
        for (source in listOf("main", "assistant", "control")) {
            val english = strings(source, "values")
            for (directory in listOf("values-ko", "values-zh-rCN")) {
                assertEquals("$source/$directory", english, strings(source, directory))
            }
        }
    }

    @Test fun localizedExamplesOpenTheDestinationTheyShow() {
        for (language in listOf("en", "ko", "zh")) for (destination in Destination.entries) {
            val example = destination.example(language)
            assertEquals(example, destination, (parseCommand(example) as? Command.Launch)?.destination)
        }
        assertNull(parseCommand("카메라 열지 마"))
    }
}
