package de.titus.simplycraft.importer;

import de.titus.simplycraft.backup.ArchiveExtractor;
import de.titus.simplycraft.backup.BackupFormat;
import de.titus.simplycraft.common.ApiException;
import de.titus.simplycraft.common.SafePaths;
import de.titus.simplycraft.config.SimplycraftProperties;
import de.titus.simplycraft.modrinth.ModrinthService;
import de.titus.simplycraft.server.JarInfo;
import de.titus.simplycraft.server.ServerConfig;
import de.titus.simplycraft.server.ServerService;
import de.titus.simplycraft.server.UpdateServerRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Turns existing Minecraft servers into Simplycraft servers. Every folder in simplycraft.import-path
 * (and any other readable folder) can be previewed: its simplycraft.json is reconstructed from what
 * the folder contains, and the user fills in or corrects the rest before the import. Uploaded
 * archives are unpacked into the import folder and go through the same preview.
 */
@Service
public class ServerImportService {

    private static final Logger log = LoggerFactory.getLogger(ServerImportService.class);

    private final ServerService servers;
    private final ServerDetector detector;
    private final ModrinthService modrinth;
    private final SimplycraftProperties properties;

    public ServerImportService(ServerService servers, ServerDetector detector, ModrinthService modrinth, SimplycraftProperties properties) {
        this.servers = servers;
        this.detector = detector;
        this.modrinth = modrinth;
        this.properties = properties;
    }

    /**
     * What the user decided in the preview. Null keeps the reconstructed value.
     *
     * @param launchFile   file that starts the server (one of the preview's candidates), "" for none
     * @param removeSource move the folder instead of copying it (only for folders in the import folder)
     */
    public record ImportSettings(String name, Integer port, String loader, String gameVersion, String launchFile,
                                 String xms, String xmx, Boolean eulaAccepted, boolean removeSource) {
    }

    /**
     * A folder and the settings it would be imported with.
     *
     * @param looksLikeServer false for folders without server.properties, jars, world/ or mods/ – they cannot be imported
     * @param hasConfig       the folder contains a simplycraft.json (its values win over detected ones)
     * @param proposal        the reconstructed simplycraft.json
     * @param launchFile      the file the server would start with, null if none was found
     * @param missing         fields the user should fill in: loader, gameVersion, launchFile, eulaAccepted
     * @param warnings        things to check (e.g. port already in use)
     */
    public record ImportPreview(String folder, String path, boolean inImportFolder, boolean looksLikeServer, boolean hasConfig,
                                ServerConfig proposal, String launchFile, ServerDetector.Detection detection,
                                List<String> missing, List<String> warnings) {
    }

    /** @param path simplycraft.import-path */
    public record ImportFolders(String path, List<ImportPreview> folders) {
    }

    /**
     * @param recognisedMods mods found on Modrinth (their updates show up in the mod list)
     * @param notes          what the user should check before the first start
     */
    public record ImportResult(ServerConfig config, ServerDetector.Detection detection, int recognisedMods, List<String> notes) {
    }

    // --- preview -------------------------------------------------------------------------

