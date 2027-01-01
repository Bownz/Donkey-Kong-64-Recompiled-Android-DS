package io.github.bownz.dk64recomp;

import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.function.UnaryOperator;
import java.util.zip.GZIPInputStream;

/**
 * The game's own icons (melon, orange, film, golden banana, Kong weapons and instruments)
 * for the bottom screen, decoded from the player's ROM on the device. No game art ships in
 * the APK: everything here is read from the ROM the player picked (stored by the runtime as
 * DK64.z64 in the data folder). Anything that can't be found or doesn't decode as expected
 * stays null, and the caller draws its own vector icon instead.
 *
 * ROM layout (US 1.0, as documented by the DK64 decomp and randomizer projects): a pointer
 * table at 0x101C50 holds 32 tables; word t is table t's offset, word 32 + t its file count.
 * File entries are offsets from the same base (bit 31 marks a redirect to another file).
 * Table 7 is stored raw, the others gzip-compressed. Textures are RGBA5551, big-endian;
 * the sprite-style ones are stored bottom row first.
 */
final class RomIcons {
    private static final String TAG = "DK64Recomp";
    private static final long POINTER_TABLE = 0x101C50;
    private static final int TABLE_COUNT = 32;
    private static final int TEXTURES_UNCOMPRESSED = 7;
    private static final int TEXTURES_HUD = 14;
    private static final int TEXTURES_GEOMETRY = 25;

    private static final int RGBA5551 = 0, RGBA32 = 1, IA8 = 2;

    /** Where each icon lives: table, file, width, height, stored upside down. */
    private static final class Spec {
        final int table, file, width, height;
        final boolean flipped;
        final int format;       // RGBA5551, RGBA32 or IA8
        boolean lenient;        // skip the "has a solid middle" check

        Spec(int table, int file, int width, int height, boolean flipped) {
            this(table, file, width, height, flipped, RGBA5551);
        }

        Spec(int table, int file, int width, int height, boolean flipped, int format) {
            this.table = table;
            this.file = file;
            this.width = width;
            this.height = height;
            this.flipped = flipped;
            this.format = format;
        }
    }

