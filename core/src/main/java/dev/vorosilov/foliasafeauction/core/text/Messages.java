package dev.vorosilov.foliasafeauction.core.text;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Player-facing texts from a YAML file. Always read as UTF-8, independent of the platform default, so
 * Cyrillic and Serbian Latin letters (č ć š ž đ) survive unchanged. Nested keys are flattened to dotted keys
 * ({@code pay.sent}); {@code {name}} placeholders are substituted by {@link #format}.
 */
public final class Messages {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-z_]+)}");

    private final Map<String, String> texts;

    private Messages(Map<String, String> texts) {
        this.texts = Map.copyOf(texts);
    }

    public static Messages load(InputStream in) {
        return load(new InputStreamReader(in, StandardCharsets.UTF_8));
    }

    public static Messages load(Path file) {
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
    }

    private static Messages load(Reader reader) {
        Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
        Map<String, String> flat = new LinkedHashMap<>();
        if (root instanceof Map<?, ?> map) {
            flatten("", map, flat);
        }
        return new Messages(flat);
    }

    private static void flatten(String prefix, Map<?, ?> map, Map<String, String> out) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = prefix.isEmpty() ? String.valueOf(entry.getKey()) : prefix + "." + entry.getKey();
            if (entry.getValue() instanceof Map<?, ?> nested) {
                flatten(key, nested, out);
            } else if (entry.getValue() != null) {
                out.put(key, String.valueOf(entry.getValue()));
            }
        }
    }

    /** Keys missing here are taken from {@code fallback}, so a partial translation still works. */
    public Messages withFallback(Messages fallback) {
        Map<String, String> merged = new LinkedHashMap<>(fallback.texts);
        merged.putAll(texts);
        return new Messages(merged);
    }

    public Set<String> keys() {
        return texts.keySet();
    }

    public String raw(String key) {
        String text = texts.get(key);
        return text != null ? text : "<missing message: " + key + ">";
    }

    public String format(String key, Map<String, String> placeholders) {
        Matcher matcher = PLACEHOLDER.matcher(raw(key));
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value = placeholders.get(matcher.group(1));
            matcher.appendReplacement(out, Matcher.quoteReplacement(value != null ? value : matcher.group()));
        }
        matcher.appendTail(out);
        return out.toString();
    }
}
