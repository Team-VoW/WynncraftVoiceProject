/*
 * Copyright © Team-VoW 2026.
 * This file is released under AGPLv3. See LICENSE for full license details.
 */
package com.wynnvp.wynncraftvp.sound.physics;

import com.wynnvp.wynncraftvp.ModCore;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.sounds.BlockSoundSet;
import net.minecraft.world.level.block.sounds.BlockSoundSets;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Turns a {@link BlockState} into the acoustic material the tracer works with. */
public final class AcousticMaterialTable {
    private static final String RESOURCE = "assets/wynnvp/sound_physics/materials.json";
    private static final String OVERRIDE_FILE = "wynnvp-materials.json";

    /** Below this share of its cube, a block is something sound leaks past rather than bounces off. */
    private static final float PASS_THROUGH_OCCUPANCY = 0.35f;

    /** Block states are canonical singletons, so identity is the right key and the cheapest one. */
    private static final int CACHE_LIMIT = 4096;

    private final MaterialDefinitions definitions;
    private final Map<ResourceKey<BlockSoundSet>, String> surfaceKeys;
    private final Map<BlockState, AcousticMaterial> cache = new IdentityHashMap<>();

    /**
     * Parsed once per game session. A sound engine reload rebuilds the player, but the material table
     * is immutable data that has not changed, and re-reading it would put file I/O and JSON parsing on
     * the render thread every time the audio device changes or a resource pack reloads.
     */
    private static MaterialDefinitions sharedDefinitions;

    private AcousticMaterialTable(MaterialDefinitions definitions) {
        this.definitions = definitions;
        this.surfaceKeys = buildSurfaceKeys();
    }

    /**
     * Loads the bundled table, preferring a file in the config directory if the player has dropped one
     * there. A broken table degrades to {@link MaterialDefinitions#builtIn()} rather than stopping
     * playback: bland acoustics beat no dialogue.
     */
    public static synchronized AcousticMaterialTable load() {
        if (sharedDefinitions == null) {
            sharedDefinitions = readDefinitions();
            sharedDefinitions.warnings().forEach(ModCore::warn);
        }
        return new AcousticMaterialTable(sharedDefinitions);
    }