    private static final Spec MELON = new Spec(TEXTURES_UNCOMPRESSED, 544, 48, 42, true);
    private static final Spec ORANGE = new Spec(TEXTURES_UNCOMPRESSED, 0x136, 32, 32, true);
    private static final Spec FILM = new Spec(TEXTURES_UNCOMPRESSED, 439, 48, 42, true);
    private static final Spec GOLDEN_BANANA = new Spec(TEXTURES_GEOMETRY, 5468, 44, 44, true);
    private static final Spec MEDAL = new Spec(TEXTURES_GEOMETRY, 0x156C, 44, 44, true);
    private static final Spec BLUEPRINT = new Spec(TEXTURES_GEOMETRY, 0x15FC, 48, 42, true);
    private static final Spec CROWN = new Spec(TEXTURES_GEOMETRY, 5893, 44, 44, true);
    private static final Spec KEY = new Spec(TEXTURES_GEOMETRY, 0x16F5, 44, 44, true);
    private static final Spec RAINBOW_COIN = new Spec(TEXTURES_GEOMETRY, 5963, 48, 42, true);
    private static final Spec FAIRY = new Spec(TEXTURES_GEOMETRY, 5869, 32, 32, true, RGBA32);
    // Crystal Coconut: the HUD's spinning sprite (D_global_asm_80720508, 8 frames of 40x51 in
    // table 7 from 0x177). The widest frame (most visible pixels) is the face-on one.
    private static final int CRYSTAL_FIRST = 0x177, CRYSTAL_FRAMES = 8;
    // The first-person / gun crosshair from the HUD.
    private static final Spec CROSSHAIR = new Spec(TEXTURES_HUD, 0x38, 64, 64, false, IA8);
    // Banana Coins: the face-on frame of each Kong's spinning coin (48x42 sprites; the 44x44
    // 12-frame sprites next to them are banana bunches): DK, Diddy, Lanky, Tiny, Chunky.
    private static final Spec[] COIN = {
        new Spec(TEXTURES_UNCOMPRESSED, 0xE4, 48, 42, true),
        new Spec(TEXTURES_UNCOMPRESSED, 0x104, 48, 42, true),
        new Spec(TEXTURES_UNCOMPRESSED, 0xFC, 48, 42, true),
        new Spec(TEXTURES_UNCOMPRESSED, 0xDC, 48, 42, true),
        new Spec(TEXTURES_UNCOMPRESSED, 0x10C, 48, 42, true),
    };
    // Blueprints are coloured per Kong: each Kong's 8-frame 48x42 sprite (DKBP 0x80720A34,
    // DiddyBP 0x807209EC, LankyBP 0x807207E0, TinyBP 0x80720A58, ChunkyBP 0x80720A10), frame 4.
    private static final Spec[] BLUEPRINT_BY_KONG = {
        new Spec(TEXTURES_GEOMETRY, 0x15F8 + 4, 48, 42, true),
        new Spec(TEXTURES_GEOMETRY, 0x15E8 + 4, 48, 42, true),
        new Spec(TEXTURES_GEOMETRY, 0x158F + 4, 48, 42, true),
        new Spec(TEXTURES_GEOMETRY, 0x1600 + 4, 48, 42, true),
        new Spec(TEXTURES_GEOMETRY, 0x15F0 + 4, 48, 42, true),
    };
    // Per Kong: DK, Diddy, Lanky, Tiny, Chunky.
    private static final Spec[] BANANA = {
        new Spec(TEXTURES_UNCOMPRESSED, 0xA8, 44, 44, true),
        new Spec(TEXTURES_UNCOMPRESSED, 0x98, 44, 44, true),
        new Spec(TEXTURES_UNCOMPRESSED, 0xE8, 44, 44, true),
        new Spec(TEXTURES_UNCOMPRESSED, 0xD0, 44, 44, true),
        new Spec(TEXTURES_UNCOMPRESSED, 0xF0, 44, 44, true),
    };
    private static final Spec[] WEAPON = {
        new Spec(TEXTURES_UNCOMPRESSED, 0x2A3, 40, 51, true),  // coconut
        new Spec(TEXTURES_GEOMETRY, 0x1474, 32, 32, true),     // peanut
        new Spec(TEXTURES_GEOMETRY, 0x1506, 32, 32, true),     // grape
        new Spec(TEXTURES_GEOMETRY, 0x15A3, 32, 32, true),     // feather
        new Spec(TEXTURES_GEOMETRY, 0x12E5, 32, 48, true),     // pineapple
    };
    private static final Spec[] INSTRUMENT = {
        new Spec(TEXTURES_GEOMETRY, 0x15AC, 40, 40, true),     // bongos
        new Spec(TEXTURES_GEOMETRY, 0x15AB, 40, 40, true),     // guitar
        new Spec(TEXTURES_GEOMETRY, 0x15AF, 40, 40, true),     // trombone
        new Spec(TEXTURES_GEOMETRY, 0x15AD, 40, 40, true),     // saxophone
        new Spec(TEXTURES_GEOMETRY, 0x15AE, 40, 40, true),     // triangle
    };

    // Kong faces: each is two 32x64 halves, {left, right}, for DK, Diddy, Lanky, Tiny, Chunky.
    private static final int[][] FACE_HALVES = {
        { 0x27C, 0x27B }, { 0x279, 0x27A }, { 0x277, 0x278 }, { 0x276, 0x275 }, { 0x273, 0x274 },
    };

    static volatile Bitmap melon, orange, film, goldenBanana;
    static volatile Bitmap medal, blueprint, crown, key, rainbowCoin, fairy, crosshair, crystal;
    // Per character, index 5 being Krusha (with Krusha Expansion): his face and shout are the
    // mod's art (assets/krusha), his silver collectibles and lime rounds are Chunky's and the
    // orange recoloured as the mod recolours them.
    static final Bitmap[] coin = new Bitmap[6];
    static final Bitmap[] blueprintByKong = new Bitmap[6];
    // The game's medal is gold for everyone; this is it recoloured to each Kong's colour.
    static final Bitmap[] medalByKong = new Bitmap[6];   // (Krusha has none)
    private static final int[] KONG_HUES = { -1, 0xD9383A, 0x3C78D8, 0x9B59D0, 0x4CAF50 };
    // The HUD / pause-screen health melon by quarters left: [0] = 1 quarter ... [3] = full.
    // The game draws the full one faintly behind the current one (code_10D2D0.c).
    static final Bitmap[] healthMelon = new Bitmap[4];
    static final Bitmap[] face = new Bitmap[6];
    static final Bitmap[] banana = new Bitmap[6];
    static final Bitmap[] weapon = new Bitmap[6];
    static final Bitmap[] instrument = new Bitmap[6];

