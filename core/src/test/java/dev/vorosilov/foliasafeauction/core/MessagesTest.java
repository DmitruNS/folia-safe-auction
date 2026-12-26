package dev.vorosilov.foliasafeauction.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vorosilov.foliasafeauction.core.text.Messages;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Test 10: texts survive loading byte for byte. */
class MessagesTest {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{[a-z_]+}");

    private static Messages bundled(String resource) throws IOException {
        try (InputStream in = MessagesTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertTrue(in != null, "missing resource " + resource);
            return Messages.load(in);
        }
    }

    @Test
    void cyrillicAndSerbianLatinLoadWithoutCorruption() throws IOException {
        Messages messages = bundled("messages_unicode_fixture.yml");

        assertEquals("[Аукцион] ", messages.raw("prefix"));
        assertEquals("АБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯ абвгдеёжзийклмнопрстуфхцчшщъыьэюя", messages.raw("ru.alphabet"));
        assertEquals("č ć š ž đ Č Ć Š Ž Đ", messages.raw("sr.letters"));
        assertEquals("Привет, Миша! Баланс: 12.50 монет",
                messages.format("ru.greeting", Map.of("player", "Миша", "amount", "12.50 монет")));
        assertEquals("Dobrodošli, Đorđe! Šećer, čaj, žaba, đak.",
                messages.format("sr.greeting", Map.of("player", "Đorđe")));
        assertEquals("Ђорђе: Ђорђе купио «Мач» за 5 ✓", messages.format("mixed.line", Map.of("player", "Ђорђе", "amount", "5")));
        for (String key : messages.keys()) {
            assertFalse(messages.raw(key).contains("\uFFFD"), "replacement character in " + key);
        }
    }

    @Test
    void fileOnDiskIsReadAsUtf8WhateverThePlatformDefaultIs(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("messages.yml");
        Files.writeString(file, "sr:\n  line: \"Čuvajte šumu, đaci\"\nru:\n  line: \"Ёжик в тумане\"\n", StandardCharsets.UTF_8);

        Messages messages = Messages.load(file);

        assertEquals("Čuvajte šumu, đaci", messages.raw("sr.line"));
        assertEquals("Ёжик в тумане", messages.raw("ru.line"));
        // The same bytes decoded with a legacy charset would differ, so this proves the loader is explicit.
        assertFalse(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1).contains("Čuvajte"));
    }

    @Test
    void missingKeysAreVisibleAndFallbackFillsGaps() {
        Messages partial = Messages.load(new java.io.ByteArrayInputStream("a: \"один\"\n".getBytes(StandardCharsets.UTF_8)));
        Messages defaults = Messages.load(new java.io.ByteArrayInputStream("a: one\nb: two\n".getBytes(StandardCharsets.UTF_8)));

        Messages merged = partial.withFallback(defaults);

        assertEquals("один", merged.raw("a"));
        assertEquals("two", merged.raw("b"));
        assertTrue(merged.raw("nope").contains("nope"));
    }

    @Test
    void unknownPlaceholdersAreLeftAloneAndDollarSignsAreSafe() {
        Messages messages = Messages.load(new java.io.ByteArrayInputStream("m: \"{a} {b}\"\n".getBytes(StandardCharsets.UTF_8)));
        assertEquals("$1 {b}", messages.format("m", Map.of("a", "$1")));
    }

    @Test
    void everyShippedLanguageHasTheSameKeysAndPlaceholdersAsEnglish() throws IOException {
        Messages english = bundled("messages.yml");
        for (String file : new String[] {"lang/messages_ru.yml", "lang/messages_sr.yml"}) {
            Messages translated = bundled(file);
            assertEquals(new TreeSet<>(english.keys()), new TreeSet<>(translated.keys()), "keys of " + file);
            for (String key : english.keys()) {
                assertEquals(placeholders(english.raw(key)), placeholders(translated.raw(key)),
                        "placeholders of " + key + " in " + file);
                assertFalse(translated.raw(key).contains("\uFFFD"));
            }
        }
        assertTrue(bundled("lang/messages_ru.yml").raw("auction.empty").matches(".*[А-Яа-я].*"));
        Messages serbianMessages = bundled("lang/messages_sr.yml");
        String serbian = serbianMessages.keys().stream().map(serbianMessages::raw).collect(Collectors.joining());
        for (char letter : new char[] {'č', 'š', 'ž', 'ć'}) {
            assertTrue(serbian.indexOf(letter) >= 0, "shipped Serbian text should use " + letter);
        }
    }

    private static Set<String> placeholders(String text) {
        Set<String> found = new TreeSet<>();
        Matcher m = PLACEHOLDER.matcher(text);
        while (m.find()) {
            found.add(m.group());
        }
        return found;
    }
}
