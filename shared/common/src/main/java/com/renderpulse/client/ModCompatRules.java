package com.renderpulse.client;

/**
 * Loader- and version-agnostic compatibility rules for dynamic mechanical & physics-subworld mods
 * (Create & addons, Create: Aeronautics / Simulated, Valkyrien Skies 2 / Clockwork / Eureka).
 */
public final class ModCompatRules {

    public static final int SHIPYARD_BLOCK_THRESHOLD = 10_000_000;
    public static final int SHIPYARD_CHUNK_THRESHOLD = 600_000;

    private static final String[] BUILTIN_NEVER_CULL_PREFIXES = {
            "minecraft:end_portal",
            "minecraft:end_gateway",
            "minecraft:piston",
            "create:belt",
            "create:contraption",
            "create:track",
            "create:fluid_tank",
            "create:flap_display",
            "create:mechanical_arm",
            "create:mechanical_piston",
            "create:sticky_mechanical_piston",
            "create:rope_pulley",
            "create:hose_pulley",
            "create:elevator_pulley",
            "create:gantry_carriage",
            "create:gantry_shaft",
            "create:chain_conveyor",
            "create:package_frogport",
            "create:windmill_bearing",
            "create:mechanical_bearing",
            "create:clockwork_bearing",
            "create:steam_engine",
            "create:water_wheel",
            "create:large_water_wheel",
            "create:flywheel",
            "create:crushing_wheel",
            "create:sliding_door",
            "railways:",
            "createbigcannons:",
            "aeronautics:",
            "create_aeronautics:",
            "aeronautics_bundled:",
            "simulated:",
            "sable:",
            "valkyrienskies:",
            "vs_",
            "clockwork:",
            "eureka:",
            "trackwork:",
            "buildinggadgets:",
            "buildinggadgets2:",
            "constructionwand:",
            "buildingwands:",
            "effortlessbuilding:"
    };

    private static final String[] CREATE_SHADOW_DETAIL_IDS = {
            "create:fluid_tank",
            "create:blaze_burner",
            "create:basin",
            "create:depot",
            "create:funnel",
            "create:chute",
            "create:mechanical_crafter",
            "create:spout",
            "create:item_drain",
            "create:mechanical_arm",
            "create:deployer",
            "create:steam_whistle",
            "create:hose_pulley",
            "create:elevator_pulley"
    };

    private static final String[] DYNAMIC_ECOSYSTEM_ID_PREFIXES = {
            "create:",
            "create_",
            "createaddition:",
            "createbigcannons:",
            "createdieselgenerators:",
            "createlowheated:",
            "createoreexcavation:",
            "createutilities:",
            "createteleporters:",
            "createframed:",
            "createsifter:",
            "createstuffadditions:",
            "createenchantablemachinery:",
            "copycats:",
            "railways:",
            "interiors:",
            "design_decor:",
            "bellsandwhistles:",
            "sliceanddice:",
            "petrolsparts:",
            "destroy:",
            "tfmg:",
            "aeronautics:",
            "create_aeronautics:",
            "aeronautics_bundled:",
            "simulated:",
            "sable:",
            "landlord:",
            "offroad:",
            "valkyrienskies:",
            "vs_",
            "clockwork:",
            "eureka:",
            "trackwork:",
            "tournament:",
            "drivebywire:",
            "starlance:",
            "celestech:",
            "celestech_",
            "tacz:",
            "slashblade:",
            "buildinggadgets:",
            "buildinggadgets2:",
            "constructionwand:",
            "buildingwands:",
            "effortlessbuilding:",
            "mekanism:basic_logistical_transporter",
            "mekanism:advanced_logistical_transporter",
            "mekanism:elite_logistical_transporter",
            "mekanism:ultimate_logistical_transporter",
            "mekanism:restrictive_transporter",
            "mekanism:diversion_transporter"
    };

    private static final String[] DYNAMIC_RENDERER_PKG_PREFIXES = {
            "com.simibubi.create.",
            "net.createmod.",
            "com.jozufozu.flywheel.",
            "dev.engine_room.flywheel.",
            "dev.eriksonn.aeronautics.",
            "dev.simulated_team.simulated.",
            "dev.ryanhcode.offroad.",
            "dev.ryanhcode.sable.",
            "com.eriksonn.createaeronautics.",
            "com.simibubi.simulated.",
            "org.valkyrienskies.",
            "dev.ryanhcode.",
            "software.bernie.geckolib.",
            "software.bernie.geckolib3.",
            "mod.azure.azurelib.",
            "com.rushonly.",
            "com.tacz.",
            "mods.flammpfeil.slashblade."
    };