    // The five keys that free Krusha: the Boss Key in each Kong's key colour, DK ... Chunky
    // (yellow, red, blue, purple, green; rekongpiled-mod/src/keys.c).
    static final Bitmap[] krushaKey = new Bitmap[5];
    private static final int[] KEY_COLOURS = { 0xFFDC2D, 0xF52D2D, 0x3269FF, 0xCD41F5, 0x41DC50 };

    // ---- Animation ----
    // The pause screen shows the items spinning, as in the game: each still above is one
    // frame of a game sprite; its other frames are found (once the game has set up its sprite
    // table) and decoded the same way.
    private static final class Animatable {
        final Bitmap still; final Spec spec; final UnaryOperator<int[]> colour;
        Animatable(Bitmap still, Spec spec, UnaryOperator<int[]> colour) { this.still = still; this.spec = spec; this.colour = colour; }
    }
    private static final java.util.List<Animatable> animatable = new java.util.ArrayList<>();
    private static final java.util.Map<Bitmap, Bitmap[]> animations = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile boolean animationsStarted;
    private static volatile long retryAt;

    private static void animate(Bitmap still, Spec spec, UnaryOperator<int[]> colour) {
        if (still != null) {
            synchronized (animatable) {
                animatable.add(new Animatable(still, spec, colour));
            }
        }
    }

    private static void animate(Bitmap still, Spec spec) {
        animate(still, spec, null);
    }

    /**
     * Finds and decodes the other frames of the stills, in the background, once the game is
     * running (its sprite table is set up then). Safe to call repeatedly.
     */
    static void ensureAnimations() {
        // (Called from the pause screen, so the game is running. GameState.frameCount() is -1
        // unless the FPS counter is on, so it can't be used to tell.)
        if (animationsStarted || !started || android.os.SystemClock.uptimeMillis() < retryAt) {
            return;
        }
        animationsStarted = true;
        new Thread(() -> {
            RandomAccessFile f = openUsRom();
            if (f == null) {
                return;
            }
            int animated = 0;
            try {
                java.util.List<Animatable> list;
                synchronized (animatable) {
                    list = new java.util.ArrayList<>(animatable);
                }
                for (Animatable a : list) {
                    int table = a.spec.table == TEXTURES_GEOMETRY ? 25 : a.spec.table;
                    int[] files = GameState.spriteFrames(table, a.spec.file, a.spec.width, a.spec.height);
                    if (files == null || files.length < 2) {
                        continue;
                    }
                    Bitmap[] frames = new Bitmap[files.length];
                    boolean ok = true;
                    for (int i = 0; i < files.length && ok; i++) {
                        Spec frame = new Spec(a.spec.table, files[i], a.spec.width, a.spec.height, a.spec.flipped, a.spec.format);
                        frame.lenient = true;   // edge-on frames are mostly empty
                        int[] argb = pixels(f, frame);
                        if (argb == null) {
                            ok = false;
                            break;
                        }
                        if (a.colour != null) {
                            argb = a.colour.apply(argb);
                        }
                        frames[i] = Bitmap.createBitmap(argb, a.spec.width, a.spec.height, Bitmap.Config.ARGB_8888);
                    }
                    if (ok) {
                        animations.put(a.still, frames);
                        animated++;
                    }
                }
            } finally {
                try {
                    f.close();
                } catch (IOException ignored) {
                }
            }
            Log.i(TAG, "Bottom screen: " + animated + " animated sprites");
            if (animated == 0) {
                // The game may not have its sprites set up yet: try again later.
                retryAt = android.os.SystemClock.uptimeMillis() + 5000;
                animationsStarted = false;
            }
        }, "DK64RomAnimations").start();
    }

