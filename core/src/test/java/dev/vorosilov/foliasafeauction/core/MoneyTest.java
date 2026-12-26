package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.money.Money;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MoneyTest {

    @Test
    void parsesPlainDecimalsToMinorUnits() {
        assertEquals(OptionalLong.of(1_200), Money.parse("12"));
        assertEquals(OptionalLong.of(1_250), Money.parse("12.5"));
        assertEquals(OptionalLong.of(1_205), Money.parse("12.05"));
        assertEquals(OptionalLong.of(1), Money.parse("0.01"));
        assertEquals(OptionalLong.of(Money.MAX_AMOUNT), Money.parse("10000000000"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "0.00", "-5", "+5", "1.234", "1e3", "NaN", "abc", "1,5", " 5", "10000000000.01",
            "99999999999999999999"})
    void rejectsAnythingElse(String text) {
        assertTrue(Money.parse(text).isEmpty(), "should reject: '" + text + "'");
    }

    @Test
    void formatsWithTwoDecimals() {
        assertEquals("12.50", Money.format(1_250));
        assertEquals("0.05", Money.format(5));
        assertEquals("0.00", Money.format(0));
    }

    @Test
    void commissionRoundsDown() {
        assertEquals(49, Money.commission(1_999, 250));
        assertEquals(0, Money.commission(1_999, 0));
        assertEquals(1_999, Money.commission(1_999, 10_000));
    }
}
