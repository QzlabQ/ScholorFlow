package org.scholarflow.processing.matching;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.HashSet;
import java.util.Set;

/** 用分数计算相似度，循环小数在比较阈值和排序时也不丢失精度。 */
record Similarity(BigInteger numerator, BigInteger denominator) implements Comparable<Similarity> {
    static final Similarity ZERO = ratio(0, 1);
    static final Similarity ONE = ratio(1, 1);

    static Similarity ratio(long n, long d) {
        return new Similarity(BigInteger.valueOf(n), BigInteger.valueOf(d));
    }

    Similarity plus(Similarity other) {
        return new Similarity(
                numerator.multiply(other.denominator).add(other.numerator.multiply(denominator)),
                denominator.multiply(other.denominator));
    }

    Similarity times(int n, int d) {
        return new Similarity(
                numerator.multiply(BigInteger.valueOf(n)),
                denominator.multiply(BigInteger.valueOf(d)));
    }

    @Override
    public int compareTo(Similarity other) {
        return numerator
                .multiply(other.denominator)
                .compareTo(other.numerator.multiply(denominator));
    }

    BigDecimal decimal() {
        return new BigDecimal(numerator)
                .divide(new BigDecimal(denominator), MathContext.DECIMAL128);
    }

    BigDecimal stored() {
        return new BigDecimal(numerator)
                .divide(new BigDecimal(denominator), 5, RoundingMode.HALF_UP);
    }

    static <T> Similarity jaccard(Set<T> a, Set<T> b) {
        if (a.isEmpty() || b.isEmpty()) return ZERO;
        long common = a.stream().filter(b::contains).count();
        return ratio(common, (long) a.size() + b.size() - common);
    }

    static Set<String> pairs(String text) {
        Set<String> result = new HashSet<>();
        int[] points = text.codePoints().toArray();
        if (points.length == 1) result.add(text);
        for (int i = 1; i < points.length; i++) result.add(new String(points, i - 1, 2));
        return result;
    }

    static Similarity title(String a, String b) {
        return jaccard(pairs(a), pairs(b)).plus(edit(a, b)).times(1, 2);
    }

    static Similarity edit(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return ZERO;
        if (a.equals(b)) return ONE;
        int[] x = a.codePoints().toArray();
        int[] y = b.codePoints().toArray();
        int[] row = new int[y.length + 1];
        for (int j = 0; j <= y.length; j++) row[j] = j;
        for (int i = 1; i <= x.length; i++) {
            int diagonal = row[0];
            row[0] = i;
            for (int j = 1; j <= y.length; j++) {
                int previous = row[j];
                int replace = diagonal + (x[i - 1] == y[j - 1] ? 0 : 1);
                row[j] = Math.min(replace, 1 + Math.min(previous, row[j - 1]));
                diagonal = previous;
            }
        }
        int length = Math.max(x.length, y.length);
        return ratio(length - row[y.length], length);
    }
}