    /** The frame of {@code still}'s animation to show at {@code timeMs} (the still if none). */
    static Bitmap frame(Bitmap still, long timeMs, int fps) {
        if (still == null) {
            return null;
        }
        Bitmap[] frames = animations.get(still);
        if (frames == null) {
            return still;
        }
        return frames[(int) ((timeMs * fps / 1000) % frames.length)];
    }

    /**
     * A gentle turn back and forth over the few frames either side of the front (the still),
     * slowly (a 3 s sway), so the sprite looks solid rather than flat. {@code phaseMs} offsets
     * one item from the next.
     */
    static Bitmap wobble(Bitmap still, long timeMs, long phaseMs) {
        if (still == null) {
            return null;
        }
        Bitmap[] frames = animations.get(still);
        if (frames == null) {
            return still;
        }
        int n = frames.length;
        // Just one frame either side, briskly: enough that the icon doesn't look flat.
        int w = 1;
        double s = Math.sin(2 * Math.PI * (((timeMs + phaseMs) % 1200) / 1200.0));
        int p = (int) Math.round(s * w);
        return frames[((p % n) + n) % n];
    }

    /** The whole spin once: the frame at {@code progress} (0..1) of it (the still if none). */
    static Bitmap spin(Bitmap still, float progress) {
        if (still == null) {
            return null;
        }
        Bitmap[] frames = animations.get(still);
        if (frames == null) {
            return still;
        }
        int i = (int) (progress * frames.length);
        return frames[Math.max(0, Math.min(frames.length - 1, i))];
    }

    static boolean hasAnimation(Bitmap still) {
        return still != null && animations.containsKey(still);
    }

    /** The game's data folder (holding DK64.z64), set by DK64Activity once it's known. */
    static volatile String dataDirectory;
    /** The app's assets, for Krusha's art; set along with {@link #dataDirectory}. */
    static volatile AssetManager assets;

    private static volatile boolean started;
    // A load that found nothing (e.g. the ROM was being written as the game started) is
    // tried again, but not before this time.
    private static volatile long retryLoadAt;
    private static final Paint PAINT = new Paint(Paint.FILTER_BITMAP_FLAG);
    private static final RectF DST = new RectF();
    private static final ColorFilter SHADOW = new PorterDuffColorFilter(Color.argb(64, 255, 255, 255), PorterDuff.Mode.SRC_IN);

    private RomIcons() {}

