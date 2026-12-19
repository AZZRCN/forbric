package dev.toolkit.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** JSON patch set: small, human-readable, and independent of a world save. */
public final class PatchFile {

    public String mod = "toolkit";
    public int format = 1;
    public String created = Instant.now().toString();
    public List<PatchRecord> patches = new ArrayList<>();

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static PatchFile of(List<PatchRecord> patches) {
        PatchFile file = new PatchFile();
        file.patches = new ArrayList<>(patches);
        return file;
    }

    public void write(Path path) throws IOException {
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            GSON.toJson(this, writer);
        }
    }

    public static PatchFile read(Path path) throws IOException {
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            PatchFile file = GSON.fromJson(reader, PatchFile.class);
            if (file == null) {
                throw new IOException("empty patch file: " + path);
            }
            if (file.patches == null) {
                file.patches = new ArrayList<>();
            }
            // Gson creates objects without running field initialisers, so a field
            // absent from an older JSON file arrives as null. Normalise here so the
            // rest of the code never has to null-check these lists.
            for (PatchRecord record : file.patches) {
                if (record.path == null) {
                    record.path = new ArrayList<>();
                }
                if (record.afterApply == null) {
                    record.afterApply = new ArrayList<>();
                }
                if (record.rootKind == null) {
                    record.rootKind = "unknown";
                }
                if (record.rootId == null) {
                    record.rootId = "";
                }
                if (record.displayPath == null) {
                    record.displayPath = "";
                }
                if (record.valueType == null) {
                    record.valueType = "java.lang.String";
                }
                if (record.value == null) {
                    record.value = "";
                }
                if (record.beforeValue == null) {
                    record.beforeValue = "";
                }
                if (record.mechanism == null) {
                    record.mechanism = "";
                }
                if (record.persistRoute == null) {
                    record.persistRoute = "";
                }
                if (record.savedFormKind == null) {
                    record.savedFormKind = "";
                }
                if (record.savedFormPaths == null) {
                    record.savedFormPaths = new ArrayList<>();
                }
            }
            return file;
        } catch (JsonSyntaxException invalid) {
            throw new IOException("invalid patch JSON: " + invalid.getMessage(), invalid);
        }
    }
}
