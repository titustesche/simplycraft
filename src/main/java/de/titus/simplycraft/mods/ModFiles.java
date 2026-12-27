package de.titus.simplycraft.mods;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * SHA-1 (to look mods up on Modrinth) and metadata of mod jars. Both are cached as long as
 * size and modification time of the file stay the same, so listing a big mods folder stays cheap.
 */
@Component
public class ModFiles {

    public record Details(String sha1, ModMetadata metadata) {
    }

    private record Entry(long size, long modified, Details details) {
    }

    private final ObjectMapper mapper;
    private final Map<Path, Entry> cache = new ConcurrentHashMap<>();

    public ModFiles(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public Details details(Path file) {
        Path key = file.toAbsolutePath().normalize();
        try {
            long size = Files.size(key);
            long modified = Files.getLastModifiedTime(key).toMillis();
            Entry cached = cache.get(key);
            if (cached != null && cached.size() == size && cached.modified() == modified) return cached.details();
            Details details = new Details(sha1(key), metadata(key));
            cache.put(key, new Entry(size, modified, details));
            return details;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String sha1(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) digest.update(buffer, 0, read);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Metadata of a mod jar, null for anything that is not a (readable) mod */
    public ModMetadata metadata(Path jar) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry;
            if ((entry = zip.getEntry("fabric.mod.json")) != null) {
                Map<?, ?> json = mapper.readValue(read(zip, entry), Map.class);
                return new ModMetadata(string(json.get("id")), string(json.get("name")), string(json.get("version")), "fabric");
            }
            if ((entry = zip.getEntry("quilt.mod.json")) != null) {
                Map<?, ?> json = mapper.readValue(read(zip, entry), Map.class);
                Map<?, ?> loader = json.get("quilt_loader") instanceof Map<?, ?> m ? m : Map.of();
                Map<?, ?> meta = loader.get("metadata") instanceof Map<?, ?> m ? m : Map.of();
                return new ModMetadata(string(loader.get("id")), string(meta.get("name")), string(loader.get("version")), "quilt");
            }
            if ((entry = zip.getEntry("META-INF/neoforge.mods.toml")) != null) return toml(zip, entry, "neoforge");
            if ((entry = zip.getEntry("META-INF/mods.toml")) != null) return toml(zip, entry, "forge");
            return null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Reads the first [[mods]] entry. Placeholders like ${file.jarVersion} come from the manifest. */
    private static ModMetadata toml(ZipFile zip, ZipEntry entry, String loader) throws IOException {
        String text = read(zip, entry);
        int mods = text.indexOf("[[mods]]");
        String section = mods >= 0 ? text.substring(mods) : text;
        int next = section.indexOf("[[", 2);
        if (next > 0) section = section.substring(0, next);

        String version = tomlValue(section, "version");
        if (version != null && version.contains("${")) {
            ZipEntry manifest = zip.getEntry("META-INF/MANIFEST.MF");
            version = null;
            if (manifest != null) {
                try (InputStream in = zip.getInputStream(manifest)) {
                    version = new Manifest(in).getMainAttributes().getValue("Implementation-Version");
                }
            }
        }
        return new ModMetadata(tomlValue(section, "modId"), tomlValue(section, "displayName"), version, loader);
    }

    private static String tomlValue(String section, String key) {
        Matcher m = Pattern.compile("(?m)^\\s*" + key + "\\s*=\\s*[\"']([^\"'\\n]*)[\"']").matcher(section);
        return m.find() && !m.group(1).isBlank() ? m.group(1) : null;
    }

    private static String read(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream in = zip.getInputStream(entry)) {
            return new String(in.readNBytes(1024 * 1024), StandardCharsets.UTF_8);
        }
    }

    private static String string(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }
}
