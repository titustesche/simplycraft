package de.titus.simplycraft.modrinth;

import java.util.Collection;
import java.util.List;
import java.util.Map;

public interface ModrinthClient {

    /** Server-side mods matching the query; loader and gameVersion are optional filters */
    ModrinthModels.SearchResult search(String query, String loader, String gameVersion, int offset, int limit);

    ModrinthModels.Project project(String idOrSlug);

    /** Versions of a project, newest first */
    List<ModrinthModels.Version> versions(String projectId, String loader, String gameVersion);

    ModrinthModels.Version version(String versionId);

    /** Several projects at once (unknown ids are left out) */
    List<ModrinthModels.Project> projects(Collection<String> ids);

    /** The versions the files with these SHA-1 hashes belong to, by hash (files Modrinth does not know are left out) */
    Map<String, ModrinthModels.Version> versionsByHash(Collection<String> sha1s);

    /** Newest version for loader and gameVersion of the projects these files belong to, by hash of the installed file */
    Map<String, ModrinthModels.Version> latestByHash(Collection<String> sha1s, List<String> loaders, String gameVersion);
}
