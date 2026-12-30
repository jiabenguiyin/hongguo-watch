// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class WatchPressFeedbackTest {
    private val res = File("src/main/res")
    private val parser = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder()

    private fun File.elements(tag: String) = parser.parse(this).getElementsByTagName(tag).let { nodes ->
        List(nodes.length) { nodes.item(it) as Element }
    }

    @Test fun sharedFeedbackDoesNotStretchAnOvalAcrossDynamicViews() {
        for (name in listOf("bg_icon_borderless", "bg_watch_action_press")) {
            val shapes = res.resolve("drawable/$name.xml").elements("shape")
            assertFalse(name, shapes.any { it.getAttribute("android:shape") == "oval" })
        }
        val states = res.resolve("drawable/bg_watch_action_press.xml").elements("item")
        assertTrue(states.any { it.getAttribute("android:state_pressed") == "true" })
        assertEquals("@android:color/transparent", states.last().getAttribute("android:drawable"))
    }

    @Test fun roundedForegroundsMaskThePressInsideTheControl() {
        for (name in listOf("fg_watch_pill_press", "fg_watch_card_press")) {
            val layers = res.resolve("drawable/$name.xml").elements("item")
            assertTrue(name, layers.any { it.getAttribute("android:id") == "@android:id/mask" })
        }
    }

    @Test fun onlySquareTargetsUseTheFullSizeIconMask() {
        val styles = res.resolve("values").listFiles().orEmpty().filter { it.extension == "xml" }
            .flatMap { it.elements("style") }
            .associate { style ->
                val items = style.getElementsByTagName("item")
                style.getAttribute("name") to List(items.length) { items.item(it) as Element }
                    .associate { it.getAttribute("name") to it.textContent.trim() }
            }
        val layouts = res.resolve("layout").listFiles().orEmpty().filter { it.extension == "xml" }
        assertTrue(layouts.isNotEmpty())
        for (layout in layouts) for (view in layout.elements("*")) {
            val style = styles[view.getAttribute("style").removePrefix("@style/")]
            fun attr(name: String) = view.getAttribute("android:$name")
                .ifEmpty { style?.get("android:$name").orEmpty() }
            val background = attr("background")
            if (background != "@drawable/bg_icon_borderless" &&
                !background.endsWith("selectableItemBackgroundBorderless")
            ) continue
            val width = attr("layout_width")
            val label = "${layout.name} ${attr("id")} needs bounded feedback for a non-square target"
            assertEquals(label, width, attr("layout_height"))
            assertTrue(label, width.startsWith("@dimen/") || (width.removeSuffix("dp").toFloatOrNull() ?: 0f) > 0)
            assertTrue(label, (attr("layout_weight").toFloatOrNull() ?: 0f) == 0f)
        }
    }
}
