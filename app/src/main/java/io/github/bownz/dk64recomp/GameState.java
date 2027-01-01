package io.github.bownz.dk64recomp;

import java.util.Arrays;

/**
 * A snapshot of DK64's state for the second screen, read (never written) from the game's
 * memory by android/jni/game_state.cpp. Layout of the raw array is documented there.
 */
final class GameState {
    static final int DK = 0, DIDDY = 1, LANKY = 2, TINY = 3, CHUNKY = 4;
    /** The Kongs; the game's own numbering of their flags uses this. */
    static final int KONG_COUNT = 5;
    /** The Krusha Expansion mod's sixth character (see {@link #krusha}). */
    static final int KRUSHA = 5;
    static final int MAX_KONGS = 6;

    /** Level slots: 0-6 the seven levels, 7 DK Isles (with the lobbies), 8 Hideout Helm. */
    static final int LEVELS = 9;
    static final String[] KONG_NAMES = { "DK", "Diddy", "Lanky", "Tiny", "Chunky", "Krusha" };
    static final int ISLES = 7, HELM = 8;
    static final String[] LEVEL_NAMES = {
        "Jungle Japes", "Angry Aztec", "Frantic Factory", "Gloomy Galleon", "Fungi Forest",
        "Crystal Caves", "Creepy Castle", "DK Isles", "Hideout Helm",
    };

    private static final int COUNT = 8 + MAX_KONGS * 6 + 2 + MAX_KONGS * LEVELS * 2 + 1 + 1;

    // Bits of `progress` past the Kongs, oranges and camera (game_state.cpp).
    private static final int KRUSHA_LOADED = 1 << 7, KRUSHA_RECRUITED = 1 << 8,
        KRUSHA_KEY_SHIFT = 9, KRUSHA_BLUEPRINT_SHIFT = 16;

    // ---- Permanent flags (DK64 Randomizer location lists; US release) ----------------
    // Shared collectibles, per level slot.
    static final int[][] FAIRY_FLAGS = {
        { 589, 590 }, { 600, 601 }, { 591, 602 }, { 592, 603 }, { 595, 596 },
        { 597, 608 }, { 604, 605 }, { 593, 594, 606, 607 }, { 598, 599 },
    };
    static final int[][] CROWN_FLAGS = {
        { 609 }, { 610 }, { 611 }, { 612 }, { 613 }, { 616 }, { 617 }, { 614, 615 }, { 618 },
    };
    static final int[][] KEY_FLAGS = {
        { 26 }, { 74 }, { 138 }, { 168 }, { 236 }, { 292 }, { 317 }, {}, { 380 },
    };
    // Rainbow Coins: replaced at run time by the game's own numbering (rainbowCoinsFromGame); this
    // list is only used until the game has reported it.
    static volatile int[][] RAINBOW_COIN_FLAGS = {
        { 0x2A6 }, { 0x2A7, 0x2AC }, { 0x2A8 }, { 0x2AF }, { 0x2AD, 0x2AE }, { 0x2B0 }, { 0x2B1 },
        { 0x2A9, 0x2AA, 0x2AB, 0x2B2, 0x2B3, 0x2B4, 0x2B5 }, {},
    };
    // Kong collectibles: one blueprint per Kong in each of the levels and Isles; one medal
    // per Kong in each level and Helm. Flag = base + slot * 5 + kong.
    private static final int BLUEPRINT_BASE = 0x1D5;
    private static final int MEDAL_BASE = 0x225;

    static int blueprintFlag(int kong, int level) {
        return kong < KONG_COUNT && level <= ISLES ? BLUEPRINT_BASE + level * 5 + kong : -1;
    }

    static int medalFlag(int kong, int level) {
        if (kong >= KONG_COUNT || level == ISLES) {
            return -1;   // Krusha has no medals
        }
        return MEDAL_BASE + (level == HELM ? 7 : level) * 5 + kong;
    }

    /** Kong k's blueprint for this level: 1 collected, 0 not yet, -1 there's none. */
    int blueprint(int kong, int level) {
        if (kong == KRUSHA) {
            // His are in the mod's own save bits, one per level and Isles.
            return level <= ISLES ? (progress >> (KRUSHA_BLUEPRINT_SHIFT + level)) & 1 : -1;
        }
        int f = blueprintFlag(kong, level);
        return f < 0 ? -1 : flag(f) ? 1 : 0;
    }

    /** The coloured keys found to free Krusha: bit k is the one Kong k (DK ... Chunky) finds. */
    int krushaKeys() {
        return (progress >> KRUSHA_KEY_SHIFT) & 0x1F;
    }

