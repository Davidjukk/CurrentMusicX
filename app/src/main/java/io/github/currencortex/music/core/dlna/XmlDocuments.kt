package io.github.currencortex.music.core.dlna

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Small DOM helper layer used by SSDP description parsing and SOAP parsing.
 * Uses the JDK/Android built-in DOM parser so it works on devices and in plain JVM unit tests.
 */
internal object XmlDocuments {

    /** Parse [xml] with a namespace-aware, XXE-hardened builder. Throws on malformed input. */
    fun parse(xml: String): Document {
        // Strip a UTF-8 BOM: it is not legal before the XML prolog and some renderers emit it.
        val text = xml.removePrefix("\uFEFF")
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        // Not every parser (Android's Expat wrapper, plain JVM Xerces) knows every feature/attribute,
        // so each hardening step is best-effort and must never prevent parsing.
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        // Android's javax.xml.XMLConstants does not expose ACCESS_EXTERNAL_* constants, so use the
        // JAXP property URIs directly; parsers that do not know them are covered by the runCatching.
        runCatching { factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "") }
        runCatching { factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "") }
        runCatching { factory.isXIncludeAware = false }
        runCatching { factory.isExpandEntityReferences = false }
        val builder = factory.newDocumentBuilder()
        // Untrusted LAN devices must never make us fetch external entities/files.
        builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        return builder.parse(InputSource(StringReader(text)))
    }

    /** Element name without its namespace prefix; works with or without namespace awareness. */
    fun localName(node: Node): String = node.localName ?: node.nodeName?.substringAfter(':').orEmpty()

    /** Direct element children only, in document order. */
    fun childElements(parent: Node): List<Element> {
        val result = ArrayList<Element>()
        var current = parent.firstChild
        while (current != null) {
            if (current.nodeType == Node.ELEMENT_NODE) {
                result.add(current as Element)
            }
            current = current.nextSibling
        }
        return result
    }

    /** First direct child element with the given local name, or null. */
    fun child(parent: Node, name: String): Element? =
        childElements(parent).firstOrNull { localName(it) == name }

    /** All direct child elements with the given local name, in document order. */
    fun children(parent: Node, name: String): List<Element> =
        childElements(parent).filter { localName(it) == name }

    /** All descendant elements with the given local name, depth-first, root exclusive. */
    fun descendants(root: Node, name: String): List<Element> {
        val result = ArrayList<Element>()
        collectDescendants(root, name, result)
        return result
    }

    private fun collectDescendants(node: Node, name: String, out: MutableList<Element>) {
        var current = node.firstChild
        while (current != null) {
            if (current.nodeType == Node.ELEMENT_NODE) {
                val element = current as Element
                if (localName(element) == name) {
                    out.add(element)
                }
                collectDescendants(element, name, out)
            }
            current = current.nextSibling
        }
    }

    /** First descendant element with the given local name (depth-first, root exclusive), or null. */
    fun firstDescendant(root: Node, name: String): Element? {
        var current = root.firstChild
        while (current != null) {
            if (current.nodeType == Node.ELEMENT_NODE) {
                val element = current as Element
                if (localName(element) == name) {
                    return element
                }
                firstDescendant(element, name)?.let { return it }
            }
            current = current.nextSibling
        }
        return null
    }

    /** Escape the five XML predefined entities so arbitrary text can be embedded in element/attribute content. */
    fun escapeText(value: String): String {
        val builder = StringBuilder(value.length + 16)
        for (ch in value) {
            when (ch) {
                '&' -> builder.append("&amp;")
                '<' -> builder.append("&lt;")
                '>' -> builder.append("&gt;")
                '"' -> builder.append("&quot;")
                '\'' -> builder.append("&apos;")
                else -> builder.append(ch)
            }
        }
        return builder.toString()
    }
}
