package de.titus.simplycraft.importer;

import de.titus.simplycraft.mods.ModFiles;
import de.titus.simplycraft.mods.ModMetadata;
import de.titus.simplycraft.server.ServerService;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Looks at an existing server folder and works out how to run it: loader, Minecraft version,
 * which file starts it (server jar, Fabric/Quilt launcher, Forge/NeoForge argument file), port and EULA.
 */
@Component
public class ServerDetector {

    /**
     * @param launchFile       jar or Forge/NeoForge argument file that starts the server, null if none was found
     * @param startCommand     start command when the server does not start with a plain server.jar, otherwise null
     * @param mods             number of mod files in mods/
     * @param sources          where loader, gameVersion, launchFile, port and eulaAccepted were found (German, for the user)
     * @param launchCandidates every file in the folder that could start the server, to choose from
     */
    public record Detection(String loader, String gameVersion, String launchFile, String startCommand, Integer port,
                            boolean eulaAccepted, int mods, Map<String, String> sources, List<String> launchCandidates) {
    }

    private static final List<String> START_SCRIPTS = List.of("start.sh", "run.sh", "start.bat", "run.bat", "start.command", "startserver.sh", "ServerStart.sh");
    private static final Pattern SCRIPT_JAR = Pattern.compile("-jar\\s+\"?([^\"\\s]+\\.jar)\"?", Pattern.CASE_INSENSITIVE);
    private static final Pattern FABRIC_LAUNCHER = Pattern.compile("^fabric-server-mc\\.(.+?)-loader\\..*\\.jar$");
    private static final Pattern OLD_FORGE = Pattern.compile("^forge-(1\\.[0-9.]+)-.*\\.jar$");
    private static final Pattern PLUGIN_SERVER = Pattern.compile("^(paper|purpur|spigot|craftbukkit|folia)-(\\d[0-9.]*\\d)(?:[-.].*)?\\.jar$");
    private static final Pattern VANILLA = Pattern.compile("^minecraft_server\\.(.+)\\.jar$");
    private static final Pattern LOG_VERSION = Pattern.compile("Starting minecraft server version (\\S+)");
    private static final Pattern GAME_VERSION = Pattern.compile("(?m)^game-version=(\\S+)");

    private final ModFiles modFiles;
    private final ObjectMapper mapper;

    public ServerDetector(ModFiles modFiles, ObjectMapper mapper) {
        this.modFiles = modFiles;
        this.mapper = mapper;
    }

    /** Whether dir looks like a Minecraft server at all */
    public static boolean looksLikeServer(Path dir) {
        return Files.isRegularFile(dir.resolve("server.properties"))
                || Files.isRegularFile(dir.resolve(ServerService.CONFIG_FILE))
                || Files.isDirectory(dir.resolve("world"))
                || Files.isDirectory(dir.resolve("mods"))
                || !rootJars(dir).isEmpty();
    }

    public Detection detect(Path dir) {
        Map<String, String> sources = new LinkedHashMap<>();
        String loader = null;
        String version = null;
        String launch;

        Path argsFile = forgeArgsFile(dir);
        if (argsFile != null) {
            // Forge 1.17+ and NeoForge start via an argument file instead of a jar
            String rel = dir.relativize(argsFile).toString().replace('\\', '/');
            String folder = argsFile.getParent().getFileName().toString();
            loader = rel.contains("/neoforged/") ? "neoforge" : "forge";
            version = rel.contains("/neoforged/neoforge/") ? neoForgeGameVersion(folder) : before(folder, '-');
            launch = rel;
            sources.put("loader", "Installation unter libraries/");
            if (version != null) sources.put("gameVersion", "Version der " + (loader.equals("forge") ? "Forge" : "NeoForge") + "-Installation");
            sources.put("launchFile", "Argumentdatei der Installation");
        } else {
            String script = scriptJar(dir);
            launch = script != null ? script : launchJar(dir);
            if (launch != null) {
                sources.put("launchFile", script != null ? "Startskript" : "Dateiname");
                String name = launch.toLowerCase(Locale.ROOT);
                Matcher m;
                if ((m = FABRIC_LAUNCHER.matcher(name)).matches()) {
                    loader = "fabric";
                    version = m.group(1);
                } else if (name.equals("fabric-server-launch.jar")) {
                    loader = "fabric";
                } else if (name.equals("quilt-server-launch.jar")) {
                    loader = "quilt";
                } else if ((m = OLD_FORGE.matcher(name)).matches()) {
                    loader = "forge";
                    version = m.group(1);
                } else if ((m = PLUGIN_SERVER.matcher(name)).matches()) {
                    loader = m.group(1).equals("craftbukkit") ? "bukkit" : m.group(1);
                    version = m.group(2);
                } else if ((m = VANILLA.matcher(name)).matches()) {
                    loader = "vanilla";
                    version = m.group(1);
                }
                if (loader != null) sources.put("loader", "Name der Startdatei");
                if (version != null) sources.put("gameVersion", "Name der Startdatei");
                if (version == null && (version = jarGameVersion(dir.resolve(launch))) != null) {
                    sources.put("gameVersion", "Versionsangabe in " + launch);
                }
                if (version == null && ("fabric".equals(loader) || "quilt".equals(loader))) {
                    String serverJar = property(dir.resolve("fabric-server-launcher.properties"), "serverJar", ServerService.JAR_FILE);
                    if ((version = jarGameVersion(dir.resolve(serverJar))) != null) sources.put("gameVersion", "Versionsangabe in " + serverJar);
                }
            }
        }

        if (loader == null) {
            if (Files.isDirectory(dir.resolve("libraries/org/quiltmc"))) loader = "quilt";
            else if (Files.isDirectory(dir.resolve(".fabric")) || Files.isDirectory(dir.resolve("libraries/net/fabricmc"))) loader = "fabric";
            if (loader != null) sources.put("loader", "Ordnerstruktur");
        }
        List<Path> mods = modFiles(dir);
        if (loader == null && (loader = loaderOfMods(mods)) != null) sources.put("loader", "Mods im mods-Ordner");
        if (loader == null && version != null) {
            loader = "vanilla";
            sources.put("loader", "keine Mod-Loader-Spuren");
        }
        if (loader == null && launch != null && jarGameVersion(dir.resolve(launch)) != null) {
            loader = "vanilla";
            sources.put("loader", "keine Mod-Loader-Spuren");
        }

        if (version == null && (version = bundledVersion(dir)) != null) sources.put("gameVersion", "entpackte Serverdateien");
        if (version == null && (version = logVersion(dir)) != null) sources.put("gameVersion", "logs/latest.log");

        Integer port = port(dir);
        if (port != null) sources.put("port", "server.properties");
        boolean eula = eulaAccepted(dir);
        if (eula) sources.put("eulaAccepted", "eula.txt");

        return new Detection(loader, version, launch, startCommand(dir, launch), port, eula, mods.size(), sources, launchCandidates(dir));
    }