    // Cache class-only decisions without retaining mod class loaders. IDs are instance specific.
    private static final ClassValue<Boolean> DYNAMIC_RENDERER = classRule(ModCompatRules::matchesRendererClass);
    private static final ClassValue<Boolean> DYNAMIC_ENTITY = classRule(ModCompatRules::matchesEntityClass);

    private static ClassValue<Boolean> classRule(java.util.function.Predicate<Class<?>> rule) {
        return new ClassValue<>() {
            @Override
            protected Boolean computeValue(Class<?> type) {
                try {
                    return rule.test(type);
                } catch (LinkageError | SecurityException unavailable) {
                    // Incomplete optional dependencies: avoid freezing or culling unknown renderers.
                    return true;
                }
            }
        };
    }

    private ModCompatRules() {}

    public static boolean isShipyardBlockCoords(int x, int z) {
        return Math.abs(x) >= SHIPYARD_BLOCK_THRESHOLD || Math.abs(z) >= SHIPYARD_BLOCK_THRESHOLD;
    }

    public static boolean isShipyardChunkCoords(int chunkX, int chunkZ) {
        return Math.abs(chunkX) >= SHIPYARD_CHUNK_THRESHOLD || Math.abs(chunkZ) >= SHIPYARD_CHUNK_THRESHOLD;
    }

    public static boolean isBuiltinNeverCullId(String id) {
        if (id == null || id.isEmpty()) return false;
        for (String p : BUILTIN_NEVER_CULL_PREFIXES) {
            if (id.equals(p) || id.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isLegacyCreateDetailOverride(String id) {
        return "create:belt".equals(id)
                || "create:funnel".equals(id)
                || "create:chute".equals(id)
                || "create:mechanical_crafter".equals(id);
    }

    public static boolean isCreateShadowDetailId(String id) {
        if (id == null || id.isEmpty()) return false;
        for (String s : CREATE_SHADOW_DETAIL_IDS) {
            if (s.equals(id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Identifies dynamic mechanical, skeletal-animated, and physics-subworld BlockEntityRenderers
     * (Create, Aeronautics, VS2, GeckoLib, AzureLib, CelesTech, and addons extending their base
     * renderers/interfaces) that rely on SuperByteBuffer, bone matrix mutations, UV scrolling,
     * direct GL/custom shaders, or subworld transforms and must never be probed or frozen inside
     * a static world-space VBO cache.
     */
    public static boolean isDynamicEcosystemBer(String typeId, Class<?> rendererClass) {
        if (typeId != null && !typeId.isEmpty()) {
            for (String p : DYNAMIC_ECOSYSTEM_ID_PREFIXES) {
                if (typeId.equals(p) || typeId.startsWith(p)) {
                    return true;
                }
            }
        }
        return rendererClass != null && DYNAMIC_RENDERER.get(rendererClass);
    }

    private static boolean matchesRendererClass(Class<?> cls) {
        while (cls != null && cls != Object.class) {
            if (matchesDynamicRendererPkg(cls.getName())) {
                return true;
            }
            for (Class<?> iface : cls.getInterfaces()) {
                if (DYNAMIC_RENDERER.get(iface)) {
                    return true;
                }
            }
            cls = cls.getSuperclass();
        }
        return false;
    }

    public static boolean isDynamicEcosystemEntity(String typeId, Class<?> entityClass) {
        if (typeId != null && !typeId.isEmpty()) {
            for (String p : DYNAMIC_ECOSYSTEM_ID_PREFIXES) {
                if (typeId.equals(p) || typeId.startsWith(p)) {
                    return true;
                }
            }
        }
        return entityClass != null && DYNAMIC_ENTITY.get(entityClass);
    }

    private static boolean matchesEntityClass(Class<?> cls) {
        while (cls != null && cls != Object.class) {
            String n = cls.getName();
            if (n.startsWith("com.simibubi.create.")
                    || n.startsWith("net.createmod.")
                    || n.startsWith("dev.eriksonn.aeronautics.")
                    || n.startsWith("dev.simulated_team.simulated.")
                    || n.startsWith("dev.ryanhcode.")
                    || n.startsWith("org.valkyrienskies.")
                    || n.startsWith("com.tacz.")
                    || n.startsWith("mods.flammpfeil.slashblade.")) {
                return true;
            }
            cls = cls.getSuperclass();
        }
        return false;
    }

    private static boolean matchesDynamicRendererPkg(String className) {
        for (String pkg : DYNAMIC_RENDERER_PKG_PREFIXES) {
            if (className.startsWith(pkg)) {
                return true;
            }
        }
        return false;
    }

}
