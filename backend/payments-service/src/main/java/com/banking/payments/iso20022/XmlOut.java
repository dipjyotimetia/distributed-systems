package com.banking.payments.iso20022;

import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Minimal indented XML writer over StAX; the writer escapes all text and attribute values. */
final class XmlOut {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final XMLStreamWriter writer;
    private int depth;
    private boolean hasChildren;

    XmlOut(String namespace, String root) {
        try {
            writer = XMLOutputFactory.newFactory().createXMLStreamWriter(bytes, StandardCharsets.UTF_8.name());
            writer.writeStartDocument("UTF-8", "1.0");
            writer.writeCharacters("\n");
            writer.writeStartElement(root);
            writer.writeDefaultNamespace(namespace);
            hasChildren = false;
            depth = 1;
        } catch (XMLStreamException failure) {
            throw new IllegalStateException(failure);
        }
    }

    XmlOut open(String name) {
        try {
            indent();
            writer.writeStartElement(name);
            depth++;
            hasChildren = false;
            return this;
        } catch (XMLStreamException failure) {
            throw new IllegalStateException(failure);
        }
    }

    XmlOut close() {
        try {
            depth--;
            if (hasChildren) indent();
            writer.writeEndElement();
            hasChildren = true;
            return this;
        } catch (XMLStreamException failure) {
            throw new IllegalStateException(failure);
        }
    }

    XmlOut text(String name, String value) {
        return text(name, value, null, null);
    }

    XmlOut text(String name, String value, String attribute, String attributeValue) {
        try {
            indent();
            writer.writeStartElement(name);
            if (attribute != null) writer.writeAttribute(attribute, attributeValue);
            writer.writeCharacters(value);
            writer.writeEndElement();
            hasChildren = true;
            return this;
        } catch (XMLStreamException failure) {
            throw new IllegalStateException(failure);
        }
    }

    byte[] finish() {
        try {
            depth--;
            if (hasChildren) indent();
            writer.writeEndElement();
            writer.writeCharacters("\n");
            writer.writeEndDocument();
            writer.close();
            return bytes.toByteArray();
        } catch (XMLStreamException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private void indent() throws XMLStreamException {
        writer.writeCharacters("\n" + "  ".repeat(depth));
        hasChildren = true;
    }
}