    /**
     * Starts decoding in the background once the ROM is in the data folder; calls
     * {@code onLoaded} (on that thread) when done. Safe to call repeatedly.
     */
    static void ensureLoaded(Runnable onLoaded) {
        String dataDir = dataDirectory;
        if (started || dataDir == null || android.os.SystemClock.uptimeMillis() < retryLoadAt) {
            return;
        }
        File rom = new File(dataDir, "DK64.z64");
        if (!rom.isFile()) {
            return;
        }
        started = true;
        new Thread(() -> {
            int loaded = 0;
            try (RandomAccessFile f = new RandomAccessFile(rom, "r")) {
                if (!isUsRom(f)) {
                    Log.w(TAG, "Bottom screen: ROM isn't the US release (or can't be read yet), using built-in icons for now");
                    retryLater();
                    return;
                }
                melon = load(f, MELON);
                orange = load(f, ORANGE);
                film = load(f, FILM);
                goldenBanana = load(f, GOLDEN_BANANA);
                medal = load(f, MEDAL);
                blueprint = load(f, BLUEPRINT);
                crown = load(f, CROWN);
                key = load(f, KEY);
                rainbowCoin = load(f, RAINBOW_COIN);
                fairy = load(f, FAIRY);
                crosshair = load(f, CROSSHAIR);
                crystal = loadWidestFrame(f, CRYSTAL_FIRST, CRYSTAL_FRAMES, 40, 51);
                animate(goldenBanana, GOLDEN_BANANA);
                animate(crown, CROWN);
                animate(key, KEY);
                animate(rainbowCoin, RAINBOW_COIN);
                animate(fairy, FAIRY);
                // The action buttons' items spin once when picked up (BottomScreenView), with their
                // own sprite frames where the game has them.
                animate(orange, ORANGE);
                animate(film, FILM);
                int[] medalPixels = pixels(f, MEDAL);
                int found = count(melon, orange, film, goldenBanana, medal, blueprint, crown, key, rainbowCoin, fairy, crosshair, crystal);
                for (int k = 0; k < 5; k++) {
                    coin[k] = load(f, COIN[k]);
                    if (medalPixels != null) {
                        medalByKong[k] = Bitmap.createBitmap(KONG_HUES[k] < 0 ? medalPixels : recolor(medalPixels, KONG_HUES[k]),
                            MEDAL.width, MEDAL.height, Bitmap.Config.ARGB_8888);
                    }
                    final int hue = KONG_HUES[k];
                    animate(medalByKong[k], MEDAL, hue < 0 ? null : argb -> recolor(argb, hue));
                    animate(coin[k], COIN[k]);
                    found += count(coin[k]);
                }
                for (int q = 0; q < 4; q++) {
                    // Unlike the sprites, these HUD textures are stored the right way up.
                    healthMelon[q] = load(f, new Spec(TEXTURES_HUD, 0x5A + q, 48, 42, false));
                    found += count(healthMelon[q]);
                }
                for (int k = 0; k < 5; k++) {
                    banana[k] = load(f, BANANA[k]);
                    blueprintByKong[k] = load(f, BLUEPRINT_BY_KONG[k]);
                    animate(banana[k], BANANA[k]);
                    animate(blueprintByKong[k], BLUEPRINT_BY_KONG[k]);
                    found += count(blueprintByKong[k]);
                    weapon[k] = load(f, WEAPON[k]);
                    instrument[k] = load(f, INSTRUMENT[k]);
                    animate(weapon[k], WEAPON[k]);
                    animate(instrument[k], INSTRUMENT[k]);
                    face[k] = loadFace(f, FACE_HALVES[k]);
                    found += count(banana[k], weapon[k], instrument[k], face[k]);
                }
                found += loadKrusha(f);
                Log.i(TAG, "Bottom screen: " + found + " of 57 icons loaded");
                loaded = found;
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Bottom screen: couldn't read icons from the ROM", e);
            }
            if (loaded == 0) {
                retryLater();
            }
            if (onLoaded != null) {
                onLoaded.run();
            }
        }, "DK64RomIcons").start();
    }

    /** Krusha's icons (index 5). Returns how many loaded. */
    private static int loadKrusha(RandomAccessFile f) {
        int k = GameState.KRUSHA, chunky = GameState.CHUNKY;
        banana[k] = recoloured(f, BANANA[chunky], RomIcons::silver);
        coin[k] = recoloured(f, COIN[chunky], RomIcons::silver);
        blueprintByKong[k] = recoloured(f, BLUEPRINT_BY_KONG[chunky], RomIcons::silver);
        weapon[k] = recoloured(f, ORANGE, RomIcons::lime);
        Bitmap portrait = asset("krusha/face.png");
        if (portrait != null) {
            // The art fills its square; pad it so it sits inside the round portraits.
            int size = portrait.getWidth() * 6 / 5;
            face[k] = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            new Canvas(face[k]).drawBitmap(portrait, (size - portrait.getWidth()) / 2f, (size - portrait.getHeight()) / 2f, null);
        }
        Bitmap shout = asset("krusha/shout.png");
        if (shout != null) {
            // Drawn into the middle three quarters of its texture: trim the margin.
            int w = shout.getWidth(), h = shout.getHeight();
            instrument[k] = Bitmap.createBitmap(shout, w / 8, h / 8, w * 3 / 4, h * 3 / 4);
        }
        for (int i = 0; i < krushaKey.length; i++) {
            final int colour = KEY_COLOURS[i];
            krushaKey[i] = recoloured(f, KEY, argb -> tint(argb, colour));
        }
        return count(banana[k], coin[k], blueprintByKong[k], weapon[k], face[k], instrument[k]) + count(krushaKey);
    }

    /** As the mod colours its keys: the colour's hue, keeping each texel's brightness. */
    private static int[] tint(int[] argb, int rgb) {
        int[] out = argb.clone();
        float[] target = new float[3], hsv = new float[3];
        Color.colorToHSV(rgb, target);
        for (int i = 0; i < out.length; i++) {
            int p = out[i];
            Color.colorToHSV(p, hsv);
            hsv[0] = target[0];
            hsv[1] *= target[1];
            out[i] = (p & 0xFF000000) | (Color.HSVToColor(hsv) & 0xFFFFFF);
        }
        return out;
    }

