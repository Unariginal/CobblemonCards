package com.howlite.cobblemoncards.render;

import com.cobblemon.mod.common.client.gui.PokemonGuiUtilsKt;
import com.cobblemon.mod.common.client.gui.ProfileTransformType;
import com.cobblemon.mod.common.client.render.ModelAssetVariation;
import com.cobblemon.mod.common.client.render.VaryingRenderableResolver;
import com.cobblemon.mod.common.client.render.models.blockbench.FloatingState;
import com.cobblemon.mod.common.client.render.models.blockbench.repository.VaryingModelRepository;
import com.cobblemon.mod.common.entity.PoseType;
import com.cobblemon.mod.common.pokemon.FormData;
import com.cobblemon.mod.common.pokemon.RenderablePokemon;
import com.cobblemon.mod.common.pokemon.Species;
import com.howlite.cobblemoncards.util.CardUtil;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Quaternionf;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Card portraits drawn at runtime from the Pokémon models Cobblemon has loaded on this client.
 *
 * <p>The mod ships no Pokémon artwork. Each portrait is rendered once from Cobblemon's model
 * repository (which is filled from resource packs, including a server's resource pack) into an
 * offscreen framebuffer, copied into a {@link DynamicTexture} and cached.</p>
 *
 * <p>Rendering happens in {@link #processQueue()}, called at the very start of each frame, never
 * inside a card render: Cobblemon draws into Minecraft's shared buffer source, which a card render
 * would already be filling. Until its portrait is ready, a card shows a transparent placeholder.</p>
 *
 * <p>The texture keeps the layout of the old bundled sprites so the card renderer's UVs are
 * unchanged: the picture fills the top-left {@code CONTENT_W×CONTENT_H} (4:3) of a
 * {@code TEX_W×TEX_H} (3:2) texture, the same proportions as a 40×30 sprite in a 48×32 canvas.</p>
 */
public final class PokemonPortraitCache {

    /** Picture area, 3× the old 40×30 sprites. */
    private static final int CONTENT_W = 120;
    private static final int CONTENT_H = 90;
    /** Texture size, 3× the old 48×32 canvas. */
    private static final int TEX_W = 144;
    private static final int TEX_H = 96;

    /** Portraits rendered per frame at most, so opening a full binder doesn't stall one frame. */
    private static final int RENDERS_PER_FRAME = 3;
    /** Portraits kept on the GPU (about 55 KB each). Least recently used ones are released. */
    private static final int MAX_CACHED = 384;
    /** A portrait whose species isn't known yet (e.g. before the server syncs addon species) is retried after this. */
    private static final long RETRY_MS = 5_000L;

    /**
     * Offscreen canvas, 3× the picture area in each direction. Each portrait takes two renders:
     * a small measuring render shows where Cobblemon's profile transform puts this model, then a
     * second render places it exactly so it fills {@link #FILL} of a {@link #RENDER_RESOLUTION}×
     * picture-sized box in the middle of the canvas. {@link #fitToPicture} trims and shrinks that
     * into the card window.
     */
    private static final int CANVAS_W = CONTENT_W * 3;
    private static final int CANVAS_H = CONTENT_H * 3;
    private static final float RENDER_RESOLUTION = 2.0f;
    /** Share of the card window the model fills along its limiting side. */
    private static final float FILL = 0.92f;
    /** First measuring scale, and how much it shrinks while the model still falls off the canvas. */
    private static final float PROBE_SCALE = 1.0f;
    private static final float PROBE_SHRINK = 4.0f;
    private static final int PROBE_ATTEMPTS = 5;

    // Pose, matching Cobblemon's summary-screen model widget.
    private static final float PROFILE_SCALE = 20.0f;
    private static final float ROT_X = 13.0f;
    private static final float ROT_Y = 35.0f;

    private static final ResourceLocation PLACEHOLDER =
            ResourceLocation.fromNamespaceAndPath("cobblemon-cards", "dynamic/portrait_placeholder");
    private static boolean placeholderRegistered = false;

    private record Key(String pokemonId, boolean shiny) {}

    private static final class Entry {
        DynamicTexture texture;
        ResourceLocation location;
        long failedAt = -1L;
    }

    /** Access-ordered so iteration starts at the least recently used entry. Render thread only. */
    private static final LinkedHashMap<Key, Entry> CACHE = new LinkedHashMap<>(64, 0.75f, true);
    private static final ArrayDeque<Key> QUEUE = new ArrayDeque<>();
    private static final Set<Key> QUEUED = new HashSet<>();

    private static TextureTarget target;
    private static boolean overlayWasShown = false;
    private static int textureCounter = 0;

    private PokemonPortraitCache() {}

    /**
     * Returns the portrait texture for this card's Pokémon, or a transparent placeholder while it is
     * queued for rendering. Call from the render thread.
     */
    public static ResourceLocation get(String pokemonId, boolean shiny) {
        Key key = new Key(pokemonId.toLowerCase(Locale.ROOT), shiny);
        Entry entry = CACHE.get(key);
        if (entry != null) {
            if (entry.location != null) return entry.location;
            if (System.currentTimeMillis() - entry.failedAt < RETRY_MS) return placeholder();
            CACHE.remove(key);
        }
        if (QUEUED.add(key)) QUEUE.add(key);
        return placeholder();
    }

    /** Called at the start of every frame from {@code GameRendererMixin}. */
    public static void processQueue() {
        Minecraft mc = Minecraft.getInstance();

        // Every resource reload (F3+T, a server resource pack, changing packs) shows the loading
        // overlay. Once it closes, Cobblemon's model repository holds the new models: re-render.
        if (mc.getOverlay() != null) {
            overlayWasShown = true;
            return;
        }
        if (overlayWasShown) {
            overlayWasShown = false;
            clear();
            return;
        }

        if (mc.level == null) {
            if (!CACHE.isEmpty() || !QUEUE.isEmpty()) clear();
            return;
        }
        if (QUEUE.isEmpty()) return;

        for (int i = 0; i < RENDERS_PER_FRAME && !QUEUE.isEmpty(); i++) {
            Key key = QUEUE.poll();
            QUEUED.remove(key);
            Entry entry = new Entry();
            NativeImage image = renderPortrait(key);
            if (image != null) {
                entry.texture = new DynamicTexture(image);
                entry.texture.setFilter(true, false);
                entry.location = ResourceLocation.fromNamespaceAndPath(
                        "cobblemon-cards", "dynamic/portrait_" + (textureCounter++));
                mc.getTextureManager().register(entry.location, entry.texture);
            } else {
                entry.failedAt = System.currentTimeMillis();
            }
            CACHE.put(key, entry);
        }
        evictOverflow();
    }

    /** Releases every cached portrait; they are re-rendered on next use. */
    public static void clear() {
        Minecraft mc = Minecraft.getInstance();
        for (Entry entry : CACHE.values()) {
            if (entry.location != null) mc.getTextureManager().release(entry.location);
        }
        CACHE.clear();
        QUEUE.clear();
        QUEUED.clear();
    }

    private static void evictOverflow() {
        Minecraft mc = Minecraft.getInstance();
        Iterator<Map.Entry<Key, Entry>> it = CACHE.entrySet().iterator();
        while (CACHE.size() > MAX_CACHED && it.hasNext()) {
            Entry entry = it.next().getValue();
            if (entry.location != null) mc.getTextureManager().release(entry.location);
            it.remove();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------------------------------

    private static NativeImage renderPortrait(Key key) {
        RenderablePokemon renderable = toRenderable(key.pokemonId(), key.shiny());
        if (renderable == null) return null;

        try {
            // 1. Measure. With an orthographic projection a point lands at origin + scale × p, so a
            //    small render whose outline doesn't touch the canvas edge tells us the model's
            //    exact extent relative to its origin. Shrink until it fits entirely.
            float originX = CANVAS_W / 2.0f, originY = CANVAS_H / 2.0f;
            float probeScale = PROBE_SCALE;
            int[] box = null;
            for (int attempt = 0; attempt < PROBE_ATTEMPTS; attempt++) {
                try (NativeImage probe = draw(renderable, originX, originY, probeScale)) {
                    box = bounds(probe);
                }
                if (box != null && !touchesEdge(box)) break;
                box = null;
                probeScale /= PROBE_SHRINK;
            }
            if (box == null) {
                com.howlite.cobblemoncards.CobblemonCards.LOGGER.debug(
                        "Card portrait for {} could not be measured; will retry", key.pokemonId());
                return null;
            }

            // Model extent in "scale 1" units, relative to the origin (+1 px to cover rounding).
            float left = (box[0] - originX) / probeScale, right = (box[2] + 1 - originX) / probeScale;
            float top = (box[1] - originY) / probeScale, bottom = (box[3] + 1 - originY) / probeScale;

            // 2. Render so that extent fills the target box, centred on the canvas.
            float targetW = CONTENT_W * RENDER_RESOLUTION * FILL;
            float targetH = CONTENT_H * RENDER_RESOLUTION * FILL;
            float scale = Math.min(targetW / (right - left), targetH / (bottom - top));
            float finalX = CANVAS_W / 2.0f - scale * (left + right) / 2.0f;
            float finalY = CANVAS_H / 2.0f - scale * (top + bottom) / 2.0f;

            try (NativeImage canvas = draw(renderable, finalX, finalY, scale)) {
                return fitToPicture(canvas);
            }
        } catch (Throwable t) {
            com.howlite.cobblemoncards.CobblemonCards.LOGGER.warn(
                    "Could not render card portrait for {}", key.pokemonId(), t);
            return null;
        }
    }

    /** Draws the model with its origin at (x, y) on the canvas and returns the canvas pixels. */
    private static NativeImage draw(RenderablePokemon renderable, float x, float y, float scale) {
        Minecraft mc = Minecraft.getInstance();
        if (target == null) {
            target = new TextureTarget(CANVAS_W, CANVAS_H, true, Minecraft.ON_OSX);
        }
        target.setClearColor(0f, 0f, 0f, 0f);
        target.clear(Minecraft.ON_OSX);
        target.bindWrite(true);

        Matrix4fStack modelView = RenderSystem.getModelViewStack();
        RenderSystem.backupProjectionMatrix();
        modelView.pushMatrix();
        try {
            // Same projection as the GUI, with the canvas pixels as GUI units.
            RenderSystem.setProjectionMatrix(
                    new Matrix4f().setOrtho(0f, CANVAS_W, CANVAS_H, 0f, 1000f, 21000f),
                    VertexSorting.ORTHOGRAPHIC_Z);
            modelView.identity();
            modelView.translate(0f, 0f, -11000f);
            RenderSystem.applyModelViewMatrix();
            FogRenderer.setupNoFog();
            RenderSystem.enableDepthTest();

            PoseStack poses = new PoseStack();
            poses.translate(x, y, 0f);
            poses.scale(scale, scale, scale);
            Quaternionf rotation = new Quaternionf().rotationXYZ(
                    (float) Math.toRadians(ROT_X), (float) Math.toRadians(ROT_Y), 0f);

            PokemonGuiUtilsKt.drawProfilePokemon(
                    renderable, poses, rotation, PoseType.PROFILE, new FloatingState(),
                    0f, PROFILE_SCALE, ProfileTransformType.SUMMARY, false,
                    1f, 1f, 1f, 1f, 0f, 0f, 13); // same values as Cobblemon's summary widget
            mc.renderBuffers().bufferSource().endBatch();

            NativeImage canvas = new NativeImage(CANVAS_W, CANVAS_H, false);
            RenderSystem.bindTexture(target.getColorTextureId());
            canvas.downloadTexture(0, false);
            canvas.flipY(); // GL rows start at the bottom
            return canvas;
        } finally {
            modelView.popMatrix();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.restoreProjectionMatrix();
            mc.getMainRenderTarget().bindWrite(true);
        }
    }

    /** Bounding box {minX, minY, maxX, maxY} of the drawn pixels, or {@code null} if none. */
    private static int[] bounds(NativeImage canvas) {
        int minX = CANVAS_W, minY = CANVAS_H, maxX = -1, maxY = -1;
        for (int y = 0; y < CANVAS_H; y++) {
            for (int x = 0; x < CANVAS_W; x++) {
                if ((canvas.getPixelRGBA(x, y) >>> 24) != 0) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        return maxX < 0 ? null : new int[] {minX, minY, maxX, maxY};
    }

    private static boolean touchesEdge(int[] box) {
        return box[0] <= 0 || box[1] <= 0 || box[2] >= CANVAS_W - 1 || box[3] >= CANVAS_H - 1;
    }

    /**
     * Crops the canvas to what the model actually covers, then scales it (down only, so it stays
     * sharp) to fill {@link #FILL} of the card window and centres it. Everything outside the
     * picture area stays transparent, as in the old padded sprites. Returns {@code null} if
     * nothing was drawn, e.g. the model isn't loaded yet.
     */
    private static NativeImage fitToPicture(NativeImage canvas) {
        int[] box = bounds(canvas);
        if (box == null) return null;
        int minX = box[0], minY = box[1], maxX = box[2], maxY = box[3];

        int boxW = maxX - minX + 1;
        int boxH = maxY - minY + 1;
        float fit = Math.min(1.0f, Math.min(FILL * CONTENT_W / boxW, FILL * CONTENT_H / boxH));
        int outW = Math.max(1, Math.round(boxW * fit));
        int outH = Math.max(1, Math.round(boxH * fit));
        int offX = (CONTENT_W - outW) / 2;
        int offY = (CONTENT_H - outH) / 2;

        NativeImage result = new NativeImage(TEX_W, TEX_H, true); // zero-filled: transparent
        try (NativeImage scaled = new NativeImage(outW, outH, false)) {
            canvas.resizeSubRectTo(minX, minY, boxW, boxH, scaled);
            for (int y = 0; y < outH; y++) {
                for (int x = 0; x < outW; x++) {
                    result.setPixelRGBA(offX + x, offY + y, scaled.getPixelRGBA(x, y));
                }
            }
        }
        return result;
    }

    private static ResourceLocation placeholder() {
        if (!placeholderRegistered) {
            NativeImage blank = new NativeImage(16, 16, true); // zero-filled: fully transparent
            Minecraft.getInstance().getTextureManager().register(PLACEHOLDER, new DynamicTexture(blank));
            placeholderRegistered = true;
        }
        return PLACEHOLDER;
    }

    // ---------------------------------------------------------------------------------------------
    // Card id → Cobblemon species and aspects
    // ---------------------------------------------------------------------------------------------

    /**
     * Turns a card's Pokémon id (e.g. {@code vulpix_alolan}, {@code charizard_mega_x},
     * {@code tauros_paldean_combat}) into a species plus the aspects Cobblemon uses to choose
     * the model and texture. The form suffix is matched against the species' own forms, so forms
     * added by addons or datapacks work without a table here.
     */
    static RenderablePokemon toRenderable(String pokemonId, boolean shiny) {
        String id = pokemonId.toLowerCase(Locale.ROOT);

        Species species = CardUtil.getSpecies(id);
        String suffix = "";
        if (species == null) {
            // Strip trailing segments until a species matches: "tauros_paldean_combat" → "tauros".
            String[] parts = id.split("[_-]");
            for (int n = parts.length - 1; n >= 1 && species == null; n--) {
                String base = String.join("_", java.util.Arrays.copyOfRange(parts, 0, n));
                species = CardUtil.getSpecies(base);
                if (species != null) {
                    suffix = String.join("_", java.util.Arrays.copyOfRange(parts, n, parts.length));
                }
            }
        }
        if (species == null) return null;

        Set<String> aspects = new HashSet<>();
        if (!suffix.isEmpty()) {
            FormData form = findForm(species, suffix);
            if (form != null) {
                aspects.addAll(form.getAspects());
            } else {
                // Not a declared form: pass the suffix on as an aspect, which is how variants such
                // as Unown letters or addon appearances are usually selected.
                aspects.add(suffix);
                aspects.add(suffix.replace('_', '-'));
            }
        }
        if (shiny) aspects.add("shiny");
        addRequiredAspects(species, aspects);

        return new RenderablePokemon(species, aspects, ItemStack.EMPTY);
    }

    /**
     * Makes sure the loaded model definitions can resolve a poser, model and texture for these
     * aspects. A variation applies when all of its aspects are present; if none of the applying
     * variations supplies one of the three, the aspects of the simplest variation that does are
     * added.
     *
     * <p>Real Pokémon always carry the aspects of their species features (Xerneas gets
     * {@code neutral-mode} from {@code life_mode}), and some resource packs only define
     * variations for those, with no plain fallback. A card has no such features, so without this
     * Cobblemon finds no model and draws nothing. Reading the loaded variations, not a table,
     * keeps this working for any resource pack, including a server's.</p>
     */
    private static void addRequiredAspects(Species species, Set<String> aspects) {
        VaryingRenderableResolver resolver =
                VaryingModelRepository.INSTANCE.getVariations().get(species.getResourceIdentifier());
        if (resolver == null) return;
        List<ModelAssetVariation> variations = resolver.getVariations();

        List<Function<ModelAssetVariation, Object>> parts = List.of(
                ModelAssetVariation::getPoser, ModelAssetVariation::getModel, ModelAssetVariation::getTexture);
        for (Function<ModelAssetVariation, Object> part : parts) {
            boolean supplied = false;
            for (ModelAssetVariation variation : variations) {
                if (part.apply(variation) != null && aspects.containsAll(variation.getAspects())) {
                    supplied = true;
                    break;
                }
            }
            if (supplied) continue;

            ModelAssetVariation simplest = null;
            for (ModelAssetVariation variation : variations) {
                if (part.apply(variation) == null) continue;
                if (simplest == null || missingCount(variation, aspects) < missingCount(simplest, aspects)) {
                    simplest = variation;
                }
            }
            if (simplest != null) aspects.addAll(simplest.getAspects());
        }
    }

    private static int missingCount(ModelAssetVariation variation, Set<String> aspects) {
        int missing = 0;
        for (String aspect : variation.getAspects()) {
            if (!aspects.contains(aspect)) missing++;
        }
        return missing;
    }

    private static FormData findForm(Species species, String suffix) {
        String wanted = normalize(suffix);
        for (FormData form : species.getForms()) {
            if (normalize(form.getName()).equals(wanted)) return form;
            for (String aspect : form.getAspects()) {
                if (normalize(aspect).equals(wanted)) return form;
            }
        }
        // Card ids use "gmax"/"gigantamax" and "mega" while forms may be named "Gmax", "Mega-X", etc.
        if (wanted.equals("gigantamax")) return findForm(species, "gmax");
        return null;
    }

    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }
}