    private static MaterialDefinitions readDefinitions() {
        Path override = FabricLoader.getInstance().getConfigDir().resolve(OVERRIDE_FILE);
        if (Files.isReadable(override)) {
            try (Reader reader = Files.newBufferedReader(override, StandardCharsets.UTF_8)) {
                MaterialDefinitions definitions = MaterialDefinitions.parse(reader);
                ModCore.info("Loaded sound physics materials from " + override);
                return definitions;
            } catch (Exception e) {
                ModCore.warn("Could not read " + override + ", falling back to the bundled materials", e);
            }
        }

        try (InputStream stream = AcousticMaterialTable.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (stream == null) {
                ModCore.warn("Bundled sound physics materials are missing, using built-in defaults");
                return MaterialDefinitions.builtIn();
            }
            try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                return MaterialDefinitions.parse(reader);
            }
        } catch (Exception e) {
            ModCore.error("Could not read the bundled sound physics materials, using built-in defaults", e);
            return MaterialDefinitions.builtIn();
        }
    }

    /** For tests and for the debug command, which want a table without touching the file system. */
    public static AcousticMaterialTable of(MaterialDefinitions definitions) {
        return new AcousticMaterialTable(definitions);
    }

    /**
     * Only safe on the client thread: a cache miss reads the block's collision shape.
     */
    public AcousticMaterial lookup(BlockState state, BlockGetter level, BlockPos pos) {
        AcousticMaterial cached = cache.get(state);
        if (cached != null) {
            return cached;
        }
        AcousticMaterial material = resolve(state, level, pos);
        if (cache.size() >= CACHE_LIMIT) {
            // Start over rather than stop caching. Leaving it full would mean recomputing a collision
            // shape on every single lookup from here on, which is far worse than an occasional reset.
            cache.clear();
        }
        cache.put(state, material);
        return material;
    }

    /** Block states are shared across worlds, but the shapes behind them are not. */
    public void clearCache() {
        cache.clear();
    }

    private AcousticMaterial resolve(BlockState state, BlockGetter level, BlockPos pos) {
        if (state.isAir()) {
            return AcousticMaterial.TRANSPARENT;
        }

        String blockId = String.valueOf(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
        // Before any shape test, because a barrier is a fully solid block that has to behave as
        // though it were not there at all.
        if (definitions.isTransparent(blockId)) {
            return AcousticMaterial.TRANSPARENT;
        }

        // Only the key is needed, so this never touches the registry: block sound sets are data-driven
        // now and resolving one to its value would need registry access the tracer does not have.
        Optional<ResourceKey<BlockSoundSet>> soundSet = state.getSounds();
        if (soundSet.isEmpty()) {
            return AcousticMaterial.TRANSPARENT;
        }

        AcousticMaterial base = definitions.resolve(blockId, surfaceKeys.get(soundSet.get()));
        if (base.isTransparent() || base.mode() == AcousticMaterial.Mode.PASS_THROUGH) {
            return base;
        }

        // A full cube is the common case and the only one worth a fast path; everything else is scaled
        // by how much of its cube it actually fills, which covers slabs, stairs, panes, bars, fences,
        // carpets and plants without naming any of them.
        //
        // Note this asks about the collision shape, not canOcclude(): the latter is a rendering
        // property that slabs and stairs inherit from the block they are cut from, so it answers true
        // for them and would charge a half-height block for a whole one.
        if (state.isCollisionShapeFullBlock(level, pos)) {
            return base;
        }
        VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) {
            return AcousticMaterial.TRANSPARENT;
        }
        float occupancy = boundsVolume(shape.bounds());
        if (occupancy < PASS_THROUGH_OCCUPANCY) {
            return base.asPassThrough(occupancy * 2f);
        }
        return base.asReflector(occupancy);
    }

    private static float boundsVolume(AABB bounds) {
        double volume = (bounds.maxX - bounds.minX) * (bounds.maxY - bounds.minY) * (bounds.maxZ - bounds.minZ);
        return (float) Math.clamp(volume, 0.0, 1.0);
    }

    /**
     * Keyed by the block's sound set, which is the closest thing vanilla has to a material. A sound set
     * missing from here (including a modded or datapack one) falls back to the block's own entry or the
     * defaults in {@code materials.json}.
     */
    private static Map<ResourceKey<BlockSoundSet>, String> buildSurfaceKeys() {
        Map<ResourceKey<BlockSoundSet>, String> keys = new HashMap<>();

        put(
                keys,
                "metal",
                BlockSoundSets.METAL,
                BlockSoundSets.NETHERITE_BLOCK,
                BlockSoundSets.ANVIL,
                BlockSoundSets.CHAIN);
        put(
                keys,
                "metal",
                BlockSoundSets.LODESTONE,
                BlockSoundSets.COPPER,
                BlockSoundSets.COPPER_BULB,
                BlockSoundSets.COPPER_GRATE);
        put(
                keys,
                "metal",
                BlockSoundSets.IRON,
                BlockSoundSets.COPPER_GOLEM_STATUE,
                BlockSoundSets.HEAVY_CORE,
                BlockSoundSets.VAULT);

        put(
                keys,
                "polished_stone",
                BlockSoundSets.POLISHED_DEEPSLATE,
                BlockSoundSets.POLISHED_TUFF,
                BlockSoundSets.TUFF_BRICKS);
        put(
                keys,
                "polished_stone",
                BlockSoundSets.DEEPSLATE_BRICKS,
                BlockSoundSets.DEEPSLATE_TILES,
                BlockSoundSets.AMETHYST_BLOCK);
        put(keys, "polished_stone", BlockSoundSets.CALCITE, BlockSoundSets.RESIN_BRICKS);
        put(keys, "polished_stone", BlockSoundSets.CHISELED_SOULSHALE);

        put(
                keys,
                "stone",
                BlockSoundSets.STONE,
                BlockSoundSets.ANCIENT_DEBRIS,
                BlockSoundSets.SPAWNER,
                BlockSoundSets.TRIAL_SPAWNER);

        put(
                keys,
                "rough_stone",
                BlockSoundSets.DEEPSLATE,
                BlockSoundSets.TUFF,
                BlockSoundSets.BASALT,
                BlockSoundSets.NETHERRACK);
        put(
                keys,
                "rough_stone",
                BlockSoundSets.NETHER_BRICKS,
                BlockSoundSets.DRIPSTONE_BLOCK,
                BlockSoundSets.POINTED_DRIPSTONE);
        put(keys, "rough_stone", BlockSoundSets.MUD_BRICKS, BlockSoundSets.NETHER_ORE, BlockSoundSets.NETHER_GOLD_ORE);
        put(keys, "rough_stone", BlockSoundSets.GILDED_BLACKSTONE, BlockSoundSets.PACKED_MUD);
        put(keys, "rough_stone", BlockSoundSets.SULFUR, BlockSoundSets.POTENT_SULFUR, BlockSoundSets.SULFUR_SPIKE);
        put(keys, "rough_stone", BlockSoundSets.CINNABAR);

        // Ice used the glass sound before it got its own sound sets.
        put(
                keys,
                "glass",
                BlockSoundSets.GLASS,
                BlockSoundSets.ICE,
                BlockSoundSets.PACKED_ICE,
                BlockSoundSets.BLUE_ICE);
        put(keys, "glass", BlockSoundSets.FROSTED_ICE, BlockSoundSets.BRITTLE_ICE, BlockSoundSets.ICE_CRYSTAL);
        put(keys, "glass", BlockSoundSets.ICICLE);

        put(
                keys,
                "wood",
                BlockSoundSets.WOOD,
                BlockSoundSets.CHERRY_WOOD,
                BlockSoundSets.BAMBOO_WOOD,
                BlockSoundSets.NETHER_WOOD);
        put(
                keys,
                "wood",
                BlockSoundSets.LADDER,
                BlockSoundSets.STEM,
                BlockSoundSets.WART_BLOCK,
                BlockSoundSets.HANGING_SIGN);
        put(keys, "wood", BlockSoundSets.NETHER_WOOD_HANGING_SIGN, BlockSoundSets.BAMBOO_WOOD_HANGING_SIGN);
        put(keys, "wood", BlockSoundSets.CHERRY_WOOD_HANGING_SIGN, BlockSoundSets.SHELF, BlockSoundSets.CREAKING_HEART);

        put(keys, "light_wood", BlockSoundSets.BAMBOO, BlockSoundSets.BAMBOO_SAPLING, BlockSoundSets.SCAFFOLDING);
        put(keys, "light_wood", BlockSoundSets.CHISELED_BOOKSHELF, BlockSoundSets.MANGROVE_ROOTS);
        put(keys, "light_wood", BlockSoundSets.MUDDY_MANGROVE_ROOTS);

        put(keys, "organic", BlockSoundSets.CORAL_BLOCK, BlockSoundSets.SHROOMLIGHT, BlockSoundSets.BONE_BLOCK);
        put(keys, "organic", BlockSoundSets.FROGLIGHT, BlockSoundSets.SCULK, BlockSoundSets.SCULK_CATALYST);
        put(keys, "organic", BlockSoundSets.SCULK_SENSOR, BlockSoundSets.SCULK_SHRIEKER, BlockSoundSets.RESIN);
        put(keys, "organic", BlockSoundSets.DRIED_GHAST, BlockSoundSets.SHELF_MUSHROOM);

        put(
                keys,
                "loose",
                BlockSoundSets.SAND,
                BlockSoundSets.GRAVEL,
                BlockSoundSets.SOUL_SAND,
                BlockSoundSets.SOUL_SOIL);
        put(keys, "loose", BlockSoundSets.MUD, BlockSoundSets.SUSPICIOUS_SAND, BlockSoundSets.SUSPICIOUS_GRAVEL);

        put(keys, "earth", BlockSoundSets.GRASS, BlockSoundSets.ROOTS, BlockSoundSets.NYLIUM, BlockSoundSets.MOSS);
        put(keys, "earth", BlockSoundSets.AZALEA, BlockSoundSets.FLOWERING_AZALEA, BlockSoundSets.FUNGUS);
        put(keys, "earth", BlockSoundSets.ROOTED_DIRT, BlockSoundSets.AZALEA_LEAVES, BlockSoundSets.CHERRY_LEAVES);
        put(keys, "earth", BlockSoundSets.MOSS_CARPET, BlockSoundSets.FROGSPAWN, BlockSoundSets.POPLAR_LEAVES);

        put(keys, "foliage", BlockSoundSets.WET_GRASS, BlockSoundSets.LILY_PAD, BlockSoundSets.SWEET_BERRY_BUSH);
        put(
                keys,
                "foliage",
                BlockSoundSets.CROP,
                BlockSoundSets.HARD_CROP,
                BlockSoundSets.VINE,
                BlockSoundSets.NETHER_WART);
        put(keys, "foliage", BlockSoundSets.NETHER_SPROUTS, BlockSoundSets.WEEPING_VINES);
        put(keys, "foliage", BlockSoundSets.HANGING_ROOTS, BlockSoundSets.PINK_PETALS, BlockSoundSets.LEAF_LITTER);
        put(keys, "foliage", BlockSoundSets.SPORE_BLOSSOM, BlockSoundSets.CAVE_VINES, BlockSoundSets.GLOW_LICHEN);
        put(keys, "foliage", BlockSoundSets.BIG_DRIPLEAF, BlockSoundSets.SMALL_DRIPLEAF, BlockSoundSets.SCULK_VEIN);
        put(keys, "foliage", BlockSoundSets.CACTUS_FLOWER, BlockSoundSets.CHERRY_SAPLING, BlockSoundSets.COBWEB);
        put(keys, "foliage", BlockSoundSets.RED_SHRUB);

        put(keys, "cloth", BlockSoundSets.WOOL, BlockSoundSets.STRAW_BED);

        put(
                keys,
                "soft",
                BlockSoundSets.SLIME_BLOCK,
                BlockSoundSets.HONEY_BLOCK,
                BlockSoundSets.SPONGE,
                BlockSoundSets.WET_SPONGE);

        put(keys, "snow", BlockSoundSets.SNOW, BlockSoundSets.POWDER_SNOW);

        put(keys, "trinket", BlockSoundSets.CANDLE, BlockSoundSets.LANTERN, BlockSoundSets.SMALL_AMETHYST_BUD);
        put(keys, "trinket", BlockSoundSets.MEDIUM_AMETHYST_BUD, BlockSoundSets.LARGE_AMETHYST_BUD);
        put(
                keys,
                "trinket",
                BlockSoundSets.AMETHYST_CLUSTER,
                BlockSoundSets.DECORATED_POT,
                BlockSoundSets.DECORATED_POT_CRACKED);

        return keys;
    }

    @SafeVarargs
    private static void put(
            Map<ResourceKey<BlockSoundSet>, String> keys, String surface, ResourceKey<BlockSoundSet>... types) {
        for (ResourceKey<BlockSoundSet> type : types) {
            keys.put(type, surface);
        }
    }
}