    /** A sprite (and its animation) with its colours changed. */
    private static Bitmap recoloured(RandomAccessFile f, Spec spec, UnaryOperator<int[]> colour) {
        int[] argb = pixels(f, spec);
        if (argb == null) {
            return null;
        }
        Bitmap still = Bitmap.createBitmap(colour.apply(argb), spec.width, spec.height, Bitmap.Config.ARGB_8888);
        animate(still, spec, colour);
        return still;
    }

    private static Bitmap asset(String name) {
        AssetManager a = assets;
        if (a == null) {
            return null;
        }
        try (InputStream in = a.open(name)) {
            return BitmapFactory.decodeStream(in);
        } catch (IOException e) {
            Log.w(TAG, "Bottom screen: couldn't load " + name, e);
            return null;
        }
    }

    /** Krusha's silver: the mod's grey for his collectibles (build/m2_pickups.py). */
    private static int[] silver(int[] argb) {
        int[] out = argb.clone();
        for (int i = 0; i < out.length; i++) {
            int p = out[i];
            int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
            int l = Math.min(255, Math.round((0.2126f * r + 0.7152f * g + 0.0722f * b) * 224 / (255 * 0.9278f)));
            out[i] = (p & 0xFF000000) | l << 16 | l << 8 | l;
        }
        return out;
    }

    /** Krusha's lime rounds: only the orange peel changes hue (build/krusha_ammo.py). */
    private static int[] lime(int[] argb) {
        int[] out = argb.clone();
        float[] hsv = new float[3];
        for (int i = 0; i < out.length; i++) {
            int p = out[i];
            Color.colorToHSV(p, hsv);
            if (hsv[1] > 0.25f && (hsv[0] < 0.18f * 360 || hsv[0] > 0.96f * 360)) {
                hsv[0] = 0.23f * 360;
                out[i] = (p & 0xFF000000) | (Color.HSVToColor(hsv) & 0xFFFFFF);
            }
        }
        return out;
    }

    /** Lets {@link #ensureLoaded} try again in a few seconds. */
    private static void retryLater() {
        retryLoadAt = android.os.SystemClock.uptimeMillis() + 3000;
        started = false;
    }

    /**
     * Draws {@code bitmap} fitted into a square of radius {@code r} around (cx, cy). Returns
     * false (drawing nothing) if it's null, so the caller can fall back to its own icon.
     */
    static boolean draw(Canvas c, Bitmap bitmap, float cx, float cy, float r) {
        if (bitmap == null) {
            return false;
        }
        float scale = 2 * r / Math.max(bitmap.getWidth(), bitmap.getHeight());
        float hw = bitmap.getWidth() * scale / 2, hh = bitmap.getHeight() * scale / 2;
        DST.set(cx - hw, cy - hh, cx + hw, cy + hh);
        c.drawBitmap(bitmap, null, DST, PAINT);
        return true;
    }

    /** Like {@link #draw}, but only the bitmap's shape, as a faint shadow (not found yet). */
    static boolean drawShadow(Canvas c, Bitmap bitmap, float cx, float cy, float r) {
        PAINT.setColorFilter(SHADOW);
        boolean drawn = draw(c, bitmap, cx, cy, r);
        PAINT.setColorFilter(null);
        return drawn;
    }

    static Bitmap of(Bitmap[] perKong, int kong) {
        return kong >= 0 && kong < perKong.length ? perKong[kong] : null;
    }

    private static int count(Bitmap... bitmaps) {
        int n = 0;
        for (Bitmap b : bitmaps) {
            if (b != null) {
                n++;
            }
        }
        return n;
    }

    private static boolean isUsRom(RandomAccessFile f) throws IOException {
        byte[] id = new byte[4];
        f.seek(0x3B);
        f.readFully(id);
        return id[0] == 'N' && id[1] == 'D' && id[2] == 'O' && id[3] == 'E';
    }

    private static int readU32(RandomAccessFile f, long at) throws IOException {
        f.seek(at);
        return f.readInt();
    }

