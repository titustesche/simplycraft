package de.titus.simplycraft.controllers;

import de.titus.simplycraft.backup.BackupService;
import de.titus.simplycraft.backup.RestoreStatus;
import de.titus.simplycraft.common.SafePaths;
import de.titus.simplycraft.config.SimplycraftProperties;
import de.titus.simplycraft.importer.ServerDetector;
import de.titus.simplycraft.importer.ServerImportService;
import de.titus.simplycraft.jar.JarService;
import de.titus.simplycraft.jar.MinecraftVersion;
import de.titus.simplycraft.jar.ServerType;
import de.titus.simplycraft.jar.VersionCatalog;
import de.titus.simplycraft.process.ServerProcessManager;
import de.titus.simplycraft.process.ServerRuntime;
import de.titus.simplycraft.process.ServerStatus;
import de.titus.simplycraft.server.CreateServerRequest;
import de.titus.simplycraft.server.ServerConfig;
import de.titus.simplycraft.server.ServerService;
import de.titus.simplycraft.server.StartCommand;
import de.titus.simplycraft.server.UpdateServerRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

@RestController
@RequestMapping("/api")
public class ServerController {

    private final ServerService servers;
    private final ServerProcessManager processes;
    private final JarService jars;
    private final VersionCatalog versions;
    private final BackupService backups;
    private final ServerImportService imports;
    private final SimplycraftProperties properties;

    public ServerController(ServerService servers, ServerProcessManager processes, JarService jars, VersionCatalog versions,
                            BackupService backups, ServerImportService imports, SimplycraftProperties properties) {
        this.servers = servers;
        this.processes = processes;
        this.jars = jars;
        this.versions = versions;
        this.backups = backups;
        this.imports = imports;
        this.properties = properties;
    }

    /** @param jarInstalled whether the file that starts the server is there (server.jar or what the own start command uses) */
    public record ServerView(ServerConfig config, ServerStatus status, boolean jarInstalled) {
    }

    public record ImportView(ServerView server, ServerDetector.Detection detection, int recognisedMods, List<String> notes) {
    }

    /** Folder to import plus what the user filled in or corrected in the preview (null keeps the detected value) */
    public record ImportFolderRequest(
            @NotBlank String path,
            @Size(max = 48) String name,
            @Min(1) @Max(65535) Integer port,
            String loader,
            String gameVersion,
            String launchFile,
            String xms,
            String xmx,
            Boolean eulaAccepted,
            Boolean removeSource
    ) {
    }

    public record InstallVersionRequest(@NotNull ServerType type, @NotBlank String version) {
    }

    public record InstallUrlRequest(@NotBlank String url) {
    }

    public record CommandRequest(@NotBlank String command) {
    }

    // --- servers ------------------------------------------------------------------------

    @GetMapping("servers")
    public List<ServerView> list() {
        return servers.list().stream().map(this::view).toList();
    }

    @PostMapping("servers")
    public ResponseEntity<ServerView> create(@Valid @RequestBody CreateServerRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(view(servers.create(request)));
    }

    @GetMapping("servers/{id}")
    public ServerView get(@PathVariable String id) {
        return view(servers.get(id));
    }

    @PatchMapping("servers/{id}")
    public ServerView update(@PathVariable String id, @Valid @RequestBody UpdateServerRequest request) {
        return view(servers.update(id, request));
    }

    @DeleteMapping("servers/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id) throws IOException {
        processes.requireStopped(id, "ihn löschst");
        servers.delete(id);
        return ResponseEntity.noContent().build();
    }

    // --- import ---------------------------------------------------------------------------

    /** Every folder in simplycraft.import-path with the settings it would be imported with */
    @GetMapping("import/folders")
    public ServerImportService.ImportFolders importFolders() {
        return imports.folders();
    }

    /** Settings a folder (absolute, or a name in the import folder) would be imported with */
    @GetMapping("import/preview")
    public ServerImportService.ImportPreview importPreview(@RequestParam String path) {
        return imports.preview(path);
    }

