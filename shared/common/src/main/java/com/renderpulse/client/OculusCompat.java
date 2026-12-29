package com.renderpulse.client;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Zero-overhead MethodHandle bridge to Oculus / Iris Shadow Pass, Shader Pack identity,
 * and active shader-option inspection (path tracing, TAAU/render-scale, world curvature).
 */
public final class OculusCompat {

    private static final String[] PATH_TRACING_SHADER_TOKENS = {
            "itrp", "iterationrp", "iteration_rp", "iteration-rp",
            "ptgi", "sundial", "rethinking", "voxel", "eclipse",
            "apollo", "kappa", "molly", "shrimple", "seus_pt",
            "continuum rt", "continuum_rt", "nostalgiavx", "nostalgia vx", "nostalgia_vx",
            "pathtrac", "path_trac", "path-trac"
    };

    private static boolean initialized = false;
    private static MethodHandle areShadowsHandle = null;
    private static MethodHandle isShaderPackHandle = null;
    private static MethodHandle currentPackNameHandle = null;
    private static MethodHandle currentPackHandle = null;

    private static String cachedPackName = null;
    private static boolean cachedPathTracingShader = false;

    private static Object cachedOptionPackRef = null;
    private static String cachedDepthDistortionReason = null;

    private OculusCompat() {}

    private static void ensureInit() {
        if (initialized) return;
        initialized = true;
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();

        for (String clsName : new String[]{
                "net.irisshaders.iris.shadows.ShadowRenderingState",
                "net.coderbot.iris.shadows.ShadowRenderingState"
        }) {
            try {
                Class<?> cls = Class.forName(clsName);
                Method m = cls.getMethod("areShadowsCurrentlyBeingRendered");
                areShadowsHandle = lookup.unreflect(m).asType(MethodType.methodType(boolean.class));
                break;
            } catch (Throwable ignored) {}
        }

        for (String apiName : new String[]{
                "net.irisshaders.iris.api.v0.IrisApi",
                "net.coderbot.iris.api.v0.IrisApi"
        }) {
            try {
                Class<?> api = Class.forName(apiName);
                Object inst = api.getMethod("getInstance").invoke(null);
                if (inst != null) {
                    Method m = api.getMethod("isShaderPackInUse");
                    isShaderPackHandle = lookup.unreflect(m).bindTo(inst).asType(MethodType.methodType(boolean.class));
                    if (areShadowsHandle == null) {
                        try {
                            Method sm = api.getMethod("isRenderingShadowPass");
                            areShadowsHandle = lookup.unreflect(sm).bindTo(inst).asType(MethodType.methodType(boolean.class));
                        } catch (Throwable ignored) {}
                    }
                    break;
                }
            } catch (Throwable ignored) {}
        }

        for (String irisClsName : new String[]{
                "net.irisshaders.iris.Iris",
                "net.coderbot.iris.Iris"
        }) {
            try {
                Class<?> irisCls = Class.forName(irisClsName);
                Method m = irisCls.getMethod("getCurrentPackName");
                currentPackNameHandle = lookup.unreflect(m).asType(MethodType.methodType(String.class));
                try {
                    Method pm = irisCls.getMethod("getCurrentPack");
                    currentPackHandle = lookup.unreflect(pm).asType(MethodType.methodType(Optional.class));
                } catch (Throwable ignored) {}
                break;
            } catch (Throwable ignored) {}
        }
    }

