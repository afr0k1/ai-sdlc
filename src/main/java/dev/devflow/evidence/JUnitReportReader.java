package dev.devflow.evidence;

import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** Reads a bounded JUnit XML report without resolving external resources. */
public final class JUnitReportReader {
    public enum TestStatus { PASSED, FAILED, SKIPPED, AMBIGUOUS }

    private enum Element { SUITES, SUITE, CASE, OTHER }

    private static final int MAX_XML_CHARS = 1_000_000;
    private static final int MAX_TEST_CASES = 10_000;
    private static final int MAX_DEPTH = 128;

    private JUnitReportReader() {}

    public static Map<String, TestStatus> read(String xml) {
        if (xml == null || xml.length() > MAX_XML_CHARS || xml.isBlank()) {
            throw new IllegalArgumentException("Expected a non-empty JUnit report of at most 1000000 characters");
        }
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setXMLResolver((publicId, systemId, baseUri, namespace) -> {
            throw new XMLStreamException("External resources are not allowed");
        });
        try {
            var reader = factory.createXMLStreamReader(new StringReader(xml));
            try {
                return scan(reader);
            } finally {
                reader.close();
            }
        } catch (XMLStreamException invalidXml) {
            // Parser errors can include the untrusted input or resource identifiers.
            throw new IllegalArgumentException("Invalid JUnit XML report");
        }
    }

    private static Map<String, TestStatus> scan(XMLStreamReader reader) throws XMLStreamException {
        var elements = new ArrayDeque<Element>();
        var results = new HashMap<String, TestStatus>();
        String caseId = null;
        TestStatus status = null;
        int cases = 0;
        boolean seenRoot = false;
        while (reader.hasNext()) {
            switch (reader.next()) {
                case XMLStreamConstants.DTD, XMLStreamConstants.ENTITY_REFERENCE ->
                        throw new IllegalArgumentException("DTD and custom entities are not allowed in JUnit reports");
                case XMLStreamConstants.START_ELEMENT -> {
                    Element parent = elements.peek();
                    Element element = classify(reader, parent);
                    if (parent == null) {
                        if (seenRoot) {
                            throw invalidStructure();
                        }
                        seenRoot = true;
                    }
                    if (elements.size() >= MAX_DEPTH) {
                        throw new IllegalArgumentException("JUnit report exceeds the XML depth limit");
                    }
                    elements.push(element);
                    if (element == Element.CASE) {
                        if (++cases > MAX_TEST_CASES) {
                            throw new IllegalArgumentException("JUnit report exceeds 10000 test cases");
                        }
                        String className = requiredAttribute(reader, "classname");
                        if (className.contains("#")) {
                            throw invalidStructure();
                        }
                        caseId = className + "#" + requiredAttribute(reader, "name");
                        status = TestStatus.PASSED;
                    } else if (parent == Element.CASE) {
                        switch (reader.getLocalName()) {
                            case "failure", "error" -> status = TestStatus.FAILED;
                            case "skipped" -> {
                                if (status == TestStatus.PASSED) {
                                    status = TestStatus.SKIPPED;
                                }
                            }
                            case "flakyFailure", "flakyError", "rerunFailure", "rerunError" -> {
                                if (status != TestStatus.FAILED) {
                                    status = TestStatus.AMBIGUOUS;
                                }
                            }
                            default -> { }
                        }
                    }
                }
                case XMLStreamConstants.END_ELEMENT -> {
                    if (elements.pop() == Element.CASE) {
                        results.merge(caseId, status, (first, duplicate) -> TestStatus.AMBIGUOUS);
                        caseId = null;
                        status = null;
                    }
                }
                case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA, XMLStreamConstants.SPACE -> {
                    if (elements.peek() != Element.OTHER && !reader.isWhiteSpace()) {
                        throw invalidStructure();
                    }
                }
                default -> { }
            }
        }
        if (!seenRoot || !elements.isEmpty()) {
            throw invalidStructure();
        }
        return Map.copyOf(results);
    }

    private static Element classify(XMLStreamReader reader, Element parent) {
        String tag = reader.getLocalName();
        if (parent == null && !tag.equals("testsuite") && !tag.equals("testsuites")) {
            throw invalidStructure();
        }
        if ((tag.equals("testsuites") || tag.equals("testsuite") || tag.equals("testcase")
                || (parent == Element.CASE && outcomeTag(tag)))
                && !unqualified(reader.getNamespaceURI())) {
            throw invalidStructure();
        }
        return switch (tag) {
            case "testsuites" -> {
                if (parent != null) {
                    throw invalidStructure();
                }
                yield Element.SUITES;
            }
            case "testsuite" -> {
                if (parent != null && parent != Element.SUITES && parent != Element.SUITE) {
                    throw invalidStructure();
                }
                yield Element.SUITE;
            }
            case "testcase" -> {
                if (parent != Element.SUITE) {
                    throw invalidStructure();
                }
                yield Element.CASE;
            }
            default -> Element.OTHER;
        };
    }

    private static boolean outcomeTag(String tag) {
        return switch (tag) {
            case "failure", "error", "skipped", "flakyFailure", "flakyError", "rerunFailure", "rerunError" -> true;
            default -> false;
        };
    }

    private static String requiredAttribute(XMLStreamReader reader, String name) {
        for (int i = 0; i < reader.getAttributeCount(); i++) {
            if (name.equals(reader.getAttributeLocalName(i)) && unqualified(reader.getAttributeNamespace(i))) {
                String value = reader.getAttributeValue(i);
                if (!value.isBlank()) {
                    return value;
                }
            }
        }
        throw new IllegalArgumentException("JUnit test case is missing its " + name + " attribute");
    }

    private static boolean unqualified(String uri) {
        return uri == null || uri.isEmpty();
    }

    private static IllegalArgumentException invalidStructure() {
        return new IllegalArgumentException("Invalid JUnit report structure");
    }
}
