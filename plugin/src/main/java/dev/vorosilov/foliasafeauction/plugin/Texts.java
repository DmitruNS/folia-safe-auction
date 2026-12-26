package dev.vorosilov.foliasafeauction.plugin;

import dev.vorosilov.foliasafeauction.core.money.Money;
import dev.vorosilov.foliasafeauction.core.text.Messages;
import java.util.HashMap;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;

/** Turns message keys into Adventure components. Plain placeholder values are escaped, so players cannot inject tags. */
final class Texts {

    private static final MiniMessage MINI = MiniMessage.miniMessage();

    private final Messages messages;
    private final String currency;

    Texts(Messages messages, String currency) {
        this.messages = messages;
        this.currency = currency;
    }

    String money(long minor) {
        return Money.format(minor) + " " + currency;
    }

    Component render(String key, Map<String, String> plain) {
        return render(key, plain, Map.of());
    }

    Component render(String key) {
        return render(key, Map.of(), Map.of());
    }

    /** {@code components} are substituted as live components (for example an item with its hover). */
    Component render(String key, Map<String, String> plain, Map<String, Component> components) {
        Map<String, String> values = new HashMap<>();
        plain.forEach((name, value) -> values.put(name, MINI.escapeTags(value)));
        TagResolver.Builder resolvers = TagResolver.builder();
        components.forEach((name, component) -> {
            values.put(name, "<c_" + name + ">");
            resolvers.resolver(Placeholder.component("c_" + name, component));
        });
        Component prefix = MINI.deserialize(messages.raw("prefix"));
        return prefix.append(MINI.deserialize(messages.format(key, values), resolvers.build()));
    }

    /** Same as {@link #render} but without the prefix, for list lines. */
    Component renderLine(String key, Map<String, String> plain, Map<String, Component> components) {
        Map<String, String> values = new HashMap<>();
        plain.forEach((name, value) -> values.put(name, MINI.escapeTags(value)));
        TagResolver.Builder resolvers = TagResolver.builder();
        components.forEach((name, component) -> {
            values.put(name, "<c_" + name + ">");
            resolvers.resolver(Placeholder.component("c_" + name, component));
        });
        return MINI.deserialize(messages.format(key, values), resolvers.build());
    }

    static String duration(long seconds) {
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        if (hours > 0) {
            return hours + "h " + String.format("%02d", minutes) + "m";
        }
        return minutes > 0 ? minutes + "m" : seconds + "s";
    }
}