    public static boolean isRenderingShadows() {
        if (!initialized) ensureInit();
        if (areShadowsHandle == null) return false;
        try {
            return (boolean) areShadowsHandle.invokeExact();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isShaderPackInUse() {
        if (!initialized) ensureInit();
        if (isShaderPackHandle == null) return false;
        try {
            return (boolean) isShaderPackHandle.invokeExact();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String getCurrentShaderPackName() {
        if (!initialized) ensureInit();
        if (currentPackNameHandle == null) return "";
        try {
            String name = (String) currentPackNameHandle.invokeExact();
            return name != null ? name : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Returns the live Iris/Oculus ShaderPack object reference (or null when inactive).
     * Because Iris constructs a fresh ShaderPack instance on every option reload,
     * reference identity detects both pack switches AND in-pack option edits with zero overhead.
     */
    public static Object getCurrentPackToken() {
        if (!isShaderPackInUse()) return null;
        if (currentPackHandle == null) return getCurrentShaderPackName();
        try {
            Optional<?> opt = (Optional<?>) currentPackHandle.invokeExact();
            return opt != null ? opt.orElse(null) : null;
        } catch (Throwable ignored) {
            return getCurrentShaderPackName();
        }
    }

    /**
     * Compares pack identities without treating a newly-created fallback name String as a
     * different pack on every frame. Real ShaderPack objects intentionally use identity.
     */
    public static boolean samePackIdentity(Object currentToken, Object previousToken,
                                           String currentName, String previousName) {
        if (currentToken instanceof String || previousToken instanceof String) {
            return java.util.Objects.equals(currentName, previousName);
        }
        return currentToken == previousToken;
    }

    /**
     * Inspects active Iris/Oculus shader pack options (cached per ShaderPack instance) to detect
     * vertex-space or screen-space depth distortion features such as TAAU (sub-rect render scale)
     * or World Curvature that break standard projection-to-depth Hi-Z alignment.
     *
     * @return human-readable reason string if active, or {@code null} when depth projection is standard.
     */
    public static String getDepthDistortionReason() {
        if (!isShaderPackInUse()) {
            cachedOptionPackRef = null;
            cachedDepthDistortionReason = null;
            return null;
        }
        Object pack = getCurrentPackToken();
        if (pack == null || pack instanceof String) {
            return null;
        }
        if (pack == cachedOptionPackRef) {
            return cachedDepthDistortionReason;
        }
        String reason = inspectShaderPackDepthDistortion(pack);
        cachedOptionPackRef = pack;
        cachedDepthDistortionReason = reason;
        return reason;
    }

    public static boolean hasDepthDistortingShaderOption() {
        return getDepthDistortionReason() != null;
    }

    private static String inspectShaderPackDepthDistortion(Object pack) {
        try {
            Object packOptions = pack.getClass().getMethod("getShaderPackOptions").invoke(pack);
            if (packOptions == null) return null;
            Object optionSet = packOptions.getClass().getMethod("getOptionSet").invoke(packOptions);
            Object optionValues = packOptions.getClass().getMethod("getOptionValues").invoke(packOptions);
            if (optionSet == null || optionValues == null) return null;

            Object boolMapObj = optionSet.getClass().getMethod("getBooleanOptions").invoke(optionSet);
            Object strMapObj = optionSet.getClass().getMethod("getStringOptions").invoke(optionSet);
            Method getBoolOrDef = optionValues.getClass().getMethod("getBooleanValueOrDefault", String.class);
            Method getStrOrDef = optionValues.getClass().getMethod("getStringValueOrDefault", String.class);

            boolean hasTaauBool = false;
            boolean hasUpscaleToggleBool = false;
            boolean upscaleToggleEnabled = false;
            boolean hasWorldCurvatureBool = false;
            boolean worldCurvatureEnabled = false;
            String dimCurvatureEnabledKey = null;

            if (boolMapObj instanceof Map<?, ?> boolMap) {
                for (Object kObj : boolMap.keySet()) {
                    if (!(kObj instanceof String key)) continue;
                    String up = key.toUpperCase(Locale.ROOT);
                    if (isSubPassOptionKey(up)) continue;

                    boolean enabled = Boolean.TRUE.equals(getBoolOrDef.invoke(optionValues, key));
                    if (isTaauOrUpscaleToggleKey(up)) {
                        if (up.equals("TAAU") || up.equals("TAA_U") || up.equals("USE_TAAU")
                                || up.equals("TAAU_ENABLED") || up.equals("ENABLE_TAAU")) {
                            hasTaauBool = true;
                        }
                        hasUpscaleToggleBool = true;
                        if (enabled) {
                            upscaleToggleEnabled = true;
                            return "TAAU/Upscale (" + key + "=ON)";
                        }
                    } else if (up.equals("WORLD_CURVATURE") || up.equals("CURVATURE") || up.equals("CURVED_WORLD")) {
                        hasWorldCurvatureBool = true;
                        if (enabled) {
                            worldCurvatureEnabled = true;
                            return "World Curvature (" + key + "=ON)";
                        }
                    } else if (up.equals("OVERWORLD_CURVATURE") || up.equals("NETHER_CURVATURE") || up.equals("END_CURVATURE")) {
                        if (enabled && dimCurvatureEnabledKey == null) {
                            dimCurvatureEnabledKey = key;
                        }
                    } else if (up.equals("ACID_SHADERS") || up.equals("ACID_SHADER")
                            || up.equals("ACID") || up.equals("ANIMAL_CROSSING")) {
                        if (enabled) {
                            return "Vertex Distortion (" + key + "=ON)";
                        }
                    }
                }
            }

            if (dimCurvatureEnabledKey != null && (!hasWorldCurvatureBool || worldCurvatureEnabled)) {
                return "World Curvature (" + dimCurvatureEnabledKey + "=ON)";
            }

            if (strMapObj instanceof Map<?, ?> strMap) {
                for (Object kObj : strMap.keySet()) {
                    if (!(kObj instanceof String key)) continue;
                    String up = key.toUpperCase(Locale.ROOT);
                    if (isSubPassOptionKey(up)) continue;

                    if (up.equals("TAAU_RENDER_SCALE")) {
                        if (!hasTaauBool) {
                            float val = parseFloatSafe(getStrOrDef.invoke(optionValues, key));
                            if (val > 0.05f && val < 0.995f) {
                                return "TAAU Scale (" + key + "=" + val + ")";
                            }
                        }
                    } else if (up.equals("RENDER_SCALE") || up.equals("RESOLUTION_SCALE")
                            || up.equals("INTERNAL_RENDER_SCALE") || up.equals("UPSCALING_SCALE")
                            || up.equals("UPSCALE_SCALE")) {
                        if (!hasUpscaleToggleBool || upscaleToggleEnabled) {
                            float val = parseFloatSafe(getStrOrDef.invoke(optionValues, key));
                            if (val > 0.05f && val < 0.995f) {
                                return "Render Scale (" + key + "=" + val + ")";
                            }
                        }
                    } else if (up.equals("WORLD_CURVATURE_SIZE") || up.equals("CURVATURE_SIZE")) {
                        if (!hasWorldCurvatureBool) {
                            float val = parseFloatSafe(getStrOrDef.invoke(optionValues, key));
                            if (Float.isFinite(val) && Math.abs(val) > 0.001f) {
                                return "World Curvature (" + key + "=" + val + ")";
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
        return null;
    }

    private static boolean isSubPassOptionKey(String up) {
        return up.contains("CLOUD") || up.contains("SHADOW") || up.contains("BLOOM")
                || up.contains("VL_") || up.contains("_VL") || up.contains("FOG")
                || up.contains("WATER") || up.contains("DOF") || up.contains("REFLECT")
                || up.contains("AO") || up.contains("POM") || up.contains("PARTICLE")
                || up.contains("SKY") || up.contains("SUN") || up.contains("MOON")
                || up.contains("LIGHT") || up.contains("STAR") || up.contains("AURORA")
                || up.contains("NOISE") || up.contains("VOXEL") || up.contains("HIGHLIGHT");
    }

    private static boolean isTaauOrUpscaleToggleKey(String up) {
        return up.equals("TAAU") || up.equals("TAA_U") || up.equals("USE_TAAU")
                || up.equals("TAAU_ENABLED") || up.equals("ENABLE_TAAU")
                || up.equals("TEMPORAL_UPSCALING") || up.equals("TAA_UPSCALING")
                || up.equals("TAA_UPSCALE") || up.equals("FSR") || up.equals("FSR1")
                || up.equals("FSR2") || up.equals("USE_FSR") || up.equals("FSR_ENABLED")
                || up.equals("UPSCALING") || up.equals("UPSCALE")
                || up.equals("INTERNAL_UPSCALING") || up.equals("RENDER_SCALING")
                || up.equals("DYNAMIC_RESOLUTION");
    }

    private static float parseFloatSafe(Object valObj) {
        if (!(valObj instanceof String s) || s.isEmpty()) return Float.NaN;
        try {
            return Float.parseFloat(s.trim());
        } catch (NumberFormatException ignored) {
            return Float.NaN;
        }
    }

    /**
     * Detects path-tracing / voxel-GI / heavy compute shader packs (e.g. IterationRP, Eclipse,
     * Sundial, Rethinking Voxels, SEUS PTGI) where 1-frame chunk edge culling during camera
     * rotation can leak sky radiance into temporal GI buffers.
     */
    public static boolean isPathTracingOrVoxelGiShader() {
        if (!isShaderPackInUse()) return false;
        String name = getCurrentShaderPackName();
        if (name.equals(cachedPackName)) {
            return cachedPathTracingShader;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        boolean matched = false;
        for (String token : PATH_TRACING_SHADER_TOKENS) {
            if (lower.contains(token)) {
                matched = true;
                break;
            }
        }
        cachedPackName = name;
        cachedPathTracingShader = matched;
        return matched;
    }
}
