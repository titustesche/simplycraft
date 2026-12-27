package de.titus.simplycraft.mods;

import java.time.Instant;

/**
 * @param modrinth set when the mod was installed from or recognised on Modrinth
 * @param metadata what the jar says about itself, null when it has no known mod metadata
 */
public record ModInfo(String fileName, String name, boolean enabled, long size, Instant modifiedAt, ModSource modrinth,
                      ModMetadata metadata) {
}
