package de.titus.simplycraft.importer;

import de.titus.simplycraft.server.ServerService;
import de.titus.simplycraft.support.IntegrationTest;
import de.titus.simplycraft.support.TestJars;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ServerImportIntegrationTest extends IntegrationTest {

    @Autowired
    ServerService servers;

    @Test
    void copiesAFabricServerFolderAndDetectsHowToStartIt() throws Exception {
        Path source = ROOT.resolve("import/My Fabric Server");
        Files.createDirectories(source.resolve("mods"));
        Files.createDirectories(source.resolve("world"));
        Files.write(source.resolve("fabric-server-launch.jar"), TestJars.jar("fabric launcher"));
        Files.write(source.resolve("server.jar"), TestJars.jar(Map.of("version.json", "{\"id\": \"1.21.1\", \"name\": \"1.21.1\"}")));
        Files.writeString(source.resolve("fabric-server-launcher.properties"), "serverJar=server.jar\n");
        Files.writeString(source.resolve("server.properties"), "motd=Hello\nserver-port=25599\n");
        Files.writeString(source.resolve("eula.txt"), "#accepted\neula=true\n");
        Files.writeString(source.resolve("world/level.dat"), "level");
        Files.writeString(source.resolve("world/session.lock"), "lock");
        Files.write(source.resolve("mods/lithium.jar"), TestJars.jar(Map.of("fabric.mod.json", "{\"id\": \"lithium\", \"name\": \"Lithium\", \"version\": \"0.13.0\"}")));

        mvc.perform(get("/api/import/folders"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.folders[?(@.folder == 'My Fabric Server')].missing[*]").isEmpty())
                .andExpect(jsonPath("$.folders[?(@.folder == 'My Fabric Server')].detection.sources.gameVersion", hasItem("Versionsangabe in server.jar")));

        String id = "my-fabric-server";
        mvc.perform(post("/api/import/folder").contentType(MediaType.APPLICATION_JSON).content("{\"path\": \"My Fabric Server\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.server.config.id").value(id))
                .andExpect(jsonPath("$.server.config.name").value("My Fabric Server"))
                .andExpect(jsonPath("$.server.config.loader").value("fabric"))
                .andExpect(jsonPath("$.server.config.gameVersion").value("1.21.1"))
                .andExpect(jsonPath("$.server.config.port").value(25599))
                .andExpect(jsonPath("$.server.config.eulaAccepted").value(true))
                .andExpect(jsonPath("$.server.config.customCommand").value("{java} -Xms{xms} -Xmx{xmx} -jar fabric-server-launch.jar nogui"))
                .andExpect(jsonPath("$.server.config.jar.source").value("IMPORT"))
                .andExpect(jsonPath("$.server.jarInstalled").value(true))
                .andExpect(jsonPath("$.detection.launchFile").value("fabric-server-launch.jar"))
                .andExpect(jsonPath("$.detection.mods").value(1));

        Path dir = servers.dir(id);
        assertTrue(Files.isRegularFile(dir.resolve("world/level.dat")));
        assertFalse(Files.exists(dir.resolve("world/session.lock")));
        assertTrue(Files.isRegularFile(source.resolve("world/session.lock")), "the original stays untouched");

        mvc.perform(get("/api/servers/{id}/mods", id))
                .andExpect(jsonPath("$[0].metadata.name").value("Lithium"));
    }

    @Test
    void unpacksAnArchiveForReviewAndImportsItWithTheUsersAnswers() throws Exception {
        byte[] zip = zip(Map.of(
                "pack/libraries/net/minecraftforge/forge/1.20.1-47.2.0/unix_args.txt", "-cp something",
                "pack/libraries/net/minecraftforge/forge/1.20.1-47.2.0/win_args.txt", "-cp something",
                "pack/user_jvm_args.txt", "# -Xmx4G",
                "pack/server.properties", "server-port=25600\n",
                "pack/mods/create.jar", "not really a jar"));

        mvc.perform(multipart("/api/import/archive").file(new MockMultipartFile("file", "Forge Pack.zip", "application/zip", zip)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.folder").value("Forge Pack"))
                .andExpect(jsonPath("$.inImportFolder").value(true))
                .andExpect(jsonPath("$.proposal.loader").value("forge"))
                .andExpect(jsonPath("$.proposal.gameVersion").value("1.20.1"))
                .andExpect(jsonPath("$.proposal.port").value(25600))
                .andExpect(jsonPath("$.launchFile").value("libraries/net/minecraftforge/forge/1.20.1-47.2.0/unix_args.txt"))
                .andExpect(jsonPath("$.missing[0]").value("eulaAccepted"))
                .andExpect(jsonPath("$.missing.length()").value(1));
        Path unpacked = ROOT.resolve("import/Forge Pack");
        assertTrue(Files.isRegularFile(unpacked.resolve("user_jvm_args.txt")));

        mvc.perform(post("/api/import/folder").contentType(MediaType.APPLICATION_JSON).content("""
                        {"path": "%s", "name": "Forge Pack", "port": 25601, "eulaAccepted": true, "removeSource": true}""".formatted(unpacked)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.server.config.id").value("forge-pack"))
                .andExpect(jsonPath("$.server.config.loader").value("forge"))
                .andExpect(jsonPath("$.server.config.port").value(25601))
                .andExpect(jsonPath("$.server.config.eulaAccepted").value(true))
                .andExpect(jsonPath("$.server.config.customCommand").value(
                        "{java} @user_jvm_args.txt -Xms{xms} -Xmx{xmx} @libraries/net/minecraftforge/forge/1.20.1-47.2.0/unix_args.txt nogui"))
                .andExpect(jsonPath("$.server.jarInstalled").value(true))
                .andExpect(jsonPath("$.notes", not(hasItem(containsString("EULA")))));

        assertFalse(Files.exists(unpacked), "moved out of the import folder");
        assertTrue(Files.readString(servers.dir("forge-pack").resolve("server.properties")).contains("server-port=25601"));
        assertNoLeftovers();
    }

    @Test
    void asksForWhatCannotBeDetectedAndValidatesTheAnswers() throws Exception {
        Path source = Files.createDirectories(ROOT.resolve("import/mystery"));
        Files.write(source.resolve("mystery.jar"), TestJars.jar("mystery"));
        Files.write(source.resolve("other.jar"), TestJars.jar("other"));
        Files.writeString(source.resolve("server.properties"), "motd=?\n");

        mvc.perform(get("/api/import/preview").param("path", "mystery"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.missing", hasItem("loader")))
                .andExpect(jsonPath("$.missing", hasItem("gameVersion")))
                .andExpect(jsonPath("$.missing", hasItem("launchFile")))
                .andExpect(jsonPath("$.missing", hasItem("eulaAccepted")))
                .andExpect(jsonPath("$.detection.launchCandidates", hasItem("mystery.jar")))
                .andExpect(jsonPath("$.detection.launchCandidates", hasItem("other.jar")));

        mvc.perform(post("/api/import/folder").contentType(MediaType.APPLICATION_JSON).content("""
                        {"path": "mystery", "launchFile": "../../evil.jar"}"""))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/import/folder").contentType(MediaType.APPLICATION_JSON).content("""
                        {"path": "mystery", "loader": "Bad Loader!", "removeSource": true}"""))
                .andExpect(status().isBadRequest());
        assertTrue(Files.isRegularFile(source.resolve("mystery.jar")), "a failed move puts the folder back");
        assertNoLeftovers();

        mvc.perform(post("/api/import/folder").contentType(MediaType.APPLICATION_JSON).content("""
                        {"path": "mystery", "name": "Mystery", "launchFile": "mystery.jar", "loader": "fabric", "gameVersion": "1.21.1", "xmx": "6G"}"""))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.server.config.loader").value("fabric"))
                .andExpect(jsonPath("$.server.config.gameVersion").value("1.21.1"))
                .andExpect(jsonPath("$.server.config.xmx").value("6G"))
                .andExpect(jsonPath("$.server.config.jar.origin").value("mystery.jar"))
                .andExpect(jsonPath("$.server.config.customCommand").value("{java} -Xms{xms} -Xmx{xmx} -jar mystery.jar nogui"));
        assertTrue(Files.isDirectory(source), "copied, the original stays");
    }

    @Test
    void keepsTheSettingsOfASimplycraftServer() throws Exception {
        Path source = Files.createDirectories(ROOT.resolve("import/copied-simplycraft"));
        Files.write(source.resolve("server.jar"), TestJars.jar(Map.of("version.json", "{\"id\": \"1.21.1\"}")));
        Files.writeString(source.resolve("simplycraft.json"), """
                {"id": "old", "name": "Old Survival", "xms": "2G", "xmx": "6G", "loader": "fabric", "gameVersion": "1.21.1",
                 "eulaAccepted": true, "jar": {"source": "FABRIC", "version": "1.21.1", "origin": null, "size": 1, "installedAt": "2026-01-01T00:00:00Z"}}""");

        mvc.perform(get("/api/import/preview").param("path", source.toString()))
                .andExpect(jsonPath("$.hasConfig").value(true))
                .andExpect(jsonPath("$.proposal.name").value("Old Survival"))
                .andExpect(jsonPath("$.proposal.xmx").value("6G"))
                .andExpect(jsonPath("$.launchFile").value("server.jar"))
                .andExpect(jsonPath("$.missing.length()").value(0));

        mvc.perform(post("/api/import/folder").contentType(MediaType.APPLICATION_JSON).content("{\"path\": \"copied-simplycraft\", \"launchFile\": \"server.jar\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.server.config.id").value("old-survival"))
                .andExpect(jsonPath("$.server.config.jar.source").value("FABRIC"))
                .andExpect(jsonPath("$.server.config.customCommand").doesNotExist())
                .andExpect(jsonPath("$.server.config.xms").value("2G"));
    }

    @Test
    void refusesWhatIsNoServer() throws Exception {
        Path empty = Files.createDirectories(ROOT.resolve("import/empty"));
        Files.writeString(empty.resolve("notes.txt"), "hello");
        mvc.perform(get("/api/import/folders"))
                .andExpect(jsonPath("$.folders[?(@.folder == 'empty')].looksLikeServer", hasItem(false)));
        mvc.perform(post("/api/import/folder").contentType(MediaType.APPLICATION_JSON).content("{\"path\": \"" + empty + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(containsString("kein Minecraft-Server")));

        // Copying the folder that contains the servers would copy into itself
        mvc.perform(post("/api/import/folder").contentType(MediaType.APPLICATION_JSON).content("{\"path\": \"" + ROOT + "\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/import/folder").contentType(MediaType.APPLICATION_JSON).content("{\"path\": \"/does/not/exist\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(multipart("/api/import/archive").file(new MockMultipartFile("file", "world.rar", "application/octet-stream", new byte[]{1, 2})))
                .andExpect(status().isBadRequest());
        assertNoLeftovers();
    }

    private void assertNoLeftovers() throws Exception {
        try (var files = Files.list(ROOT.resolve("servers"))) {
            assertTrue(files.noneMatch(f -> f.getFileName().toString().startsWith(".import-")));
        }
    }

    private static byte[] zip(Map<String, String> entries) throws Exception {
        try (var bytes = new ByteArrayOutputStream(); var zip = new ZipOutputStream(bytes)) {
            for (var e : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            zip.finish();
            return bytes.toByteArray();
        }
    }
}