    /** Unpacks a .zip/.tar.gz of a server folder into the import folder and returns its preview */
    @PostMapping(path = "import/archive", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ServerImportService.ImportPreview> importArchive(@RequestParam("file") MultipartFile file) {
        return ResponseEntity.status(HttpStatus.CREATED).body(imports.unpackArchive(file));
    }

    /** Imports a folder (copied, or moved with removeSource) with the settings confirmed in the preview */
    @PostMapping("import/folder")
    public ResponseEntity<ImportView> importFolder(@Valid @RequestBody ImportFolderRequest request) {
        var settings = new ServerImportService.ImportSettings(request.name(), request.port(), request.loader(), request.gameVersion(),
                request.launchFile(), request.xms(), request.xmx(), request.eulaAccepted(), Boolean.TRUE.equals(request.removeSource()));
        return ResponseEntity.status(HttpStatus.CREATED).body(importView(imports.importDirectory(request.path(), settings)));
    }

    private ImportView importView(ServerImportService.ImportResult result) {
        return new ImportView(view(result.config()), result.detection(), result.recognisedMods(), result.notes());
    }

    /** State of the last restore from a backup (204 when there was none) */
    @GetMapping("servers/{id}/restore")
    public ResponseEntity<RestoreStatus> restoreStatus(@PathVariable String id) {
        RestoreStatus status = backups.restoreStatus(id);
        return status == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(status);
    }

    // --- server jar ---------------------------------------------------------------------

    @GetMapping("versions")
    public List<MinecraftVersion> versions(@RequestParam(defaultValue = "VANILLA") ServerType type,
                                           @RequestParam(defaultValue = "false") boolean snapshots) {
        return versions.versions(type, snapshots);
    }

    @PostMapping("servers/{id}/jar/version")
    public ServerView installVersion(@PathVariable String id, @Valid @RequestBody InstallVersionRequest request) {
        processes.requireStopped(id, "die Serverdatei austauschst");
        return view(jars.installVersion(id, request.type(), request.version().trim()));
    }

    @PostMapping("servers/{id}/jar/url")
    public ServerView installUrl(@PathVariable String id, @Valid @RequestBody InstallUrlRequest request) {
        processes.requireStopped(id, "die Serverdatei austauschst");
        return view(jars.installFromUrl(id, request.url()));
    }

    @PostMapping(path = "servers/{id}/jar/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ServerView installUpload(@PathVariable String id, @RequestParam("file") MultipartFile file) {
        processes.requireStopped(id, "die Serverdatei austauschst");
        return view(jars.installUpload(id, file));
    }

    // --- process ------------------------------------------------------------------------

    @PostMapping("servers/{id}/start")
    public ServerStatus start(@PathVariable String id) {
        return processes.start(id);
    }

    @PostMapping("servers/{id}/stop")
    public ServerStatus stop(@PathVariable String id) {
        return processes.stop(id);
    }

    @PostMapping("servers/{id}/restart")
    public ServerStatus restart(@PathVariable String id) {
        return processes.restart(id);
    }

    @PostMapping("servers/{id}/kill")
    public ServerStatus kill(@PathVariable String id) {
        return processes.kill(id);
    }

    @PostMapping("servers/{id}/command")
    public ResponseEntity<Void> command(@PathVariable String id, @Valid @RequestBody CommandRequest request) {
        processes.command(id, request.command());
        return ResponseEntity.accepted().build();
    }

    /**
     * Server-sent events: "status" (state, players, memory; every 5 s and on change),
     * "backlog" (last lines once after connecting) and "line" (every new console line).
     */
    @GetMapping(path = "servers/{id}/console", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter console(@PathVariable String id) {
        servers.get(id);
        return processes.runtime(id).subscribe();
    }

    /** Server-sent events: "chat" for every new chat line that matches the optional filter (regex, ignores case) */
    @GetMapping(path = "servers/{id}/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@PathVariable String id, @RequestParam(required = false) String filter) {
        servers.get(id);
        return processes.runtime(id).subscribeChat(ServerRuntime.chatFilter(filter));
    }

    private ServerView view(ServerConfig config) {
        boolean installed = StartCommand.usesServerJar(config, properties.customCommandEnabled())
                ? Files.isRegularFile(servers.jar(config.getId()))
                : config.getJar() == null || !"IMPORT".equals(config.getJar().source())
                || Files.exists(SafePaths.resolveInside(servers.dir(config.getId()), config.getJar().origin()));
        return new ServerView(config, processes.status(config.getId()), installed);
    }
}
