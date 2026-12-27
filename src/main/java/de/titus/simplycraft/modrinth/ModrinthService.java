package de.titus.simplycraft.modrinth;

import de.titus.simplycraft.common.ApiException;
import de.titus.simplycraft.common.Http;
import de.titus.simplycraft.common.SafePaths;
import de.titus.simplycraft.mods.ModInfo;
import de.titus.simplycraft.mods.ModService;
import de.titus.simplycraft.mods.ModSource;
import de.titus.simplycraft.server.ServerConfig;
import de.titus.simplycraft.server.ServerService;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Installs Modrinth mods into a server's mods folder, matching the server's loader and
 * Minecraft version, including required dependencies (e.g. Fabric API).
 */
@Service
public class ModrinthService {

    private static final int MAX_DEPENDENCY_DEPTH = 5;
    static final Duration CHECK_TTL = Duration.ofMinutes(15);

    private final ModrinthClient client;
    private final ServerService servers;
    private final ModService mods;
    private final Http http;
    private final Map<String, Lookup> lookups = new ConcurrentHashMap<>();

    public ModrinthService(ModrinthClient client, ServerService servers, ModService mods, Http http) {
        this.client = client;
        this.servers = servers;
        this.mods = mods;
        this.http = http;
    }

    public record InstallResult(List<ModInfo> installed, List<String> skipped) {
    }

    /** A newer version of an installed mod */
    public record ModUpdate(String fileName, String projectId, String currentVersion, String versionId, String versionNumber,
                            String versionType, String datePublished) {
    }

    /**
     * @param mods     the installed mods, including what was just recognised on Modrinth
     * @param unknown  mod files Modrinth does not know (e.g. only on CurseForge or self-built)
     * @param detected how many mods were newly recognised on Modrinth
     * @param note     why updates could not be checked (no loader or Minecraft version), otherwise null
     */
    public record UpdateCheck(Instant checkedAt, List<ModInfo> mods, List<ModUpdate> updates, List<String> unknown,
                              int detected, String note) {
    }

    /** What Modrinth said about a set of mod files, by SHA-1 */
    private record Lookup(String key, Instant checkedAt, Map<String, ModrinthModels.Version> current,
                          Map<String, ModrinthModels.Version> updates) {
    }

    /**
     * Recognises the installed mods on Modrinth by their SHA-1 (also uploaded or imported ones)
     * and looks for newer versions for the server's loader and Minecraft version. The answer of
     * Modrinth is reused for {@link #CHECK_TTL} as long as the mod files stay the same.
     */
    public UpdateCheck check(String serverId, boolean refresh) {
        ServerConfig config = servers.get(serverId);
        String loader = modLoader(config, false);
        String gameVersion = config.getGameVersion();
        boolean canUpdate = loader != null && gameVersion != null && !gameVersion.isBlank();

        Map<String, String> hashes = mods.hashes(serverId);
        String key = loader + "|" + gameVersion + "|" + new TreeSet<>(hashes.values());
        Lookup lookup = lookups.get(serverId);
        if (refresh || lookup == null || !lookup.key().equals(key) || lookup.checkedAt().plus(CHECK_TTL).isBefore(Instant.now())) {
            lookup = lookup(key, hashes.values(), canUpdate ? updateLoaders(loader) : null, gameVersion);
            lookups.put(serverId, lookup);
        }

        int detected = detect(serverId, hashes, lookup.current());
        List<ModInfo> list = mods.list(serverId);
        List<ModUpdate> updates = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (ModInfo mod : list) {
            String hash = hashes.get(mod.fileName());
            ModrinthModels.Version current = hash != null ? lookup.current().get(hash) : null;
            if (current == null) {
                unknown.add(mod.fileName());
                continue;
            }
            ModrinthModels.Version latest = lookup.updates().get(hash);
            if (latest != null) {
                updates.add(new ModUpdate(mod.fileName(), current.projectId(), current.versionNumber(), latest.id(),
                        latest.versionNumber(), latest.versionType(), latest.datePublished()));
            }
        }
        String note = canUpdate ? null : loader == null
                ? "Der Server hat keinen Mod-Loader, Updates können nicht gesucht werden."
                : "Die Minecraft-Version des Servers ist unbekannt, Updates können nicht gesucht werden.";
        return new UpdateCheck(lookup.checkedAt(), list, updates, unknown, detected, note);
    }

