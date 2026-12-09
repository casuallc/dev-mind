package com.devmind.knowledge.service;

import com.devmind.knowledge.model.KnowledgeItemApplicabilityEntity;

import java.math.BigInteger;
import java.util.List;
import java.util.Locale;

/**
 * CAP-119 FR-21：条目适用性明细的组合检索匹配。给定维度的若干行取「任一命中即命中」：
 * ALL 恒命中、EQ 精确、IN 逗号/分号分隔集合、RANGE 版本区间（含端点）、UNKNOWN 不命中；
 * 维度无行 = 未声明，不命中（未知不等于通用）。
 */
final class ApplicabilityMatcher {

    private ApplicabilityMatcher() {
    }

    /** rows 为同一维度的适用性明细；filter 为 trim 后的非空检索值。 */
    static boolean matches(List<KnowledgeItemApplicabilityEntity> rows, String filter) {
        if (rows == null || rows.isEmpty()) {
            return false;
        }
        for (KnowledgeItemApplicabilityEntity row : rows) {
            if (matchesRow(row, filter)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesRow(KnowledgeItemApplicabilityEntity row, String filter) {
        String operator = row.getOperator() == null ? ""
                : row.getOperator().trim().toUpperCase(Locale.ROOT);
        return switch (operator) {
            case KnowledgeItemApplicabilityEntity.OP_ALL -> true;
            case KnowledgeItemApplicabilityEntity.OP_EQ -> equalsValue(row.getValue(), filter);
            case KnowledgeItemApplicabilityEntity.OP_IN -> {
                String value = row.getValue();
                if (value == null) {
                    yield false;
                }
                for (String part : value.split("[,，;；\\s]+")) {
                    if (equalsValue(part, filter)) {
                        yield true;
                    }
                }
                yield false;
            }
            case KnowledgeItemApplicabilityEntity.OP_RANGE -> {
                String start = row.getStartValue();
                String end = row.getEndValue();
                yield start != null && end != null
                        && compareVersions(start, filter) <= 0
                        && compareVersions(filter, end) <= 0;
            }
            // UNKNOWN 与其余未知操作符一律不命中
            default -> false;
        };
    }

    private static boolean equalsValue(String value, String filter) {
        return value != null && value.trim().equalsIgnoreCase(filter.trim());
    }

    /**
     * 版本比较：按数字/非数字分段，数字段按数值比较（前导零不影响），非数字段
     * 按字典序；公共前缀相同时较短者更小（2.0 < 2.0.1）。空串视为最小值。
     */
    static int compareVersions(String a, String b) {
        List<String> ta = tokenize(a);
        List<String> tb = tokenize(b);
        int n = Math.max(ta.size(), tb.size());
        for (int i = 0; i < n; i++) {
            String x = i < ta.size() ? ta.get(i) : null;
            String y = i < tb.size() ? tb.get(i) : null;
            if (x == null) {
                return y == null ? 0 : -1;
            }
            if (y == null) {
                return 1;
            }
            int cmp = compareToken(x, y);
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private static List<String> tokenize(String version) {
        java.util.List<String> tokens = new java.util.ArrayList<>();
        if (version == null) {
            return tokens;
        }
        StringBuilder current = null;
        boolean digit = false;
        for (char c : version.trim().toCharArray()) {
            boolean isDigit = Character.isDigit(c);
            if (current == null) {
                current = new StringBuilder();
                digit = isDigit;
            } else if (isDigit != digit) {
                tokens.add(current.toString());
                current = new StringBuilder();
                digit = isDigit;
            }
            current.append(c);
        }
        if (current != null) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static int compareToken(String x, String y) {
        boolean xd = !x.isEmpty() && Character.isDigit(x.charAt(0));
        boolean yd = !y.isEmpty() && Character.isDigit(y.charAt(0));
        if (xd && yd) {
            try {
                return new BigInteger(x).compareTo(new BigInteger(y));
            } catch (NumberFormatException e) {
                return x.compareTo(y);
            }
        }
        if (xd != yd) {
            // 数字段排在字母段前（1.a < a.1），保证确定性即可
            return xd ? -1 : 1;
        }
        return x.compareTo(y);
    }
}