    /**
     * Start command for launchFile: null for server.jar (the default command), "-jar" for other
     * jars, an argument file (Forge/NeoForge) is passed with "@" together with user_jvm_args.txt.
     */
    public static String startCommand(Path dir, String launchFile) {
        if (launchFile == null || launchFile.equals(ServerService.JAR_FILE)) return null;
        if (launchFile.contains("\"") || launchFile.contains("'")) return null;
        String file = launchFile.contains(" ") ? "\"" + launchFile + "\"" : launchFile;
        if (launchFile.toLowerCase(Locale.ROOT).endsWith(".txt")) {
            return "{java} " + (Files.isRegularFile(dir.resolve("user_jvm_args.txt")) ? "@user_jvm_args.txt " : "")
                    + "-Xms{xms} -Xmx{xmx} @" + file + " nogui";
        }
        return "{java} -Xms{xms} -Xmx{xmx} -jar " + file + " nogui";
    }

    /** Every jar in the folder and every Forge/NeoForge argument file, most likely first */
    public static List<String> launchCandidates(Path dir) {
        List<String> candidates = new ArrayList<>();
        Path args = forgeArgsFile(dir);
        if (args != null) candidates.add(dir.relativize(args).toString().replace('\\', '/'));
        String script = scriptJar(dir);
        if (script != null) candidates.add(script);
        String jar = launchJar(dir);
        if (jar != null && !candidates.contains(jar)) candidates.add(jar);
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(Files::isRegularFile)
                    .map(f -> f.getFileName().toString())
                    .filter(n -> n.toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted()
                    .filter(n -> !candidates.contains(n))
                    .forEach(candidates::add);
        } catch (IOException ignored) {
        }
        return candidates;
    }

    // --- launch file ---------------------------------------------------------------------

