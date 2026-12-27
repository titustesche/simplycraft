package de.titus.simplycraft.mods;

/**
 * What a mod jar says about itself (fabric.mod.json, quilt.mod.json, META-INF/mods.toml or
 * META-INF/neoforge.mods.toml). Every field may be null.
 *
 * @param loader fabric, quilt, forge or neoforge
 */
public record ModMetadata(String id, String name, String version, String loader) {
}