    /** Every folder in the import folder, with its preview */
    public ImportFolders folders() {
        Path base = importPath();
        if (!Files.isDirectory(base)) return new ImportFolders(base.toString(), List.of());
        try (Stream<Path> dirs = Files.list(base)) {
            return new ImportFolders(base.toString(), dirs
                    .filter(Files::isDirectory)
                    .filter(d -> !d.getFileName().toString().startsWith("."))
                    .sorted((a, b) -> a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString()))
                    .map(this::preview)
                    .toList());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public ImportPreview preview(String path) {
        return preview(source(path));
    }

    private ImportPreview preview(Path folder) {
        String name = folder.getFileName().toString();
        boolean inImport = folder.startsWith(importPath());
        if (!ServerDetector.looksLikeServer(folder)) {
            return new ImportPreview(name, folder.toString(), inImport, false, false, null, null, null, List.of(),
                    List.of("Kein Minecraft-Server erkannt (keine server.properties, .jar, world/ oder mods/)"));
        }
        ServerDetector.Detection detection = detector.detect(folder);
        ServerConfig proposal = servers.proposal(folder, detected(name, detection));
        String launch = launchFile(proposal);

        List<String> missing = new ArrayList<>();
        if (proposal.getLoader() == null) missing.add("loader");
        if (proposal.getGameVersion() == null) missing.add("gameVersion");
        if (launch == null) missing.add("launchFile");
        if (!proposal.isEulaAccepted()) missing.add("eulaAccepted");

        List<String> warnings = new ArrayList<>();
        String taken = portOwner(proposal.getPort(), null);
        if (taken != null) warnings.add("Port " + proposal.getPort() + " benutzt schon „" + taken + "“.");
        if (proposal.getCustomCommand() != null && !properties.customCommandEnabled()) {
            warnings.add("Der Server startet mit " + launch + ", eigene Startbefehle sind aber deaktiviert (simplycraft.custom-command-enabled).");
        }
        return new ImportPreview(name, folder.toString(), inImport, true, Files.isRegularFile(folder.resolve(ServerService.CONFIG_FILE)),
                proposal, launch, detection, missing, warnings);
    }

    private static ServerConfig detected(String name, ServerDetector.Detection detection) {
        ServerConfig config = new ServerConfig();
        config.setName(name);
        config.setLoader(detection.loader());
        config.setGameVersion(detection.gameVersion());
        config.setPort(detection.port());
        config.setEulaAccepted(detection.eulaAccepted());
        config.setCustomCommand(detection.startCommand());
        if (detection.launchFile() != null) {
            config.setJar(new JarInfo("IMPORT", detection.gameVersion(), detection.launchFile(), 0, Instant.now()));
        }
        return config;
    }

    /** The file the proposal starts with: server.jar unless an imported launcher is used */
    private static String launchFile(ServerConfig proposal) {
        if (proposal.getJar() == null) return null;
        return "IMPORT".equals(proposal.getJar().source()) ? proposal.getJar().origin() : ServerService.JAR_FILE;
    }

    // --- import --------------------------------------------------------------------------

    /** Unpacks a .zip/.tar.gz into the import folder; the result is previewed and imported like any other folder */
    public ImportPreview unpackArchive(MultipartFile file) {
        if (file == null || file.isEmpty()) throw ApiException.badRequest("Datei fehlt");
        String original = Objects.requireNonNullElse(file.getOriginalFilename(), "");
        String lower = original.toLowerCase(Locale.ROOT);
        BackupFormat format;
        String base;
        if (lower.endsWith(".zip")) {
            format = BackupFormat.ZIP;
            base = original.substring(0, original.length() - 4);
        } else if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
            format = BackupFormat.TAR_GZ;
            base = original.substring(0, original.length() - (lower.endsWith(".tgz") ? 4 : 7));
        } else {
            throw ApiException.badRequest("Nur .zip- und .tar.gz-Archive können importiert werden");
        }
        // Keeps spaces and umlauts: the folder name becomes the suggested server name
        String folder = base.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim().replaceAll("^\\.+", "");
        if (folder.isEmpty()) folder = "server";

        Path importDir;
        try {
            importDir = Files.createDirectories(importPath());
        } catch (IOException e) {
            throw ApiException.badRequest("Import-Ordner " + importPath() + " kann nicht angelegt werden: " + e.getMessage());
        }
        String token = UUID.randomUUID().toString();
        Path upload = importDir.resolve(".upload-" + token + format.extension());
        Path unpacked = importDir.resolve(".unpack-" + token);
        try {
            try (InputStream in = file.getInputStream()) {
                Files.copy(in, upload, StandardCopyOption.REPLACE_EXISTING);
            }
            ArchiveExtractor.extract(upload, format, unpacked);
            Path target = SafePaths.resolveInside(importDir, folder);
            for (int i = 2; Files.exists(target); i++) target = SafePaths.resolveInside(importDir, folder + "-" + i);
            Files.move(unpacked, target, StandardCopyOption.ATOMIC_MOVE);
            return preview(target);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            cleanUp(unpacked, upload);
        }
    }

