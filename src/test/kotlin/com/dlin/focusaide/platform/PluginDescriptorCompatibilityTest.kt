package com.dlin.focusaide.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

class PluginDescriptorCompatibilityTest {
    @Test
    fun `declares optional JCEF plugin dependency for 2026 2`() {
        val descriptor = requireNotNull(javaClass.getResourceAsStream("/META-INF/plugin.xml"))
        val document = descriptor.use {
            DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it)
        }

        val jcefDependency = (0 until document.getElementsByTagName("depends").length)
            .map { document.getElementsByTagName("depends").item(it) }
            .filterIsInstance<Element>()
            .firstOrNull { it.textContent.trim() == "com.intellij.modules.jcef" }

        assertNotNull("JCEF must be an optional plugin dependency", jcefDependency)
        assertEquals("true", jcefDependency?.getAttribute("optional"))
    }
}
