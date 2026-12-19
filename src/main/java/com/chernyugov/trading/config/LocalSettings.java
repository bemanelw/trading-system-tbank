package com.chernyugov.trading.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class LocalSettings {
    private LocalSettings() {}

    public static String value(String key, String fallback) throws IOException {
        Path config = Path.of(".env");
        if (Files.isRegularFile(config)) {
            for (String line : Files.readAllLines(config)) {
                String setting = line.strip();
                if (setting.startsWith("\uFEFF")) {
                    setting = setting.substring(1).stripLeading();
                }
                int separator = setting.indexOf('=');
                if (separator < 0 || !setting.substring(0, separator).strip().equals(key)) {
                    continue;
                }
                String value = setting.substring(separator + 1).strip();
                if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                        || value.startsWith("'") && value.endsWith("'"))) {
                    value = value.substring(1, value.length() - 1).strip();
                }
                if (!value.isBlank()) {
                    return value;
                }
            }
        }
        String environmentValue = System.getenv(key);
        return environmentValue == null || environmentValue.isBlank() ? fallback : environmentValue.strip();
    }

    public static String required(String key) throws IOException {
        String value = value(key, null);
        if (value == null) {
            throw new IllegalArgumentException("Укажите " + key + " в .env");
        }
        return value;
    }
}
