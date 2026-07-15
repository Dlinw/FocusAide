package com.dlin.focusaide.publication

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.ext.DeclHandler
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.SAXParserFactory

internal object SecurePublicationXml {
    fun parse(bytes: ByteArray, description: String, allowDoctype: Boolean = false): Document {
        val inspectionView = bytes.inspectionText()
        if (ENTITY_DECLARATION.containsMatchIn(inspectionView)) {
            throw PublicationImportException("unsafe-xml", "The $description contains an unsafe entity declaration")
        }
        if (!allowDoctype && DOCTYPE.containsMatchIn(inspectionView)) {
            throw PublicationImportException("unsafe-xml", "The $description contains a disallowed document type")
        }

        try {
            preflightElementDepth(bytes, allowDoctype)
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isValidating = false
                isXIncludeAware = false
                isExpandEntityReferences = false
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", !allowDoctype)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
                setAttribute(JAXP_MAX_ELEMENT_DEPTH_PROPERTY, MAX_XML_ELEMENT_DEPTH + 1)
            }
            val builder = factory.newDocumentBuilder().apply {
                setEntityResolver { _, _ -> InputSource(StringReader("")) }
                setErrorHandler(
                    object : DefaultHandler() {
                        override fun error(exception: SAXParseException) = throw exception
                        override fun fatalError(exception: SAXParseException) = throw exception
                    },
                )
            }
            return builder.parse(ByteArrayInputStream(bytes))
        } catch (error: XmlDepthLimitExceededException) {
            throw PublicationImportException(
                "xml-depth-limit",
                "The $description exceeds the supported XML element nesting depth",
                error,
            )
        } catch (error: XmlEntityDeclarationException) {
            throw PublicationImportException(
                "unsafe-xml",
                "The $description contains an unsafe entity declaration",
                error,
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: PublicationImportException) {
            throw error
        } catch (error: Exception) {
            throw PublicationImportException("invalid-xml", "The $description is not valid XML", error)
        }
    }

    private fun preflightElementDepth(bytes: ByteArray, allowDoctype: Boolean) {
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            isXIncludeAware = false
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", !allowDoctype)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }
        val handler = ElementDepthHandler()
        val reader = factory.newSAXParser().xmlReader.apply {
            setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            setEntityResolver { _, _ -> InputSource(StringReader("")) }
            contentHandler = handler
            errorHandler = handler
            setProperty(DECLARATION_HANDLER_PROPERTY, handler)
            setProperty(JAXP_MAX_ELEMENT_DEPTH_PROPERTY, MAX_XML_ELEMENT_DEPTH + 1)
        }
        reader.parse(InputSource(ByteArrayInputStream(bytes)))
    }
}

private class ElementDepthHandler : DefaultHandler(), DeclHandler {
    private var depth = 0

    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
        depth += 1
        if (depth > MAX_XML_ELEMENT_DEPTH) throw XmlDepthLimitExceededException()
    }

    override fun endElement(uri: String?, localName: String?, qName: String?) {
        depth -= 1
    }

    override fun error(exception: SAXParseException) = throw exception

    override fun fatalError(exception: SAXParseException) = throw exception

    override fun internalEntityDecl(name: String?, value: String?) = throw XmlEntityDeclarationException()

    override fun externalEntityDecl(name: String?, publicId: String?, systemId: String?) =
        throw XmlEntityDeclarationException()

    override fun elementDecl(name: String?, model: String?) = Unit

    override fun attributeDecl(
        elementName: String?,
        attributeName: String?,
        type: String?,
        mode: String?,
        value: String?,
    ) = Unit
}

private class XmlDepthLimitExceededException : SAXException("XML element depth limit exceeded")
private class XmlEntityDeclarationException : SAXException("XML entity declarations are not supported")

internal fun Element.directChildren(localName: String): List<Element> = buildList {
    val nodes = childNodes
    for (index in 0 until nodes.length) {
        val node = nodes.item(index)
        if (node.nodeType == Node.ELEMENT_NODE && node.localNameOrNodeName() == localName) add(node as Element)
    }
}

internal fun Element.descendants(localName: String): List<Element> = buildList {
    val all = getElementsByTagNameNS("*", localName)
    for (index in 0 until all.length) add(all.item(index) as Element)
    if (isEmpty()) {
        val unqualified = getElementsByTagName(localName)
        for (index in 0 until unqualified.length) add(unqualified.item(index) as Element)
    }
}

private fun Node.localNameOrNodeName(): String = localName ?: nodeName.substringAfter(':')

private val ENTITY_DECLARATION = Regex("<!ENTITY\\s", RegexOption.IGNORE_CASE)
private val DOCTYPE = Regex("<!DOCTYPE\\s", RegexOption.IGNORE_CASE)
private const val DECLARATION_HANDLER_PROPERTY = "http://xml.org/sax/properties/declaration-handler"
private const val JAXP_MAX_ELEMENT_DEPTH_PROPERTY = "http://www.oracle.com/xml/jaxp/properties/maxElementDepth"
private const val MAX_XML_ELEMENT_DEPTH = 256

private fun ByteArray.inspectionText(): String = when {
    size >= 2 && this[0] == 0xFF.toByte() && this[1] == 0xFE.toByte() ->
        copyOfRange(2, size).toString(StandardCharsets.UTF_16LE)
    size >= 2 && this[0] == 0xFE.toByte() && this[1] == 0xFF.toByte() ->
        copyOfRange(2, size).toString(StandardCharsets.UTF_16BE)
    else -> toString(StandardCharsets.ISO_8859_1)
}