    /** Golden Bananas Kong k can collect in a level (levels and Isles). */
    static int goldenBananasPerLevel(int kong) {
        return kong == KRUSHA ? 3 : 5;
    }

    /** Coloured bananas Kong k can collect in a level (not Isles). */
    static int bananasPerLevel(int kong) {
        return kong == KRUSHA ? 50 : 100;
    }

    /** All Golden Bananas in the game (Krusha Expansion adds 3 for Krusha per level and Isles). */
    int goldenBananaTotal() {
        return krusha ? 225 : 201;
    }

    /** PERMFLAG_LEVEL_ENTERED_* per level slot (enums.h); Isles (-1) is always open. */
    static final int[] LEVEL_ENTERED_FLAGS = { 0x1C5, 0x1C6, 0x1C7, 0x1C8, 0x1C9, 0x1CA, 0x1CB, -1, 0x1CC };

    /** Whether the player has been to this level yet (Isles always; -1, all levels, too). */
    boolean levelReached(int level) {
        if (level < 0 || level >= LEVELS || LEVEL_ENTERED_FLAGS[level] < 0) {
            return true;
        }
        return level == this.level || flag(LEVEL_ENTERED_FLAGS[level]);
    }

    // Every flag the screen shows, read in one call; index of each in flagIds.
    private static final int[] flagIds;
    private static final java.util.HashMap<Integer, Integer> flagIndex = new java.util.HashMap<>();
    static {
        java.util.ArrayList<Integer> ids = new java.util.ArrayList<>();
        for (int level = 0; level < LEVELS; level++) {
            for (int k = 0; k < KONG_COUNT; k++) {
                ids.add(blueprintFlag(k, level));
                ids.add(medalFlag(k, level));
            }
            for (int[][] list : new int[][][] { FAIRY_FLAGS, CROWN_FLAGS, KEY_FLAGS }) {
                for (int f : list[level]) {
                    ids.add(f);
                }
            }
        }
        for (int f : LEVEL_ENTERED_FLAGS) {
            ids.add(f);
        }
        // The flags the game gives the actors that spawn collectibles (dirt patches among them):
        // from 0x26B, numbered at boot across all maps (func_global_asm_80688940).
        for (int f = 0x26B; f <= 0x2C8; f++) {
            if (!ids.contains(f)) {
                ids.add(f);
            }
        }
        ids.removeIf(f -> f < 0);
        flagIds = new int[ids.size()];
        for (int i = 0; i < flagIds.length; i++) {
            flagIds[i] = ids.get(i);
            flagIndex.put(flagIds[i], i);
        }
    }
    private final int[] flagValues = new int[flagIds.length];
    private final int[] previousFlags = new int[flagIds.length];

    /** One Kong's progress. */
    static final class Kong {
        int weapon;            // 0 = not bought yet
        int moves;             // special moves bought from Cranky (Lanky: 1+ = Orangstand)
        int instrument;        // 0 = not bought yet
        int coins;
        int instrumentEnergy;
        int goldenBananas;
        int colouredBananas;
    }

    int currentKong = -1;
    int health;                // quarter melons
    int melons;
    int ammo;
    int homingAmmo;
    int oranges;
    int crystals;
    int film;
    int progress;              // bits 0-4: Kong k freed; 5: oranges learned; 6: camera; Krusha's
    /** The Krusha Expansion mod is loaded: Krusha is a sixth character. */
    boolean krusha;
    final Kong[] kongs = new Kong[MAX_KONGS];

    private final int[] raw = new int[COUNT];
    private final int[] previous = new int[COUNT];

    GameState() {
        for (int i = 0; i < MAX_KONGS; i++) {
            kongs[i] = new Kong();
        }
    }

    /** Characters in this game: the five Kongs, and Krusha with Krusha Expansion. */
    int kongCount() {
        return krusha ? MAX_KONGS : KONG_COUNT;
    }

    private static native boolean nativeRead(int[] out);
    private static native boolean nativeReadFlags(int[] ids, int[] out);
    private static native int[] nativeRainbowCoins();
    private static boolean rainbowCoinsKnown;