    /** Returns the file's raw bytes from the ROM (still compressed if the table is). */
    private static byte[] readFile(RandomAccessFile f, int table, int file, int depth) throws IOException {
        if (table < 0 || table >= TABLE_COUNT || depth > 4) {
            return null;
        }
        long head = POINTER_TABLE + (readU32(f, POINTER_TABLE + table * 4L) & 0xFFFFFFFFL);
        int count = readU32(f, POINTER_TABLE + (TABLE_COUNT + table) * 4L);
        if (file < 0 || file >= count) {
            return null;
        }
        int entry = readU32(f, head + file * 4L);
        long start = entry & 0x7FFFFFFFL;
        if ((entry & 0x80000000) != 0) {
            // Redirect: the 8-byte header at the target names the real file.
            f.seek(POINTER_TABLE + start);
            int redirect = f.readUnsignedShort();
            return readFile(f, table, redirect, depth + 1);
        }
        long end = readU32(f, head + (file + 1) * 4L) & 0x7FFFFFFFL;
        long size = end - start;
        if (size <= 0 || size > 1 << 20 || POINTER_TABLE + end > f.length()) {
            return null;
        }
        byte[] data = new byte[(int) size];
        f.seek(POINTER_TABLE + start);
        f.readFully(data);
        return data;
    }

    private static Bitmap load(RandomAccessFile f, Spec spec) {
        int[] argb = pixels(f, spec);
        return argb == null ? null : Bitmap.createBitmap(argb, spec.width, spec.height, Bitmap.Config.ARGB_8888);
    }