    /** unix_args.txt of the newest Forge/NeoForge installation below libraries/ */
    private static Path forgeArgsFile(Path dir) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        for (String base : List.of("libraries/net/neoforged/neoforge", "libraries/net/neoforged/forge", "libraries/net/minecraftforge/forge")) {
            Path folder = dir.resolve(base);
            if (!Files.isDirectory(folder)) continue;
            try (Stream<Path> versions = Files.list(folder)) {
                Path found = versions
                        .filter(Files::isDirectory)
                        .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                        .map(v -> v.resolve(windows ? "win_args.txt" : "unix_args.txt"))
                        .filter(Files::isRegularFile)
                        .findFirst().orElse(null);
                if (found != null) return found;
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    /** The jar a start script (start.sh, run.bat, ...) runs */
    private static String scriptJar(Path dir) {
        List<String> jars = rootJars(dir);
        if (jars.isEmpty()) return null;
        for (String script : START_SCRIPTS) {
            Path file = dir.resolve(script);
            if (!Files.isRegularFile(file)) continue;
            try {
                Matcher m = SCRIPT_JAR.matcher(Files.readString(file, StandardCharsets.ISO_8859_1));
                while (m.find()) {
                    String jar = m.group(1).replace('\\', '/');
                    if (jar.startsWith("./")) jar = jar.substring(2);
                    if (jars.contains(jar)) return jar;
                }
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    /** The most likely jar in the folder to start the server */
    private static String launchJar(Path dir) {
        List<String> jars = rootJars(dir);
        if (jars.isEmpty()) return null;
        List<Predicate<String>> preferred = List.of(
                n -> FABRIC_LAUNCHER.matcher(n).matches(),
                n -> n.equals("fabric-server-launch.jar"),
                n -> n.equals("quilt-server-launch.jar"),
                n -> OLD_FORGE.matcher(n).matches(),
                n -> PLUGIN_SERVER.matcher(n).matches(),
                n -> n.equals(ServerService.JAR_FILE),
                n -> VANILLA.matcher(n).matches());
        for (Predicate<String> p : preferred) {
            for (String jar : jars) if (p.test(jar.toLowerCase(Locale.ROOT))) return jar;
        }
        return jars.size() == 1 ? jars.getFirst() : null;
    }

    private static List<String> rootJars(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            return files
                    .filter(Files::isRegularFile)
                    .map(f -> f.getFileName().toString())
                    .filter(n -> n.toLowerCase(Locale.ROOT).endsWith(".jar") && !n.toLowerCase(Locale.ROOT).contains("installer"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    // --- Minecraft version -----------------------------------------------------------------

    /** version.json of vanilla (and bundler) server jars, install.properties of Fabric launchers */
    private String jarGameVersion(Path jar) {
        if (!Files.isRegularFile(jar)) return null;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry("version.json");
            if (entry != null) {
                try (InputStream in = zip.getInputStream(entry)) {
                    Map<?, ?> json = mapper.readValue(in.readNBytes(256 * 1024), Map.class);
                    Object id = json.get("id");
                    if (id instanceof String s && !s.isBlank()) return s;
                }
            }
            entry = zip.getEntry("install.properties");
            if (entry != null) {
                try (InputStream in = zip.getInputStream(entry)) {
                    Matcher m = GAME_VERSION.matcher(new String(in.readNBytes(64 * 1024), StandardCharsets.UTF_8));
                    if (m.find()) return m.group(1);
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return null;
    }

    /** versions/&lt;v&gt;/server-&lt;v&gt;.jar or libraries/net/minecraft/server/&lt;v&gt;/, unpacked by the server jar since 1.18 */
    private static String bundledVersion(Path dir) {
        for (String base : List.of("versions", "libraries/net/minecraft/server")) {
            Path folder = dir.resolve(base);
            if (!Files.isDirectory(folder)) continue;
            try (Stream<Path> versions = Files.list(folder)) {
                var found = versions.filter(Files::isDirectory).map(p -> p.getFileName().toString()).sorted().toList();
                if (found.size() == 1) return found.getFirst();
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    private static String logVersion(Path dir) {
        Path log = dir.resolve("logs/latest.log");
        if (!Files.isRegularFile(log)) return null;
        try (Reader reader = Files.newBufferedReader(log, StandardCharsets.ISO_8859_1)) {
            char[] head = new char[256 * 1024];
            int read = reader.read(head);
            if (read <= 0) return null;
            Matcher m = LOG_VERSION.matcher(new String(head, 0, read));
            return m.find() ? m.group(1) : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** NeoForge 21.1.x runs Minecraft 1.21.1, 20.4.x runs 1.20.4, 21.0.x runs 1.21 */
    static String neoForgeGameVersion(String neoForge) {
        String[] parts = neoForge.split("[.-]");
        if (parts.length < 2) return null;
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = Integer.parseInt(parts[1]);
            if (major < 20 || major > 24) return null;
            return "1." + major + (minor == 0 ? "" : "." + minor);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // --- mods, port, EULA ------------------------------------------------------------------

    private static List<Path> modFiles(Path dir) {
        Path mods = dir.resolve("mods");
        if (!Files.isDirectory(mods)) return List.of();
        try (Stream<Path> files = Files.list(mods)) {
            return files.filter(Files::isRegularFile)
                    .filter(f -> {
                        String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
                        return n.endsWith(".jar") || n.endsWith(".jar.disabled");
                    })
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** The loader most mods were built for */
    private String loaderOfMods(List<Path> mods) {
        Map<String, Integer> votes = new HashMap<>();
        for (Path mod : mods) {
            ModMetadata meta = modFiles.metadata(mod);
            if (meta != null && meta.loader() != null) votes.merge(meta.loader(), 1, Integer::sum);
        }
        return votes.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
    }

    private static Integer port(Path dir) {
        String port = property(dir.resolve("server.properties"), "server-port", null);
        try {
            int value = port == null ? -1 : Integer.parseInt(port.trim());
            return value >= 1 && value <= 65535 ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean eulaAccepted(Path dir) {
        return "true".equalsIgnoreCase(property(dir.resolve("eula.txt"), "eula", "false").trim());
    }

    private static String property(Path file, String key, String fallback) {
        if (!Files.isRegularFile(file)) return fallback;
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            properties.load(in);
        } catch (IOException | IllegalArgumentException e) {
            return fallback;
        }
        String value = properties.getProperty(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String before(String value, char separator) {
        int i = value.indexOf(separator);
        return i > 0 ? value.substring(0, i) : value;
    }
}
