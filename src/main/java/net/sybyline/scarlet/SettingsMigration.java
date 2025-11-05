package net.sybyline.scarlet;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import net.sybyline.scarlet.security.CredentialVault;

public final class SettingsMigration {

    private static final String[] KEYS = { "vrc_username", "vrc_password", "bot_token" };

    public static void migrateIfNeeded(Path settingsJson, CredentialVault vault) throws Exception {
        JsonObject root = JsonParser.parseReader(Files.newBufferedReader(settingsJson)).getAsJsonObject();
        boolean dirty = false;

        for (String k : KEYS) {
            JsonElement el = root.get(k);
            if (el != null && !el.getAsString().isBlank()) {
                String value = el.getAsString();
                vault.store(k, value);
                root.remove(k);
                dirty = true;
            }
        }
        if (dirty) {
            Files.write(settingsJson, new GsonBuilder().setPrettyPrinting()
                              .create().toJson(root).getBytes());
            System.out.println("[Scarlet] Migrated sensitive fields from settings.json → vault.");
        }
    }
}
