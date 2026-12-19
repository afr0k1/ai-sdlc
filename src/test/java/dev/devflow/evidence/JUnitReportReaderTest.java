package dev.devflow.evidence;

import java.util.Map;
import org.junit.jupiter.api.Test;

import static dev.devflow.evidence.JUnitReportReader.TestStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class JUnitReportReaderTest {
    @Test
    void rerunMarkersDoNotCountAsCleanPasses() {
        var result = JUnitReportReader.read("""
                <testsuite>
                  <testcase classname="C" name="flaky"><flakyFailure/></testcase>
                  <testcase classname="C" name="retry"><rerunError/><skipped/></testcase>
                  <testcase classname="C" name="failed"><flakyError/><failure/></testcase>
                  <testcase classname="C" name="rerunFailed"><rerunFailure/></testcase>
                </testsuite>
                """);
        assertEquals(JUnitReportReader.TestStatus.AMBIGUOUS, result.get("C#flaky"));
        assertEquals(JUnitReportReader.TestStatus.AMBIGUOUS, result.get("C#retry"));
        assertEquals(JUnitReportReader.TestStatus.FAILED, result.get("C#failed"));
        assertEquals(JUnitReportReader.TestStatus.AMBIGUOUS, result.get("C#rerunFailed"));
    }

    @Test
    void readsConventionalStatusesFromASingleSuite() {
        var results = JUnitReportReader.read("""
                <?xml version="1.0" encoding="UTF-8"?>
                <testsuite name="example" tests="4">
                  <testcase classname="OrderTest" name="passes" time="0.001"/>
                  <testcase classname="OrderTest" name="assertionFails"><failure/></testcase>
                  <testcase classname="OrderTest" name="throwsError"><error message="Oops"/></testcase>
                  <testcase classname="OrderTest" name="skipped"><skipped/></testcase>
                </testsuite>
                """);
        assertEquals(Map.of("OrderTest#passes", PASSED, "OrderTest#assertionFails", FAILED,
                "OrderTest#throwsError", FAILED, "OrderTest#skipped", SKIPPED), results);
    }

    @Test
    void treatsDuplicateFullyQualifiedNamesAsAmbiguousAcrossSuites() {
        var results = JUnitReportReader.read("""
                <testsuites>
                  <testsuite name="first">
                    <testcase classname="OrderTest" name="filter"/>
                    <testcase classname="CustomerTest" name="filter"/>
                    <testcase classname="OrderTest" name="sort"/>
                  </testsuite>
                  <testsuite name="second">
                    <testcase classname="OrderTest" name="filter"><failure/></testcase>
                    <testcase classname="OrderTest" name="sort"/>
                  </testsuite>
                </testsuites>
                """);
        assertEquals(Map.of("OrderTest#filter", AMBIGUOUS, "CustomerTest#filter", PASSED,
                "OrderTest#sort", AMBIGUOUS), results);
    }

    @Test
    void countsOnlyDirectOutcomeElements() {
        var results = JUnitReportReader.read("""
                <testsuites>
                  <testsuite>
                    <testcase classname="OrderTest" name="onlyDirectResults">
                      <metadata><failure/><error/><skipped/></metadata>
                      <system-out><![CDATA[<failure/>]]></system-out>
                    </testcase>
                  </testsuite>
                </testsuites>
                """);
        assertEquals(Map.of("OrderTest#onlyDirectResults", PASSED), results);
    }

    @Test
    void rejectsTestCasesWithoutADirectSuiteParent() {
        assertThrows(IllegalArgumentException.class, () -> JUnitReportReader.read("""
                <testsuites><testcase classname="Ignored" name="outsideSuite"/></testsuites>
                """));
        assertThrows(IllegalArgumentException.class, () -> JUnitReportReader.read("""
                <testsuite><metadata><testcase classname="Ignored" name="nested"/></metadata></testsuite>
                """));
    }

    @Test
    void rejectsMalformedXmlInsteadOfReturningPartialResults() {
        assertThrows(IllegalArgumentException.class, () -> JUnitReportReader.read("""
                <testsuite>
                  <testcase classname="OrderTest" name="valid"/>
                  <testcase classname="OrderTest" name="invalid">
                </testsuite>
                """));
    }

    @Test
    void rejectsEvenAnInternalDoctypeWithNoExternalReferences() {
        assertThrows(IllegalArgumentException.class, () -> JUnitReportReader.read("""
                <!DOCTYPE testsuite [<!ELEMENT testsuite EMPTY>]>
                <testsuite/>
                """));
    }

    @Test
    void rejectsAWellFormedReportAboveOneMillionCharacters() {
        String open = "<testsuite><system-out>";
        String close = "</system-out></testsuite>";
        String atLimit = open + "a".repeat(1_000_000 - open.length() - close.length()) + close;

        assertEquals(Map.of(), JUnitReportReader.read(atLimit));
        assertThrows(IllegalArgumentException.class, () -> JUnitReportReader.read(atLimit + " "));
    }
}