    private Lookup lookup(String key, Collection<String> hashes, List<String> loaders, String gameVersion) {
        Set<String> unique = new LinkedHashSet<>(hashes);
        Map<String, ModrinthModels.Version> current = client.versionsByHash(unique);
        Map<String, ModrinthModels.Version> updates = new HashMap<>();
        if (loaders != null && !current.isEmpty()) {
            Map<String, ModrinthModels.Version> latest = client.latestByHash(current.keySet(), loaders, gameVersion);
            for (var entry : latest.entrySet()) {
                ModrinthModels.Version installed = current.get(entry.getKey());
                ModrinthModels.Version candidate = entry.getValue();
                if (installed == null || candidate == null || candidate.id().equals(installed.id())) continue;
                // Like installing: do not offer a beta when a release is installed
                if (!"release".equals(candidate.versionType()) && "release".equals(installed.versionType())) {
                    candidate = client.versions(installed.projectId(), loaders.getFirst(), gameVersion).stream()
                            .filter(v -> "release".equals(v.versionType()))
                            .findFirst().orElse(null);
                    if (candidate == null || candidate.id().equals(installed.id())) continue;
                }
                if (newer(candidate, installed)) updates.put(entry.getKey(), candidate);
            }
        }
        return new Lookup(key, Instant.now(), current, updates);
    }

    /** Stores the Modrinth project of mods that were uploaded, imported or replaced by hand */
    private int detect(String serverId, Map<String, String> hashes, Map<String, ModrinthModels.Version> current) {
        Map<String, ModInfo> byFile = new HashMap<>();
        for (ModInfo mod : mods.list(serverId)) byFile.put(mod.fileName(), mod);

        Map<String, ModrinthModels.Version> changed = new LinkedHashMap<>();
        for (var entry : hashes.entrySet()) {
            ModrinthModels.Version version = current.get(entry.getValue());
            ModInfo mod = byFile.get(entry.getKey());
            if (version == null || mod == null) continue;
            if (mod.modrinth() == null || !version.id().equals(mod.modrinth().versionId())) changed.put(entry.getKey(), version);
        }
        if (changed.isEmpty()) return 0;

        Set<String> missing = new HashSet<>();
        for (var entry : changed.entrySet()) {
            ModSource known = byFile.get(entry.getKey()).modrinth();
            if (known == null || !entry.getValue().projectId().equals(known.projectId())) missing.add(entry.getValue().projectId());
        }
        Map<String, ModrinthModels.Project> projects = new HashMap<>();
        for (var project : client.projects(missing)) projects.put(project.id(), project);

        Map<String, ModSource> sources = new LinkedHashMap<>();
        int detected = 0;
        for (var entry : changed.entrySet()) {
            ModrinthModels.Version version = entry.getValue();
            ModSource known = byFile.get(entry.getKey()).modrinth();
            if (known == null) detected++;
            var project = projects.get(version.projectId());
            if (project != null) {
                sources.put(entry.getKey(), new ModSource(project.id(), project.slug(), version.id(), project.title(),
                        version.versionNumber(), project.iconUrl()));
            } else if (known != null && version.projectId().equals(known.projectId())) {
                sources.put(entry.getKey(), new ModSource(known.projectId(), known.slug(), version.id(), known.title(),
                        version.versionNumber(), known.iconUrl()));
            }
        }
        mods.rememberAll(serverId, sources);
        return detected;
    }

    /** Quilt loads Fabric mods as well */
    private static List<String> updateLoaders(String loader) {
        return loader.equals("quilt") ? List.of("quilt", "fabric") : List.of(loader);
    }

    private static boolean newer(ModrinthModels.Version candidate, ModrinthModels.Version installed) {
        try {
            return Instant.parse(candidate.datePublished()).isAfter(Instant.parse(installed.datePublished()));
        } catch (RuntimeException e) {
            return true;
        }
    }

    public ModrinthModels.SearchResult search(String serverId, String query, int offset, int limit) {
        ServerConfig config = serverId != null ? servers.get(serverId) : null;
        String loader = config != null ? modLoader(config, false) : null;
        String gameVersion = config != null ? config.getGameVersion() : null;
        return client.search(query, loader, gameVersion, offset, limit);
    }

    public List<ModrinthModels.Version> versions(String serverId, String projectId) {
        ServerConfig config = servers.get(serverId);
        return client.versions(projectId, modLoader(config, false), config.getGameVersion());
    }

