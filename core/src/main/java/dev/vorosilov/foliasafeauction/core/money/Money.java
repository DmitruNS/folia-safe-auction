package dev.vorosilov.foliasafeauction.core.money;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.OptionalLong;

/** Money is a {@code long} count of minor units (cents). Floating point never touches an amount. */
public final class Money {

    /** Largest single amount accepted from a player or admin (10 billion major units). */
    public static final long MAX_AMOUNT = 1_000_000_000_000L;
    private static final int SCALE = 2;
    private static final long UNITS = 100L;

    private Money() {
    }

    /**
     * Parses a plain decimal such as {@code 12}, {@code 12.5} or {@code 12.50} into minor units.
     * Rejects signs, exponents, more than two decimals, zero and anything above {@link #MAX_AMOUNT}.
     */
    public static OptionalLong parse(String text) {
        if (text == null || !text.matches("\\d{1,15}(\\.\\d{1,2})?")) {
            return OptionalLong.empty();
        }
        BigInteger minor = new BigDecimal(text).movePointRight(SCALE).toBigIntegerExact();
        if (minor.signum() <= 0 || minor.compareTo(BigInteger.valueOf(MAX_AMOUNT)) > 0) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(minor.longValueExact());
    }

    /** Formats minor units as {@code 12.50}. */
    public static String format(long minor) {
        long abs = Math.abs(minor);
        String sign = minor < 0 ? "-" : "";
        return sign + (abs / UNITS) + "." + String.format("%02d", abs % UNITS);
    }

    /** Commission in minor units, rounded down; {@code basisPoints} is 0..10000. */
    public static long commission(long price, int basisPoints) {
        return Math.multiplyExact(price, (long) basisPoints) / 10_000L;
    }
}