    /** Takes the game's Rainbow Coin numbering once it has reported it (at boot). */
    private static void rainbowCoinsFromGame() {
        if (rainbowCoinsKnown) {
            return;
        }
        int[] pairs;
        try {
            pairs = nativeRainbowCoins();
        } catch (UnsatisfiedLinkError e) {
            return;
        }
        if (pairs == null || pairs.length < 2) {
            return;
        }
        java.util.List<java.util.List<Integer>> byLevel = new java.util.ArrayList<>();
        for (int l = 0; l < LEVELS; l++) {
            byLevel.add(new java.util.ArrayList<>());
        }
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            int level = pairs[i];
            if (level >= 0 && level < LEVELS) {
                byLevel.get(level).add(pairs[i + 1]);
            }
        }
        int[][] coins = new int[LEVELS][];
        for (int l = 0; l < LEVELS; l++) {
            coins[l] = new int[byLevel.get(l).size()];
            for (int j = 0; j < coins[l].length; j++) {
                coins[l][j] = byLevel.get(l).get(j);
            }
        }
        RAINBOW_COIN_FLAGS = coins;
        rainbowCoinsKnown = true;
        android.util.Log.i("DK64Recomp", "Bottom screen: " + (pairs.length / 2) + " Rainbow Coins from the game");
    }
    private static native int nativeKongSwap();
    private static native int nativeFrameCount();
    private static native void nativeSetTagTarget(int kong);
    private static native int nativeArea();
    private static native int nativeOverlay();
    private static native boolean nativeFontMetrics(byte[] out);
    private static native int nativeTouchFeedback();
    private static native int nativeBottomButtonsMode();
    private static native boolean nativeBottomFirstPerson();
    private static native int nativeTagBarrelKong();
    private static native int nativeHeldBananas(int kong, int level);
    private static native int[] nativeSpriteFrames(int table, int file, int width, int height);

    /** The texture files of the game's animated sprite that uses this one, or null. */
    static int[] spriteFrames(int table, int file, int width, int height) {
        try {
            return nativeSpriteFrames(table, file, width, height);
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    /** Coloured bananas a Kong holds in a level (not yet fed to Troff 'n' Scoff). */
    static int heldBananas(int kong, int level) {
        try {
            return nativeHeldBananas(kong, level);
        } catch (UnsatisfiedLinkError e) {
            return 0;
        }
    }

    /** In a Tag Barrel: the Kong you're looking at (0-4, 5: Krusha), else -1. */
    static int tagBarrelKong() {
        try {
            return nativeTagBarrelKong();
        } catch (UnsatisfiedLinkError e) {
            return -1;
        }
    }

    static final int BUTTONS_OFF = 0, BUTTONS_ON = 1, BUTTONS_ON_Z = 2;

    /** Bottom Screen Buttons (Input > Touch): off, on, or appearing while Z is held. */
    /** Bottom Screen First Person Button (with the buttons On or Appear on Z). */
    static boolean bottomFirstPerson() {
        try {
            return nativeBottomFirstPerson();
        } catch (UnsatisfiedLinkError e) {
            return true;
        }
    }

    private static native int nativeGameFeel();
    private static native String nativeButtonGlyphs();
    private static native int nativeFpStatus();

    /** Walk in First Person: 1 = on, 2 = the gun's out. */
    static int fpStatus() {
        try {
            return nativeFpStatus();
        } catch (UnsatisfiedLinkError e) {
            return 0;
        }
    }

    /** Game feel option flags (Input): 2048 = Walk in First Person. */
    static final int FEEL_FP_WALK = 2048;
    static final int FEEL_MOVEMENT_POLISH = 8;

    static int gameFeel() {
        try {
            return nativeGameFeel();
        } catch (UnsatisfiedLinkError e) {
            return 0;
        }
    }

    /**
     * The controller buttons that press N64 B and N64 R (PromptFont glyphs; "" when not bound),
     * as {B, R}.
     */
    static String[] buttonGlyphs() {
        try {
            String s = nativeButtonGlyphs();
            String[] parts = (s == null ? "\n" : s).split("\n", -1);
            return new String[] { parts.length > 0 ? parts[0] : "", parts.length > 1 ? parts[1] : "" };
        } catch (UnsatisfiedLinkError e) {
            return new String[] { "", "" };
        }
    }

    private static native String nativeButtonIcons();

    /**
     * The button pictures (ButtonIcons names; "" when not bound or no controller) for what
     * presses N64 B, N64 R, and the one-press Instrument, Fairy Camera, Gun and Orange.
     */
    static String[] buttonIcons() {
        String[] out = { "", "", "", "", "", "", "", "" };   // ... zoom out, zoom in
        try {
            String s = nativeButtonIcons();
            String[] parts = (s == null ? "" : s).split("\n", -1);
            for (int i = 0; i < out.length && i < parts.length; i++) {
                out[i] = parts[i];
            }
        } catch (UnsatisfiedLinkError e) {
            // none
        }
        return out;
    }

    static int bottomButtonsMode() {
        try {
            return nativeBottomButtonsMode();
        } catch (UnsatisfiedLinkError e) {
            return BUTTONS_ON;
        }
    }
    private static native int nativeDisplayFrameCount();

    /** Frames shown on screen (with the Framerate setting's in-between frames), or -1. */
    static int displayFrameCount() {
        try {
            return nativeDisplayFrameCount();
        } catch (UnsatisfiedLinkError e) {
            return -1;
        }
    }

    /** Touch button vibration setting: 0 off, 1 light, 2 medium, 3 strong. */
    static int touchFeedback() {
        try {
            return nativeTouchFeedback();
        } catch (UnsatisfiedLinkError e) {
            return 2;
        }
    }

    /** The pause-screen font's metrics from the game (see GameFont), or null if not readable yet. */
    static byte[] fontMetrics() {
        byte[] out = new byte[6 + 57 + 96 * 4];
        try {
            return nativeFontMetrics(out) ? out : null;
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    /** Corner readouts that are on: 1 FPS, 2 area. */
    static int overlay() {
        try {
            return nativeOverlay();
        } catch (UnsatisfiedLinkError e) {
            return 0;
        }
    }

    /** The current place as "map-chunk" (map in hex), for reporting slow spots. */
    static String areaLabel() {
        try {
            int a = nativeArea();
            return Integer.toHexString((a >> 16) & 0xFFFF).toUpperCase(java.util.Locale.US) + "-" + (short) (a & 0xFFFF);
        } catch (UnsatisfiedLinkError e) {
            return "";
        }
    }

    /** Touch Kong Swap: the Kong being swapped to (-1: none); see patches/android_hooks.c. */
    static void setTagTarget(int kong) {
        try {
            nativeSetTagTarget(kong);
        } catch (UnsatisfiedLinkError ignored) {
        }
    }

    /** Game frames so far, or -1 while the "Show FPS" setting is off. */
    static int frameCount() {
        try {
            return nativeFrameCount();
        } catch (UnsatisfiedLinkError e) {
            return -1;
        }
    }

    static final int SWAP_SETTING = 1;   // "Touch Kong Swap" is on
    static final int SWAP_MOD = 2;       // the Tag Anywhere mod is enabled
    static final int SWAP_PLAYING = 4;   // normal play: not paused, no cutscene
    static final int SWAP_KRUSHA_TAG = 8;   // Krusha Expansion's own Tag Anywhere is on

    /** SWAP_* bits (0 if the game isn't running). */
    static int kongSwap() {
        try {
            return nativeKongSwap();
        } catch (UnsatisfiedLinkError e) {
            return 0;
        }
    }

    /** The level being played (kept through bonus rooms and menus); -1 until known. */
    int level = -1;
    /** The Kong is holding their gun out (after Z + C-Left, until it's put away). */
    boolean gunOut;
    /** Bananas the current Kong holds in this level (not yet spent at Troff 'n' Scoff). */
    int heldBananas;
    /** In first-person view (C-Up), until it's left. */
    boolean firstPerson;
    /** Z + C moves (weapon, oranges, instrument, camera) work in the current state. */
    boolean canZMoves;
    /** C-Up enters (or leaves) first-person view in the current state. */
    boolean canFirstPerson;
    /** A save file is being played (not the title screen or file select). */
    boolean fileLoaded;
    /** Swimming (on the surface or underwater). */
    boolean underwater;   // swimming under the surface (not on it)
    boolean surfaceSwimming;   // swimming on the water's surface
    boolean swimming;
    /** Hanging on a vine, or climbing a tree or pole. */
    boolean climbing;
    /** The pause menu is open. */
    boolean paused;
    /** A cutscene is playing (the game's is_cutscene_active). */
    boolean cutscene;
    /** A Kong barrel ability is on (Mini Monkey, Hunky Chunky, Strong Kong, Rocketbarrel...). */
    boolean transformed;
    /** The player's control state (DK64's own numbering). */
    int controlState;
    /** The game's input-handler set for the player (0x0C standing, 0x0D walking, 0x3C crouching; 0xFF unknown). */
    int inputSet = 0xFF;
    /** The game ran standing, walking or crouching input this frame. */
    boolean onFeet;
    /** Looking through the fairy camera (Z + C-Down). */
    boolean camera;
    final int[][] goldenByLevel = new int[MAX_KONGS][LEVELS];
    final int[][] colouredByLevel = new int[MAX_KONGS][LEVELS];

    boolean flag(int id) {
        Integer i = flagIndex.get(id);
        return i != null && flagValues[i] != 0;
    }

    /** How many of these flags are set. */
    int countFlags(int[] ids) {
        int n = 0;
        for (int id : ids) {
            if (flag(id)) {
                n++;
            }
        }
        return n;
    }

    /** Re-reads the game. Returns true if anything changed since the last call. */
    boolean refresh() {
        boolean ok;
        try {
            rainbowCoinsFromGame();
            ok = nativeRead(raw);
            if (!nativeReadFlags(flagIds, flagValues)) {
                Arrays.fill(flagValues, 0);
            }
        } catch (UnsatisfiedLinkError e) {
            ok = false;
        }
        if (!ok) {
            Arrays.fill(raw, 0);
            raw[0] = -1;
        }
        boolean flagsChanged = !Arrays.equals(flagValues, previousFlags);
        System.arraycopy(flagValues, 0, previousFlags, 0, flagValues.length);
        if (Arrays.equals(raw, previous) && !flagsChanged) {
            return false;
        }
        System.arraycopy(raw, 0, previous, 0, COUNT);

        currentKong = raw[0];
        health = raw[1];
        melons = raw[2];
        ammo = raw[3];
        homingAmmo = raw[4];
        oranges = raw[5];
        crystals = raw[6];
        film = raw[7];
        for (int k = 0; k < MAX_KONGS; k++) {
            int base = 8 + k * 6;
            Kong kong = kongs[k];
            kong.weapon = raw[base] & 0xFF;
            kong.moves = (raw[base] >> 8) & 0xFF;
            kong.instrument = raw[base + 1];
            kong.coins = raw[base + 2];
            kong.instrumentEnergy = raw[base + 3];
            kong.goldenBananas = raw[base + 4];
            kong.colouredBananas = raw[base + 5];
        }
        progress = raw[8 + MAX_KONGS * 6];
        krusha = (progress & KRUSHA_LOADED) != 0;
        int newLevel = raw[8 + MAX_KONGS * 6 + 1];
        if (newLevel >= 0 && newLevel < LEVELS) {
            level = newLevel;
        }
        heldBananas = raw[COUNT - 2];
        gunOut = (raw[COUNT - 1] & 1) != 0;
        firstPerson = (raw[COUNT - 1] & 2) != 0;
        canZMoves = (raw[COUNT - 1] & 4) != 0;
        canFirstPerson = (raw[COUNT - 1] & 8) != 0;
        fileLoaded = (raw[COUNT - 1] & 16) != 0;
        swimming = (raw[COUNT - 1] & 32) != 0;
        paused = (raw[COUNT - 1] & 64) != 0;
        transformed = (raw[COUNT - 1] & 128) != 0;
        controlState = (raw[COUNT - 1] >> 8) & 0xFF;
        // Control states (code_EFDC0.c, code_EBBE0.c): 0x4E/0x4F swimming, 0x57 on a vine,
        // 0x59 climbing a tree or pole.
        swimming |= controlState == 0x4E || controlState == 0x4F;
        climbing = controlState == 0x57 || controlState == 0x59;
        inputSet = (raw[COUNT - 1] >> 16) & 0xFF;
        onFeet = (raw[COUNT - 1] & (1 << 24)) != 0;
        camera = (raw[COUNT - 1] & (1 << 25)) != 0;
        underwater = (raw[COUNT - 1] & (1 << 27)) != 0;
        surfaceSwimming = (raw[COUNT - 1] & (1 << 28)) != 0;
        cutscene = (raw[COUNT - 1] & (1 << 26)) != 0;
        for (int k = 0; k < MAX_KONGS; k++) {
            for (int l = 0; l < LEVELS; l++) {
                int base = 8 + MAX_KONGS * 6 + 2 + (k * LEVELS + l) * 2;
                goldenByLevel[k][l] = raw[base];
                colouredByLevel[k][l] = raw[base + 1];
            }
        }
        return true;
    }

    /** Whether Kong k is playable: freed (Krusha: recruited), or the one being played (DK always is). */
    boolean isFreed(int k) {
        int freed = k == KRUSHA ? KRUSHA_RECRUITED : 1 << k;
        return k == DK || k == currentKong || (progress & freed) != 0;
    }

    /** Orange grenades learned (training barrel). */
    boolean hasOranges() {
        return (progress & (1 << 5)) != 0;
    }

    /** Fairy camera received. */
    boolean hasCamera() {
        return (progress & (1 << 6)) != 0;
    }

    /**
     * Whether a game is in progress, so the values mean something. Before a save is loaded
     * (title screen, launcher) these locations hold zeros or leftovers.
     */
    boolean inGame() {
        return fileLoaded && currentKong >= 0 && currentKong < kongCount() && melons >= 1 && melons <= 3
            && health >= 0 && health <= melons * 4;
    }
}
