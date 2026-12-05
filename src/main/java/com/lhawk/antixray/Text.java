package com.lhawk.antixray;

import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Messages are written in MiniMessage. On Paper (and forks) they are parsed by the server's own MiniMessage;
 * on Spigot the common tags are turned into legacy colour codes and the rest is dropped.
 */
final class Text {

    private static final Pattern HEX = Pattern.compile("^#([0-9a-fA-F]{6})$");
    private static final Map<String, String> LEGACY = new HashMap<String, String>();

    static {
        String[][] codes = {
            {"black", "0"}, {"dark_blue", "1"}, {"dark_green", "2"}, {"dark_aqua", "3"}, {"dark_red", "4"},
            {"dark_purple", "5"}, {"gold", "6"}, {"gray", "7"}, {"grey", "7"}, {"dark_gray", "8"}, {"dark_grey", "8"},
            {"blue", "9"}, {"green", "a"}, {"aqua", "b"}, {"red", "c"}, {"light_purple", "d"}, {"yellow", "e"},
            {"white", "f"}, {"obfuscated", "k"}, {"bold", "l"}, {"b", "l"}, {"strikethrough", "m"}, {"st", "m"},
            {"underlined", "n"}, {"u", "n"}, {"italic", "o"}, {"i", "o"}, {"em", "o"}, {"reset", "r"}
        };
        for (String[] c : codes) LEGACY.put(c[0], c[1]);
    }

    private static volatile boolean initialised;
    private static Object miniMessage;
    private static Method deserialize;
    private static Method sendComponent;

    private Text() {
    }

    static String format(String template, String... pairs) {
        if (template == null) return "";
        String result = template;
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            result = result.replace("{" + pairs[i] + "}", pairs[i + 1] == null ? "" : pairs[i + 1]);
        }
        return result;
    }

    static void send(CommandSender sender, String message) {
        if (sender == null || message == null || message.isEmpty()) return;
        init();
        if (deserialize != null) {
            try {
                sendComponent.invoke(sender, deserialize.invoke(miniMessage, message));
                return;
            } catch (Throwable ignored) {
            }
        }
        sender.sendMessage(legacy(message));
    }

    private static synchronized void init() {
        if (initialised) return;
        initialised = true;
        try {
            Class<?> mm = Class.forName("net.kyori.adventure.text.minimessage.MiniMessage");
            Class<?> audience = Class.forName("net.kyori.adventure.audience.Audience");
            Class<?> component = Class.forName("net.kyori.adventure.text.Component");
            if (!audience.isAssignableFrom(CommandSender.class)) return;
            Object instance = mm.getMethod("miniMessage").invoke(null);
            Method parse;
            try {
                parse = mm.getMethod("deserialize", String.class);
            } catch (NoSuchMethodException e) {
                parse = mm.getMethod("deserialize", Object.class);
            }
            Method send = audience.getMethod("sendMessage", component);
            miniMessage = instance;
            sendComponent = send;
            deserialize = parse;
        } catch (Throwable ignored) {
            deserialize = null;
        }
    }

    /** MiniMessage to legacy section codes (Spigot fallback, console). Quoted tag arguments may hold tags. */
    static String legacy(String message) {
        StringBuilder out = new StringBuilder(message.length());
        int i = 0;
        while (i < message.length()) {
            char c = message.charAt(i);
            if (c != '<') {
                out.append(c);
                i++;
                continue;
            }
            int end = tagEnd(message, i);
            if (end < 0) {
                out.append(c);
                i++;
                continue;
            }
            out.append(legacyTag(message.substring(i + 1, end).trim()));
            i = end + 1;
        }
        return ChatColor.translateAlternateColorCodes('&', out.toString());
    }

    /** Index of the '>' closing the tag opened at {@code start}, skipping quoted arguments; -1 if none. */
    private static int tagEnd(String s, int start) {
        char quote = 0;
        for (int i = start + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '<') {
                return -1;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static String legacyTag(String inner) {
        if (inner.startsWith("/")) return "";
        String name = inner;
        if (name.startsWith("gradient:") || name.startsWith("color:") || name.startsWith("colour:")) {
            String[] parts = name.split(":");
            name = parts.length > 1 ? parts[1] : "";
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (LEGACY.containsKey(lower)) return ChatColor.COLOR_CHAR + LEGACY.get(lower);
        if (HEX.matcher(name).matches()) {
            StringBuilder hex = new StringBuilder().append(ChatColor.COLOR_CHAR).append('x');
            for (char ch : name.substring(1).toCharArray()) hex.append(ChatColor.COLOR_CHAR).append(ch);
            return hex.toString();
        }
        return "";
    }

    /** Text without any formatting, for the console log. */
    static String plain(String message) {
        return ChatColor.stripColor(legacy(message));
    }
}