    public ImportResult importDirectory(String path, ImportSettings settings) {
        Path source = source(path);
        Path root = properties.serversPath().toAbsolutePath().normalize();
        if (root.startsWith(source)) throw ApiException.badRequest("Dieser Ordner enthält die Simplycraft-Server selbst");
        if (!ServerDetector.looksLikeServer(source)) {
            throw ApiException.badRequest("In " + source + " wurde kein Minecraft-Server gefunden (keine server.properties, .jar, world/ oder mods/)");
        }
        boolean move = settings != null && settings.removeSource();
        if (move && !source.startsWith(importPath())) {
            throw ApiException.badRequest("Nur Ordner aus dem Import-Ordner können verschoben werden");
        }

        Path staging = servers.importStagingDir();
        boolean moved = false;
        try {
            if (move) {
                try {
                    Files.move(source, staging, StandardCopyOption.ATOMIC_MOVE);
                    moved = true;
                } catch (IOException e) {
                    copy(source, staging);
                }
            } else {
                copy(source, staging);
            }
            ImportResult result = finish(staging, source.getFileName().toString(), settings);
            if (move && !moved) FileSystemUtils.deleteRecursively(source);
            return result;
        } catch (IOException e) {
            throw ApiException.badRequest("Import fehlgeschlagen: " + e.getMessage());
        } finally {
            // A failed import puts a moved folder back where it was
            if (moved && Files.isDirectory(staging) && !Files.exists(source)) {
                try {
                    Files.move(staging, source, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException e) {
                    log.error("Could not move {} back to {}", staging, source, e);
                }
            }
            cleanUp(staging, null);
        }
    }

    private ImportResult finish(Path staging, String folderName, ImportSettings settings) throws IOException {
        ServerDetector.Detection detection = detector.detect(staging);
        ServerConfig config = servers.proposal(staging, detected(folderName, detection));
        List<String> notes = new ArrayList<>();

        // Only a different choice changes the start; the reconstructed one (e.g. server.jar of a Simplycraft server) stays as is
        if (settings != null && settings.launchFile() != null && !settings.launchFile().trim().equals(Objects.requireNonNullElse(launchFile(config), ""))) {
            String launch = settings.launchFile().trim();
            if (launch.isEmpty()) {
                config.setJar(null);
                config.setCustomCommand(null);
            } else {
                if (!Files.isRegularFile(SafePaths.resolveInside(staging, launch))) {
                    throw ApiException.badRequest("Startdatei " + launch + " gibt es in dem Ordner nicht");
                }
                config.setJar(new JarInfo("IMPORT", null, launch, 0, Instant.now()));
                config.setCustomCommand(ServerDetector.startCommand(staging, launch));
            }
        }
        String launch = launchFile(config);
        boolean imported = config.getJar() != null && "IMPORT".equals(config.getJar().source());
        if (imported) {
            Path file = SafePaths.resolveInside(staging, launch);
            config.setJar(new JarInfo("IMPORT", config.getGameVersion(), launch, Files.isRegularFile(file) ? Files.size(file) : 0, Instant.now()));
        }
        if (imported && config.getCustomCommand() != null && !properties.customCommandEnabled()) {
            config.setCustomCommand(null);
            notes.add("Der Server startet mit " + launch + ", eigene Startbefehle sind aber deaktiviert. Wähle unter Einstellungen eine Serverdatei.");
        }

        UpdateServerRequest overrides = settings == null ? null : new UpdateServerRequest(
                blank(settings.name()) ? null : settings.name(), settings.port(), blank(settings.xms()) ? null : settings.xms(),
                blank(settings.xmx()) ? null : settings.xmx(), null, null, settings.eulaAccepted(), settings.loader(), settings.gameVersion());
        ServerConfig saved = servers.adopt(staging, config, overrides);

        if (saved.getJar() == null) notes.add("Keine Startdatei gewählt. Wähle unter Einstellungen eine Version oder lade eine .jar hoch.");
        if (saved.getGameVersion() == null) notes.add("Ohne Minecraft-Version können Mods nicht passend gesucht und aktualisiert werden (Einstellungen).");
        if (!saved.isEulaAccepted()) notes.add("Die EULA ist noch nicht akzeptiert (Einstellungen).");
        String owner = portOwner(saved.getPort(), saved.getId());
        if (owner != null) notes.add("Port " + saved.getPort() + " benutzt auch „" + owner + "“.");

        int recognised = 0;
        if (detection.mods() > 0) {
            try {
                var check = modrinth.check(saved.getId(), true);
                recognised = check.mods().size() - check.unknown().size();
                int updates = check.updates().size();
                if (updates > 0) notes.add((updates == 1 ? "1 Mod hat" : updates + " Mods haben") + " ein Update (unter Mods).");
            } catch (RuntimeException e) {
                log.warn("Mods of imported server {} could not be looked up: {}", saved.getId(), e.getMessage());
                notes.add("Modrinth war nicht erreichbar, die Mods werden beim Öffnen der Mod-Liste erkannt.");
            }
        }
        return new ImportResult(servers.get(saved.getId()), detection, recognised, notes);
    }

    // --- helpers -------------------------------------------------------------------------

    /** Absolute folder, or a folder name in the import folder */
    private Path source(String path) {
        if (blank(path)) throw ApiException.badRequest("Ordner fehlt");
        Path source;
        try {
            source = Path.of(path.trim());
        } catch (RuntimeException e) {
            throw ApiException.badRequest("Ungültiger Pfad: " + path);
        }
        if (!source.isAbsolute()) source = importPath().resolve(source);
        source = source.toAbsolutePath().normalize();
        if (!Files.isDirectory(source)) throw ApiException.badRequest("Ordner " + source + " gibt es nicht (oder er ist nicht lesbar)");
        return source;
    }

    /** Name of another server that uses port, or null */
    private String portOwner(Integer port, String except) {
        if (port == null) return null;
        return servers.list().stream()
                .filter(s -> !s.getId().equals(except) && port.equals(s.getPort()))
                .map(ServerConfig::getName)
                .findFirst().orElse(null);
    }

    /** Copies regular files and folders; symbolic links are skipped so nothing outside the folder is pulled in */
    private static void copy(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(target.resolve(source.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isRegularFile() && !file.getFileName().toString().equals("session.lock")) {
                    Files.copy(file, target.resolve(source.relativize(file).toString()), StandardCopyOption.COPY_ATTRIBUTES);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private Path importPath() {
        return properties.importPath() == null ? Path.of("import").toAbsolutePath() : properties.importPath().toAbsolutePath().normalize();
    }

    private static void cleanUp(Path dir, Path file) {
        try {
            if (file != null) Files.deleteIfExists(file);
            FileSystemUtils.deleteRecursively(dir);
        } catch (IOException ignored) {
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