    public synchronized InstallResult install(String serverId, String projectId, String versionId) {
        ServerConfig config = servers.get(serverId);
        String loader = modLoader(config, true);
        if ((projectId == null || projectId.isBlank()) && (versionId == null || versionId.isBlank())) {
            throw ApiException.badRequest("Projekt oder Version fehlt");
        }
        var context = new Context(config, loader, mods.installedProjects(serverId));
        install(context, projectId, versionId, 0);
        return new InstallResult(context.installed, context.skipped);
    }

    private void install(Context ctx, String projectId, String versionId, int depth) {
        ModrinthModels.Version version;
        if (depth == 0 && versionId != null && !versionId.isBlank()) {
            version = client.version(versionId);
        } else if (projectId != null && !projectId.isBlank()) {
            version = latestCompatible(ctx, projectId);
        } else {
            version = client.version(versionId);
        }
        String project = version.projectId();
        if (!ctx.visited.add(project)) return;

        String existing = ctx.installedProjects.get(project);
        if (existing != null && depth > 0) {
            ctx.skipped.add(existing + " (bereits installiert)");
            return;
        }

        var file = version.primaryFile();
        if (file == null) throw ApiException.badGateway("Version " + version.versionNumber() + " hat keine Datei", null);
        String fileName = SafePaths.sanitizeFileName(file.filename());
        if (fileName == null || !fileName.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            throw ApiException.badGateway("Unerwartete Datei von Modrinth: " + file.filename(), null);
        }

        // An update of a disabled mod stays disabled
        String targetName = existing != null && existing.endsWith(ModService.DISABLED) ? fileName + ModService.DISABLED : fileName;
        Path modsDir = mods.modsDir(ctx.config.getId());
        Path target = SafePaths.resolveInside(modsDir, targetName);
        String sha1 = file.hashes() != null ? file.hashes().get("sha1") : null;
        http.download(file.url(), target, sha1, Map.of());

        // An update replaces the previously installed file of the same project
        if (existing != null && !existing.equals(targetName)) {
            try {
                Files.deleteIfExists(SafePaths.resolveInside(modsDir, existing));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        var meta = client.project(project);
        mods.remember(ctx.config.getId(), fileName, new ModSource(
                project, meta.slug(), version.id(), meta.title(), version.versionNumber(), meta.iconUrl()));
        ctx.installed.add(mods.info(ctx.config.getId(), targetName));
        ctx.installedProjects.put(project, targetName);

        if (depth >= MAX_DEPENDENCY_DEPTH || version.dependencies() == null) return;
        for (var dependency : version.dependencies()) {
            if (!"required".equals(dependency.dependencyType())) continue;
            if (dependency.projectId() == null && dependency.versionId() == null) continue;
            install(ctx, dependency.projectId(), dependency.versionId(), depth + 1);
        }
    }

    private ModrinthModels.Version latestCompatible(Context ctx, String projectId) {
        var versions = client.versions(projectId, ctx.loader, ctx.config.getGameVersion());
        if (versions.isEmpty()) {
            throw ApiException.badRequest("Keine passende Version für " + ctx.loader
                    + (ctx.config.getGameVersion() != null ? " " + ctx.config.getGameVersion() : "") + " gefunden (" + projectId + ")");
        }
        // Prefer releases over beta/alpha builds
        return versions.stream().filter(v -> "release".equals(v.versionType())).findFirst().orElse(versions.getFirst());
    }

    /** Loader of the server for Modrinth, e.g. "fabric". Vanilla servers cannot load mods. */
    private static String modLoader(ServerConfig config, boolean required) {
        String loader = config.getLoader();
        if (loader == null || loader.isBlank() || loader.equals("vanilla")) {
            if (required) {
                throw ApiException.badRequest("Dieser Server hat keinen Mod-Loader. Installiere eine Fabric-Version oder trage den Loader in den Einstellungen ein.");
            }
            return null;
        }
        return loader;
    }

    private static final class Context {
        final ServerConfig config;
        final String loader;
        final Map<String, String> installedProjects;
        final Set<String> visited = new HashSet<>();
        final List<ModInfo> installed = new ArrayList<>();
        final List<String> skipped = new ArrayList<>();

        Context(ServerConfig config, String loader, Map<String, String> installedProjects) {
            this.config = config;
            this.loader = loader;
            this.installedProjects = new HashMap<>(installedProjects);
        }
    }
}
