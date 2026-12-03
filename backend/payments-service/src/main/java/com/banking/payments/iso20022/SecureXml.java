package com.banking.payments.iso20022;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The only way this package turns bytes into a DOM. DOCTYPE declarations are refused outright, which removes
 * external entities, external DTDs and entity-expansion attacks. Every message from outside the service must
 * pass through {@link #parse}.
 */
public final class SecureXml {
    private static final Pattern ISO_DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}(Z|[+-][0-9]{2}:[0-9]{2})?");
    private static final Pattern HAS_OFFSET = Pattern.compile(".*(Z|[+-][0-9]{2}:[0-9]{2})$");
    private static final Pattern AMOUNT = Pattern.compile("[0-9]{1,18}(\\.[0-9]{1,5})?");

    private SecureXml() {}

    private static DocumentBuilderFactory factory() {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            return factory;
        } catch (ParserConfigurationException | IllegalArgumentException unsupported) {
            // Fail closed: never fall back to a parser that could not be hardened.
            throw new IllegalStateException("XML parser cannot be configured securely", unsupported);
        }
    }

    public static Document parse(byte[] xml, int maxBytes) {
        if (xml == null || xml.length == 0) throw new Iso20022Exception("Empty message");
        if (xml.length > maxBytes) throw new Iso20022Exception("Message is too large");
        try {
            var builder = factory().newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> {
                throw new SAXException("External entities are not allowed");
            });
            builder.setErrorHandler(null);
            return builder.parse(new InputSource(new ByteArrayInputStream(xml)));
        } catch (SAXParseException malformed) {
            if (malformed.getMessage() != null && malformed.getMessage().contains("DOCTYPE")) {
                throw new Iso20022Exception("DOCTYPE declarations are not allowed", malformed);
            }
            throw new Iso20022Exception.NotWellFormed("Message is not well-formed XML", malformed);
        } catch (SAXException | IOException | ParserConfigurationException malformed) {
            throw new Iso20022Exception("Message could not be parsed", malformed);
        }
    }

    // ---- navigation helpers: every step is namespace-checked ----

    public static Element root(Document document, String namespace, String name) {
        Element root = document.getDocumentElement();
        if (!namespace.equals(root.getNamespaceURI()) || !name.equals(root.getLocalName())) {
            throw new Iso20022Exception("Unexpected message type; expected " + namespace);
        }
        return root;
    }

    public static List<Element> children(Element parent, String name) {
        var found = new ArrayList<Element>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && name.equals(element.getLocalName())
                    && Objects.equals(parent.getNamespaceURI(), element.getNamespaceURI())) {
                found.add(element);
            }
        }
        return found;
    }

    /** Walks a path of single child elements; returns null when any step is absent, rejects repeats. */
    public static Element optional(Element parent, String... path) {
        Element current = parent;
        for (String name : path) {
            var next = children(current, name);
            if (next.size() > 1) throw new Iso20022Exception("Repeated element " + name);
            if (next.isEmpty()) return null;
            current = next.getFirst();
        }
        return current;
    }

    public static Element required(Element parent, String... path) {
        Element element = optional(parent, path);
        if (element == null) throw new Iso20022Exception("Missing element " + String.join("/", path));
        return element;
    }

    public static String text(Element element) {
        for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element) throw new Iso20022Exception("Unexpected structure in " + element.getLocalName());
        }
        return element.getTextContent().trim();
    }

    public static String requiredText(Element parent, String... path) {
        String value = text(required(parent, path));
        if (value.isEmpty()) throw new Iso20022Exception("Empty element " + String.join("/", path));
        return value;
    }

    public static String optionalText(Element parent, String... path) {
        Element element = optional(parent, path);
        return element == null ? null : text(element);
    }

    /** Returns the yyyy-MM-dd part of an ISODate. */
    public static LocalDate isoDate(String value, String field) {
        if (value == null || !ISO_DATE.matcher(value).matches()) throw new Iso20022Exception("Invalid date in " + field);
        try {
            return LocalDate.parse(value.substring(0, 10));
        } catch (DateTimeException invalid) {
            throw new Iso20022Exception("Invalid date in " + field, invalid);
        }
    }

    public static void isoDateTime(String value, String field) {
        try {
            if (HAS_OFFSET.matcher(value).matches()) OffsetDateTime.parse(value);
            else LocalDateTime.parse(value);
        } catch (DateTimeException invalid) {
            throw new Iso20022Exception("Invalid date-time in " + field, invalid);
        }
    }

    /** ISO ActiveCurrencyAndAmount in AUD, positive, at most two decimals. */
    public static long audMinor(Element amount, long maxMinor, String field) {
        if (!"AUD".equals(amount.getAttribute("Ccy"))) throw new Iso20022Exception("Only AUD is supported in " + field);
        String text = text(amount);
        if (!AMOUNT.matcher(text).matches()) throw new Iso20022Exception("Invalid amount in " + field);
        try {
            long minor = new BigDecimal(text).movePointRight(2).longValueExact();
            if (minor < 1 || minor > maxMinor) throw new ArithmeticException();
            return minor;
        } catch (ArithmeticException outOfRange) {
            throw new Iso20022Exception("Amount out of range or has more than two decimals in " + field, outOfRange);
        }
    }

    public static String major(long minor) {
        return BigDecimal.valueOf(minor, 2).toPlainString();
    }

    public static byte[] utf8(String xml) {
        return xml.getBytes(StandardCharsets.UTF_8);
    }
}
