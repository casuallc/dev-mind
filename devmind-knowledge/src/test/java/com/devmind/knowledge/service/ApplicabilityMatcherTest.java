package com.devmind.knowledge.service;

import com.devmind.knowledge.model.KnowledgeItemApplicabilityEntity;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CAP-119 FR-21：适用性组合检索匹配语义钉死（EQ/IN/RANGE/ALL/UNKNOWN 与版本比较）。 */
class ApplicabilityMatcherTest {

    @Test
    void emptyRowsNeverMatch() {
        assertFalse(ApplicabilityMatcher.matches(List.of(), "9.1"));
        assertFalse(ApplicabilityMatcher.matches(null, "9.1"));
    }

    @Test
    void eqMatchesCaseInsensitiveTrimmedValue() {
        assertTrue(ApplicabilityMatcher.matches(List.of(row("EQ", "ADMQ", null, null)), "admq"));
        assertTrue(ApplicabilityMatcher.matches(List.of(row("EQ", " ADMQ ", null, null)), "ADMQ"));
        assertFalse(ApplicabilityMatcher.matches(List.of(row("EQ", "ADMQ", null, null)), "ADMQ2"));
        assertFalse(ApplicabilityMatcher.matches(List.of(row("EQ", null, null, null)), "ADMQ"));
    }

    @Test
    void inMatchesAnyCommaOrSemicolonSeparatedValue() {
        KnowledgeItemApplicabilityEntity row = row("IN", "LINUX,WINDOWS", null, null);
        assertTrue(ApplicabilityMatcher.matches(List.of(row), "linux"));
        assertTrue(ApplicabilityMatcher.matches(List.of(row), "WINDOWS"));
        assertFalse(ApplicabilityMatcher.matches(List.of(row), "MACOS"));
        assertTrue(ApplicabilityMatcher.matches(List.of(row("IN", "LINUX，WINDOWS；MACOS", null, null)), "macos"));
    }

    @Test
    void rangeMatchesInclusiveVersionBounds() {
        KnowledgeItemApplicabilityEntity row = row("RANGE", null, "2.0", "3.0");
        assertTrue(ApplicabilityMatcher.matches(List.of(row), "2.0"));
        assertTrue(ApplicabilityMatcher.matches(List.of(row), "2.5"));
        assertTrue(ApplicabilityMatcher.matches(List.of(row), "3.0"));
        assertFalse(ApplicabilityMatcher.matches(List.of(row), "3.0.1"));
        assertFalse(ApplicabilityMatcher.matches(List.of(row), "1.9"));
    }

    @Test
    void rangeRequiresBothBounds() {
        assertFalse(ApplicabilityMatcher.matches(List.of(row("RANGE", null, "2.0", null)), "2.5"));
        assertFalse(ApplicabilityMatcher.matches(List.of(row("RANGE", null, null, "3.0")), "2.5"));
    }

    @Test
    void allAlwaysMatchesAndUnknownNeverMatches() {
        assertTrue(ApplicabilityMatcher.matches(List.of(row("ALL", null, null, null)), "anything"));
        assertFalse(ApplicabilityMatcher.matches(List.of(row("UNKNOWN", null, null, null)), "9.1"));
        assertFalse(ApplicabilityMatcher.matches(List.of(row("SOMETHING", "9.1", null, null)), "9.1"));
        assertFalse(ApplicabilityMatcher.matches(List.of(row(null, "9.1", null, null)), "9.1"));
    }

    @Test
    void anyRowMatchingWins() {
        assertTrue(ApplicabilityMatcher.matches(List.of(
                row("EQ", "ADMQ", null, null), row("RANGE", null, "2.0", "3.0")), "2.5"));
    }

    @Test
    void compareVersionsHandlesNumericSegments() {
        assertTrue(ApplicabilityMatcher.compareVersions("2.0", "2.0") == 0);
        assertTrue(ApplicabilityMatcher.compareVersions("2.0", "2.0.1") < 0);
        assertTrue(ApplicabilityMatcher.compareVersions("2.10", "2.9") > 0);
        assertTrue(ApplicabilityMatcher.compareVersions("02.0", "2.0") == 0);
        assertTrue(ApplicabilityMatcher.compareVersions("", "1") < 0);
        assertTrue(ApplicabilityMatcher.compareVersions("v2.0", "v2.0") == 0);
        assertTrue(ApplicabilityMatcher.compareVersions("2.beta", "2.alpha") > 0);
    }

    private static KnowledgeItemApplicabilityEntity row(String operator, String value,
                                                        String start, String end) {
        KnowledgeItemApplicabilityEntity row = new KnowledgeItemApplicabilityEntity();
        row.setItemRevisionId("r1");
        row.setDimension("VERSION");
        row.setOperator(operator);
        row.setValue(value);
        row.setStartValue(start);
        row.setEndValue(end);
        return row;
    }
}