    /**
     * Of {@code frames} consecutive sprite frames, the one with the most visible pixels (the
     * face-on one). All the frames become its animation (starting from it), for the spin when
     * one is collected.
     */
    private static Bitmap loadWidestFrame(RandomAccessFile f, int first, int frames, int w, int h) {
        Bitmap[] all = new Bitmap[frames];
        int best = -1;
        int bestCount = 0;
        for (int i = 0; i < frames; i++) {
            Spec spec = new Spec(TEXTURES_UNCOMPRESSED, first + i, w, h, true);
            spec.lenient = true;   // edge-on frames are mostly empty
            int[] argb = pixels(f, spec);
            if (argb == null) {
                continue;
            }
            all[i] = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888);
            int n = 0;
            for (int p : argb) {
                if ((p >>> 24) != 0) {
                    n++;
                }
            }
            if (n > bestCount) {
                bestCount = n;
                best = i;
            }
        }
        if (best < 0) {
            return null;
        }
        boolean complete = true;
        Bitmap[] spin = new Bitmap[frames];
        for (int i = 0; i < frames; i++) {
            spin[i] = all[(best + i) % frames];
            complete &= spin[i] != null;
        }
        if (complete) {
            animations.put(all[best], spin);
        }
        return all[best];
    }

    /**
     * A HUD texture (table 14) as ARGB, stored right way up, with no "looks like an icon"
     * check (font sheets are mostly empty). Null if it can't be read.
     */
    static int[] hudTexture(RandomAccessFile f, int file, int w, int h) {
        try {
            byte[] data = readFile(f, TEXTURES_HUD, file, 0);
            if (data == null) {
                return null;
            }
            if (data.length > 2 && (data[0] & 0xFF) == 0x1F && (data[1] & 0xFF) == 0x8B) {
                data = gunzip(data);
            }
            Spec spec = new Spec(TEXTURES_HUD, file, w, h, false);
            spec.lenient = true;
            return decode(data, spec);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The ROM in the data folder, if it's the US release (the only one these offsets fit). */
    static RandomAccessFile openUsRom() {
        String dataDir = dataDirectory;
        if (dataDir == null) {
            return null;
        }
        File rom = new File(dataDir, "DK64.z64");
        if (!rom.isFile()) {
            return null;
        }
        try {
            RandomAccessFile f = new RandomAccessFile(rom, "r");
            if (isUsRom(f)) {
                return f;
            }
            f.close();
        } catch (IOException e) {
            // fall through
        }
        return null;
    }

    /** A Kong's face: two 32x64 halves side by side. */
    private static Bitmap loadFace(RandomAccessFile f, int[] halves) {
        int[] left = pixels(f, new Spec(TEXTURES_GEOMETRY, halves[0], 32, 64, true));
        int[] right = pixels(f, new Spec(TEXTURES_GEOMETRY, halves[1], 32, 64, true));
        if (left == null || right == null) {
            return null;
        }
        int[] whole = new int[64 * 64];
        for (int y = 0; y < 64; y++) {
            System.arraycopy(left, y * 32, whole, y * 64, 32);
            System.arraycopy(right, y * 32, whole, y * 64 + 32, 32);
        }
        return Bitmap.createBitmap(whole, 64, 64, Bitmap.Config.ARGB_8888);
    }

    private static int[] pixels(RandomAccessFile f, Spec spec) {
        try {
            byte[] data = readFile(f, spec.table, spec.file, 0);
            if (data == null) {
                return null;
            }
            if (data.length > 2 && (data[0] & 0xFF) == 0x1F && (data[1] & 0xFF) == 0x8B) {
                data = gunzip(data);
            }
            return decode(data, spec);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static byte[] gunzip(byte[] data) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(data.length * 4);
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    /**
     * Gold to another colour: keeps each pixel's brightness, takes the hue and saturation of
     * {@code rgb}, for the coloured (non-grey) pixels.
     */
    private static int[] recolor(int[] argb, int rgb) {
        int[] out = argb.clone();
        float tr = ((rgb >> 16) & 0xFF) / 255f, tg = ((rgb >> 8) & 0xFF) / 255f, tb = (rgb & 0xFF) / 255f;
        float tl = 0.3f * tr + 0.59f * tg + 0.11f * tb;
        for (int i = 0; i < out.length; i++) {
            int p = out[i];
            if ((p >>> 24) == 0) {
                continue;
            }
            int r = (p >> 16) & 0xFF, g = (p >> 8) & 0xFF, b = p & 0xFF;
            int max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b));
            if (max - min < 40) {
                continue; // greys and whites stay as they are
            }
            float l = (0.3f * r + 0.59f * g + 0.11f * b) / 255f;
            float scale = l / Math.max(tl, 0.01f);
            int nr = Math.min(255, Math.round(tr * scale * 255)), ng = Math.min(255, Math.round(tg * scale * 255)), nb = Math.min(255, Math.round(tb * scale * 255));
            out[i] = (p & 0xFF000000) | nr << 16 | ng << 8 | nb;
        }
        return out;
    }

    /** RGBA5551, RGBA8888 or IA8 to ARGB. Rejects data that's too short or has no visible pixels. */
    private static int[] decode(byte[] data, Spec spec) {
        int w = spec.width, h = spec.height;
        int bpp = spec.format == RGBA32 ? 4 : spec.format == IA8 ? 1 : 2;
        if (data.length < w * h * bpp) {
            return null;
        }
        int[] argb = new int[w * h];
        int opaque = 0;
        for (int y = 0; y < h; y++) {
            int row = spec.flipped ? h - 1 - y : y;
            for (int x = 0; x < w; x++) {
                if (spec.format == IA8) {
                    int v = data[row * w + x] & 0xFF;
                    int a = (v & 0xF) * 17, in = (v >> 4) * 17;
                    if (a < 16) {
                        continue;
                    }
                    argb[y * w + x] = a << 24 | in << 16 | in << 8 | in;
                    opaque++;
                    continue;
                }
                if (spec.format == RGBA32) {
                    int i = (row * w + x) * 4;
                    int a = data[i + 3] & 0xFF;
                    if (a < 16) {
                        continue;
                    }
                    argb[y * w + x] = a << 24 | (data[i] & 0xFF) << 16 | (data[i + 1] & 0xFF) << 8 | (data[i + 2] & 0xFF);
                    opaque++;
                    continue;
                }
                int i = (row * w + x) * 2;
                int p = ((data[i] & 0xFF) << 8) | (data[i + 1] & 0xFF);
                if ((p & 1) == 0) {
                    continue;
                }
                int r = (p >> 11) & 0x1F, g = (p >> 6) & 0x1F, b = (p >> 1) & 0x1F;
                argb[y * w + x] = 0xFF000000 | (r << 19 | (r >> 2) << 16) | (g << 11 | (g >> 2) << 8) | (b << 3 | b >> 2);
                opaque++;
            }
        }
        // A real icon has a solid middle (a face half may be fully opaque).
        if (!spec.lenient && opaque < w * h / (spec.format == IA8 ? 60 : 8)) {
            return null;
        }
        return argb;
    }
}
