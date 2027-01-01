// Read-only access to DK64's game state for the Android second screen (health, current Kong,
// collectibles). Values are copied out of the emulated N64 RDRAM; nothing is ever written.
//
// Addresses and layouts come from this repository: DK64Syms/data_dump.toml for symbol
// addresses (US 1.0) and patches/patches_ui.c for the PlayerProgress / CharacterProgress
// structures.

#include <cstdio>
#include <cstring>
#include <mutex>
#include <android/log.h>
#include <jni.h>

#include <atomic>
#include <chrono>
#include <string>
#include <vector>

#include "librecomp/mods.hpp"
#include "gpu_driver.h"
#include <cstdint>

extern "C" void dk64_android_slowdown_second(float fps, int map, int chunk);

namespace {
    std::atomic<uint8_t*> g_rdram{nullptr};
    std::atomic<bool> g_touch_kong_swap{false};
    std::atomic<bool> g_touch_feedback{true};
    std::atomic<int> g_bottom_buttons{1};
    std::atomic<bool> g_bottom_first_person{true};   // 0 off, 1 on, 2 appear while Z is held
    std::atomic<int> g_touch_feedback_strength{2};
    // patches/android_hooks.c reports each input-handler set the game runs; a frame can run
    // several (e.g. a mode's own set plus shared ones). They're collected per frame.
    std::atomic<uint64_t> g_sets_building[2]{};
    std::atomic<uint64_t> g_sets_frame[2]{};
    std::atomic<uint32_t> g_input_set{0xFFFFFFFFu};  // the first set reported in the last frame
    std::atomic<uint32_t> g_frames{0};
    std::atomic<bool> g_show_fps{false};
    std::atomic<bool> g_show_area{false};
    std::atomic<int32_t> g_tag_target{-1};
    std::atomic<int64_t> g_tag_target_set_at{0};
    constexpr const char* kTagAnywhereModId = "dk64_tag_anywhere";

    // The Krusha Expansion mod (AuryArthan/DK64-Krusha-Expansion, rekongpiled-mod/): a sixth
    // character in the game's unused sixth CharacterProgress. It grows every save record from
    // 428 to 492 bytes and keeps his own collectibles in the 512 bits it adds
    // (include/krusha_progress.h there).
    constexpr const char* kKrushaModId = "krusha_prototype";
    constexpr int kKrusha = 5;
    constexpr int kKongSlots = 6;                          // DK ... Chunky, Krusha
    constexpr uint32_t kKrushaRecordBytes = 492;
    constexpr uint32_t kKrushaExtraBits = 512;
    constexpr uint32_t kKrushaBlueprintBit = 473;          // one per level and Isles
    constexpr uint32_t kKrushaRecruitBit = 496;            // 5 keys, 5 locks, rescued
    constexpr uint32_t kKrushaRecruitBits = 11;

    // N64 virtual addresses (KSEG0) for the US 1.0 release.
    constexpr uint32_t kCurrentCharacterIndex = 0x8074E77C; // u8[]: 0 DK, 1 Diddy, 2 Lanky, 3 Tiny, 4 Chunky, 5 Krusha
    constexpr uint32_t kPlayerProgress = 0x807FC950;        // PlayerProgress, player 1

    // Permanent flags (saveFile.c: getFlagBlockAddress / isFlagSet). They live in the EEPROM
    // copy, in the slot that the file mapping assigns to the current file.
    constexpr uint32_t kEepromCopy = 0x807ECEA8;            // u8[]
    constexpr uint32_t kFileBitsBase = 0x807ECEA0;          // s16, used to size a save file
    constexpr uint32_t kFileMapping = 0x807EDEA8;           // u8[4]: file index per slot
    constexpr uint32_t kCurrentFile = 0x807467C8;           // u8
    constexpr uint32_t kCurrentMap = 0x8076A0A8;            // s32 (Maps)
    constexpr uint32_t kLevelIndexByMap = 0x807445E0;       // u8[map] (getLevelIndex)
    constexpr int kLevelSlots = 9;                          // 0-6 levels, 7 Isles, 8 Helm
    constexpr uint32_t kPlayerPointer = 0x807FBB4C; // Actor* gPlayerPointer
    constexpr uint32_t kGlobalProperties = 0x807FBB60;      // u32 global_properties_bitfield (2: paused / tag barrel)
    constexpr uint32_t kCutsceneActive = 0x807444EC;        // u8 is_cutscene_active
    constexpr uint32_t kPlayerGunOut = 0x20C;               // u8 in the player actor: gun held
    constexpr uint32_t kPlayerControlState = 0x154;         // u8 in the player actor
    // Control states 2-5: first-person view (looking, and aiming in first person).
    constexpr uint32_t kCharacterChange = 0x807FC924;       // CharacterChange* character_change_array
    constexpr uint32_t kCcSize = 0x2C0;                     // u8: 0 small, 1 normal, 2 big
    constexpr uint32_t kExtraPlayerInfo = 0x807FD580;       // PlayerAdditionalActorData* extra_player_info_pointer
    constexpr uint32_t kPaadFlags = 0x1F0;                  // s32 bitfield
    constexpr uint32_t kGameMode = 0x80755318;              // u8 game_mode (6: adventure, i.e. a file is loaded)
    constexpr uint8_t kGameModeAdventure = 6;

    // Per-control-state input handlers (code_E4090.c: D_global_asm_80751004[control_state]):
    // 17 function pointers per state, called for each button. A button that does nothing in
    // a state points at a shared do-nothing function.
    constexpr uint32_t kInputHandlers = 0x80751004;
    constexpr uint32_t kInputHandlerSize = 0x44;
    constexpr int kControlStates = 107;                     // up to action_initiation_function_list
    constexpr uint32_t kHandlerZ = 0x10;
    constexpr uint32_t kHandlerCUp = 0x30;

    // Reported as bits: "Kong freed" for DK, Diddy, Lanky, Tiny, Chunky, then orange
    // throwing (training barrel) and the fairy camera (with Shockwave).
    constexpr int16_t kProgressFlags[7] = { 0x181, 0x006, 0x046, 0x042, 0x075, 0x184, 0x179 };

    // PlayerProgress layout.
    constexpr uint32_t kCharacterProgressSize = 0x5E;       // 6 entries at offset 0
    constexpr uint32_t kStandardAmmo = 0x2F0;               // u16
    constexpr uint32_t kHomingAmmo = 0x2F2;                 // u16
    constexpr uint32_t kOranges = 0x2F4;                    // u16
    constexpr uint32_t kCrystals = 0x2F6;                   // u16
    constexpr uint32_t kFilm = 0x2F8;                       // u16
    constexpr uint32_t kHealth = 0x2FB;                     // s8, in quarter melons
    constexpr uint32_t kMelons = 0x2FC;                     // u8

    // CharacterProgress layout.
    constexpr uint32_t kCpMoves = 0x00;                     // u8: special moves bought (Cranky)
    constexpr uint32_t kCpWeapon = 0x02;                    // u8
    constexpr uint32_t kCpInstrument = 0x04;                // u8
    constexpr uint32_t kCpCoins = 0x06;                     // u16
    constexpr uint32_t kCpInstrumentAmmo = 0x08;            // u16
    constexpr uint32_t kCpColouredBananas = 0x0A;           // u16[14]
    constexpr uint32_t kCpBananasFedToTns = 0x26;           // u16[14]: spent on Troff 'n' Scoff (still collected)
    constexpr uint32_t kCpGoldenBananas = 0x42;             // u16[14]
    constexpr int kLevels = 14;

    // The recompiler stores RDRAM with 32-bit words byte-swapped (see MEM_BU / MEM_HU in
    // N64Recomp's recomp.h).
    uint8_t read_u8(const uint8_t* rdram, uint32_t address) {
        return rdram[(address ^ 3) - 0x80000000u];
    }
    uint16_t read_u16(const uint8_t* rdram, uint32_t address) {
        return *reinterpret_cast<const uint16_t*>(rdram + ((address ^ 2) - 0x80000000u));
    }

    uint32_t read_u32(const uint8_t* rdram, uint32_t address) {
        return *reinterpret_cast<const uint32_t*>(rdram + (address - 0x80000000u));
    }

    int32_t file_size_bits(const uint8_t* rdram) {
        const int32_t bits = static_cast<int16_t>(read_u16(rdram, kFileBitsBase));
        return (((bits + 0x6B7) & -64) + 0x27) & -8;
    }

    // Address of the current file's permanent flag block (saveFile.c: getFlagBlockAddress).
    uint32_t permanent_flag_block(const uint8_t* rdram) {
        const int32_t size_bits = file_size_bits(rdram);
        const uint8_t file = read_u8(rdram, kCurrentFile);
        uint32_t slot = 0;
        for (uint32_t i = 0; i < 4; i++) {
            if (read_u8(rdram, kFileMapping + i) == file) {
                slot = i;
                break;
            }
        }
        if (size_bits <= 0 || size_bits > 0x2000 * 8) {
            return 0;
        }
        return kEepromCopy + slot * static_cast<uint32_t>(size_bits / 8);
    }

    // Loaded, not merely enabled: its bigger save layout is in place.
    bool krusha_active(const uint8_t* rdram) {
        return rdram != nullptr && recomp::mods::is_mod_enabled(kKrushaModId)
            && file_size_bits(rdram) == static_cast<int32_t>(kKrushaRecordBytes * 8);
    }

    // A value from Krusha's extra save bits (the game's packed fields are little bit first
    // within big-endian words). They follow the 800 permanent flags and the other bits.
    uint32_t krusha_bits(const uint8_t* rdram, uint32_t block, uint32_t bit, uint32_t width) {
        const uint32_t start = 800 + read_u16(rdram, kFileBitsBase) - kKrushaExtraBits + bit;
        uint32_t value = 0;
        for (uint32_t i = 0; i < width; i++) {
            const uint32_t at = start + i;
            value |= ((read_u32(rdram, block + (at >> 5) * 4) >> (at & 31)) & 1) << i;
        }
        return value;
    }

    // Bits: 7 Krusha Expansion is loaded, 8 Krusha is recruited, 9-13 his coloured keys
    // found (DK's ... Chunky's), 16-23 his blueprints (bit 16 + level slot).
    int read_krusha_flags(const uint8_t* rdram) {
        if (!krusha_active(rdram)) {
            return 0;
        }
        int flags = 1 << 7;
        const uint32_t block = permanent_flag_block(rdram);
        if (block != 0) {
            const uint32_t all = (1u << kKrushaRecruitBits) - 1;
            const uint32_t recruit = krusha_bits(rdram, block, kKrushaRecruitBit, kKrushaRecruitBits);
            if (recruit == all) {
                flags |= 1 << 8;
            }
            flags |= static_cast<int>(recruit & 0x1F) << 9;   // the first five are the keys
            flags |= static_cast<int>(krusha_bits(rdram, block, kKrushaBlueprintBit, 8)) << 16;
        }
        return flags;
    }

    // Krusha Expansion's own Tag Anywhere setting. The mod reads it once, the first time a
    // game is played (rekongpiled-mod/src/speed.c), so this does the same.
    bool krusha_tag_setting() {
        static std::atomic<int> setting{-1};
        int value = setting.load();
        if (value < 0) {
            const auto option = recomp::mods::get_mod_config_value(kKrushaModId, "tag_anywhere");
            const bool* as_bool = std::get_if<bool>(&option);
            const uint32_t* as_u32 = std::get_if<uint32_t>(&option);
            value = (as_bool != nullptr && *as_bool) || (as_u32 != nullptr && *as_u32 != 0) ? 1 : 0;
            setting.store(value);
        }
        return value == 1;
    }

    bool permanent_flag(const uint8_t* rdram, uint32_t block, int flag) {
        return block != 0 && flag >= 0 && ((read_u8(rdram, block + (flag >> 3)) >> (flag & 7)) & 1);
    }

    // Bit i set when kProgressFlags[i] is set in the current file's permanent flags.
    int read_progress_flags(const uint8_t* rdram) {
        const uint32_t block = permanent_flag_block(rdram);
        if (block == 0) {
            return 0;
        }
        int set = 0;
        for (int i = 0; i < 7; i++) {
            if (permanent_flag(rdram, block, kProgressFlags[i])) {
                set |= 1 << i;
            }
        }
        return set;
    }
}

// Called once from the renderer setup (RecompFrontend Android patch) with the RDRAM base.
extern "C" void dk64_android_set_rdram(uint8_t* rdram) {
    g_rdram.store(rdram);
}

// Output layout, mirrored in GameState.java:
//   [0] current Kong index, [1] health (quarters), [2] melons,
//   [3] standard ammo, [4] homing ammo, [5] oranges, [6] crystals, [7] film,
//   then for each of the 6 character slots (8 + k * 6; slot 5 is Krusha, only meaningful
//   with Krusha Expansion):
//   weapon, instrument, coins, instrument ammo, golden bananas (total), coloured bananas (total)
//   then [44] progress bits: Kongs freed (bit 0 DK ... bit 4 Chunky), 5 oranges, 6 camera,
//   and Krusha's (read_krusha_flags)
//   then [45] level index of the current map (0-6 levels, 7 Isles, 8 Helm; -1 elsewhere)
//   then [46 + (k * 9 + level) * 2] golden bananas, coloured bananas for slot k in that level
//   then [154] bananas held here, [155] state bits
namespace {
    uint32_t handler(const uint8_t* rdram, uint8_t state, uint32_t button) {
        return read_u32(rdram, kInputHandlers + state * kInputHandlerSize + button);
    }

    // Input handlers that mark a mode (see move_availability).
    // Seen on a device (logcat "Input set"): standing/walking sets have Z = 806E4D84, which
    // crouches (code_E4090.c), and Z + C moves come from the crouch that follows. 806E4E88 and
    // 806E5044 handle Z + C-Left / C-Right directly.
    constexpr uint32_t kZCrouch = 0x806E4D84u;
    constexpr uint32_t kZCombos[] = { kZCrouch, 0x806E4E88u, 0x806E5044u };
    constexpr uint32_t kNothing = 0x806E1864u;                              // the do-nothing handler
    constexpr uint32_t kSwimmingHandlers[] = { 0x806E6B98u, 0x806E65BCu }; // swimming steering
    constexpr uint32_t kFirstPersonUnderwater = 0x806EA04Cu;

    bool in(uint32_t value, const uint32_t* list, size_t n) {
        for (size_t i = 0; i < n; i++) {
            if (list[i] == value) {
                return true;
            }
        }
        return false;
    }

    // Bits for the input-handler set the player is using (reported each frame by
    // patches/android_hooks.c): 4 Z + C moves work (standing, walking, crouching), 8 C-Up
    // enters first person, 32 swimming.
    jint move_availability(const uint8_t* rdram, uint32_t set) {
        if (set >= static_cast<uint32_t>(kControlStates)) {
            return 4 | 8; // not known yet: don't hide anything
        }
        const uint8_t s = static_cast<uint8_t>(set);
        const uint32_t z = handler(rdram, s, kHandlerZ);
        const uint32_t c_up = handler(rdram, s, kHandlerCUp);
        // handlers[1] is the patch's reporting wrapper; the swimming steering is the last one.
        const uint32_t last = handler(rdram, s, 0x40);
        jint bits = 0;
        if (in(z, kZCombos, 3)) {
            bits |= 4;
        }
        if (c_up != kNothing) {
            bits |= 8;
        }
        if (in(last, kSwimmingHandlers, 2) || c_up == kFirstPersonUnderwater) {
            bits |= 32;
        }

        // Log each set once, to check these rules on devices.
        static std::atomic<uint64_t> seen[2]{};
        const uint64_t bit = 1ull << (s & 63);
        if ((seen[s >> 6].fetch_or(bit) & bit) == 0) {
            __android_log_print(ANDROID_LOG_INFO, "DK64Recomp", "Input set 0x%02X: Z %08X, C-Up %08X, last %08X -> Z+C %s, first person %s, swimming %s",
                s, z, c_up, last, (bits & 4) ? "yes" : "no", (bits & 8) ? "yes" : "no", (bits & 32) ? "yes" : "no");
        }
        return bits;
    }
}

// The Tag Barrel (player control state 66): which Kong you're looking at. Found on a
// device: the barrel actor keeps it at +0x17E (0 DK ... 4 Chunky; the current Kong only
// changes when you leave). The barrel is found in the loaded-actor array (entries of
// Actor*, type), as the actor whose type is a Tag Barrel's.
namespace {
    constexpr int kTagBarrelState = 66;
    constexpr uint32_t kLoadedActors = 0x807FB930u;        // { Actor*, s32 type }[64]
    constexpr int kLoadedActorSlots = 64;
    constexpr uint32_t kActorType = 0x58;                  // s32 in the actor (unk58)
    constexpr uint32_t kTagBarrelLooking = 0x17E;          // u8 in the Tag Barrel actor
    bool g_tag_logged = false;

    bool is_actor_pointer(uint32_t p) {
        return p >= 0x80000000u && p < 0x807FF000u && (p & 3) == 0;
    }
}

// The frames of the game's animated sprite that uses a texture (table 7 or 25, file, of
// width x height). The game's sprites are structs { ..., +4 s8 tiles_x, +5 s8 tiles_y,
// +6 s16 codec, +0xD s8 table (0: 7, 1: 25), +0xE s16 width, +0x10 s16 height, +0x12 s16
// image_count, +0x14 s16 images[] } (see patches/button_icons.c) in the game's data (e.g.
// the Kong blueprints at 0x80720A34): the data is searched for one of that size whose
// images include the file. Single-image frames only. Null if none is found.
extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeSpriteFrames(JNIEnv* env, jclass, jint table, jint file, jint width, jint height) {
    const uint8_t* rdram = g_rdram.load();
    if (rdram == nullptr) {
        return nullptr;
    }
    for (uint32_t sprite = 0x80700000u; sprite < 0x80760000u; sprite += 4) {
        if (read_u16(rdram, sprite + 0xE) != static_cast<uint32_t>(width) || read_u16(rdram, sprite + 0x10) != static_cast<uint32_t>(height)) {
            continue;
        }
        const uint8_t table_byte = read_u8(rdram, sprite + 0xD);
        if (table_byte > 1 || (table_byte ? 25 : 7) != table || read_u16(rdram, sprite + 6) > 3) {
            continue;
        }
        if (read_u8(rdram, sprite + 4) > 1 || read_u8(rdram, sprite + 5) > 1) {
            continue;
        }
        const int count = read_u16(rdram, sprite + 0x12);
        if (count < 2 || count > 64) {
            continue;
        }
        bool uses = false;
        jint frames[64];
        for (int j = 0; j < count; j++) {
            frames[j] = read_u16(rdram, sprite + 0x14 + j * 2);
            uses = uses || frames[j] == file;
        }
        if (!uses) {
            continue;
        }
        __android_log_print(ANDROID_LOG_INFO, "DK64Recomp", "Sprite for texture %d/%d: %08X, %d frames", table, file, sprite, count);
        jintArray out = env->NewIntArray(count);
        if (out != nullptr) {
            env->SetIntArrayRegion(out, 0, count, frames);
        }
        return out;
    }
    return nullptr;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeHeldBananas(JNIEnv*, jclass, jint kong, jint level) {
    const uint8_t* rdram = g_rdram.load();
    if (rdram == nullptr || kong < 0 || kong >= kKongSlots || level < 0 || level >= kLevels) {
        return 0;
    }
    return read_u16(rdram, kPlayerProgress + kong * kCharacterProgressSize + kCpColouredBananas + level * 2);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeTagBarrelKong(JNIEnv*, jclass) {
    const uint8_t* rdram = g_rdram.load();
    if (rdram == nullptr) {
        return -1;
    }
    const uint32_t player = read_u32(rdram, kPlayerPointer);
    if (!is_actor_pointer(player) || read_u8(rdram, player + kPlayerControlState) != kTagBarrelState) {
        g_tag_logged = false;
        return -1;
    }
    int found = -1;
    for (int i = 0; i < kLoadedActorSlots; i++) {
        const uint32_t actor = read_u32(rdram, kLoadedActors + i * 8);
        if (!is_actor_pointer(actor)) {
            continue;
        }
        const uint32_t type = read_u32(rdram, actor + kActorType);
        const uint8_t looking = read_u8(rdram, actor + kTagBarrelLooking);
        if (!g_tag_logged) {
            __android_log_print(ANDROID_LOG_INFO, "DK64Tag", "loaded actor %d: %08X type %u, +0x17E %u",
                i, actor, type, looking);
        }
        if ((type == 98 || type == 136 || type == 137) && looking < (krusha_active(rdram) ? kKongSlots : kKrusha) && found < 0) {
            found = looking;
        }
    }
    if (!g_tag_logged) {
        __android_log_print(ANDROID_LOG_INFO, "DK64Tag", "Tag Barrel: looking at %d", found);
        g_tag_logged = true;
    }
    return found;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeRead(JNIEnv* env, jclass, jintArray out) {
    const uint8_t* rdram = g_rdram.load();

    constexpr int kProgress = 8 + kKongSlots * 6;
    constexpr int kByLevel = kProgress + 2;
    constexpr jsize kCount = kByLevel + kKongSlots * kLevelSlots * 2 + 1 + 1;
    if (rdram == nullptr || out == nullptr || env->GetArrayLength(out) < kCount) {
        return JNI_FALSE;
    }

    jint values[kCount];
    values[0] = read_u8(rdram, kCurrentCharacterIndex);
    values[1] = static_cast<int8_t>(read_u8(rdram, kPlayerProgress + kHealth));
    values[2] = read_u8(rdram, kPlayerProgress + kMelons);
    values[3] = read_u16(rdram, kPlayerProgress + kStandardAmmo);
    values[4] = read_u16(rdram, kPlayerProgress + kHomingAmmo);
    values[5] = read_u16(rdram, kPlayerProgress + kOranges);
    values[6] = read_u16(rdram, kPlayerProgress + kCrystals);
    values[7] = read_u16(rdram, kPlayerProgress + kFilm);

    for (int k = 0; k < kKongSlots; k++) {
        const uint32_t cp = kPlayerProgress + k * kCharacterProgressSize;
        jint golden = 0, coloured = 0;
        for (int level = 0; level < kLevels; level++) {
            golden += read_u16(rdram, cp + kCpGoldenBananas + level * 2);
            coloured += read_u16(rdram, cp + kCpColouredBananas + level * 2) + read_u16(rdram, cp + kCpBananasFedToTns + level * 2);
        }
        jint* dst = values + 8 + k * 6;
        dst[0] = read_u8(rdram, cp + kCpWeapon) | (read_u8(rdram, cp + kCpMoves) << 8); // weapon | special moves << 8
        dst[1] = read_u8(rdram, cp + kCpInstrument);
        dst[2] = read_u16(rdram, cp + kCpCoins);
        dst[3] = read_u16(rdram, cp + kCpInstrumentAmmo);
        dst[4] = golden;
        dst[5] = coloured;
    }

    const int krusha = read_krusha_flags(rdram);
    values[kProgress] = read_progress_flags(rdram) | krusha;
    if (krusha != 0 && read_u8(rdram, kGameMode) == kGameModeAdventure) {
        krusha_tag_setting();   // latch it when the mod does
    }
    {
        const uint32_t map = read_u32(rdram, kCurrentMap);
        const int level = map < 0xD8 ? read_u8(rdram, kLevelIndexByMap + map) : -1;
        values[kProgress + 1] = level < kLevelSlots ? level : -1;
        // [kCount - 2]: bananas the current Kong holds in this level (not yet fed to
        // Troff 'n' Scoff), what the boss door counts.
        const uint8_t kong = read_u8(rdram, kCurrentCharacterIndex);
        values[kCount - 2] = (kong < kKongSlots && level >= 0 && level < kLevels)
            ? read_u16(rdram, kPlayerProgress + kong * kCharacterProgressSize + kCpColouredBananas + level * 2) : 0;
    }
    for (int k = 0; k < kKongSlots; k++) {
        const uint32_t cp = kPlayerProgress + k * kCharacterProgressSize;
        for (int level = 0; level < kLevelSlots; level++) {
            jint* dst = values + kByLevel + (k * kLevelSlots + level) * 2;
            dst[0] = read_u16(rdram, cp + kCpGoldenBananas + level * 2);
            dst[1] = read_u16(rdram, cp + kCpColouredBananas + level * 2) + read_u16(rdram, cp + kCpBananasFedToTns + level * 2);
        }
    }

    {
        const uint32_t player = read_u32(rdram, kPlayerPointer);
        // Bits: 1 gun held, 2 first-person view, 4 Z + C moves possible now, 8 C-Up (first
        // person) possible now, 16 a save file is being played, 32 swimming, 64 paused, 128 a barrel ability is on; bits 8-15: the
        // player's control state; bits 16-23: the input-handler set (0xFF: not known).
        jint bits = 0;
        if (read_u8(rdram, kGameMode) == kGameModeAdventure) {
            bits |= 16;
        }
        if (read_u32(rdram, kGlobalProperties) & 2) {
            bits |= 64; // paused (code_450.c sets this once the pause menu opens)
        }
        // A Kong barrel ability is on (code_CEAE0.c): not normal size (Mini Monkey, Hunky
        // Chunky), or PaaD->unk1F0 & 0x30 (Strong Kong and the like), or the Rocketbarrel
        // (control state 0x63). Z + C-Left ends them.
        {
            const uint32_t cc = read_u32(rdram, kCharacterChange);
            const uint32_t paad = read_u32(rdram, kExtraPlayerInfo);
            bool transformed = false;
            if (cc >= 0x80000000u && cc < 0x80800000u - 0x300) {
                transformed |= read_u8(rdram, cc + kCcSize) != 1;
            }
            if (paad >= 0x80000000u && paad < 0x80800000u - 0x200) {
                transformed |= (read_u32(rdram, paad + kPaadFlags) & 0x30) != 0;
            }
            if (player >= 0x80000000u && player < 0x80800000u - 0x300) {
                transformed |= read_u8(rdram, player + kPlayerControlState) == 0x63;
            }
            if (transformed) {
                bits |= 128;
            }
        }
        if (read_u8(rdram, kCutsceneActive) != 0) {
            bits |= 1 << 26;        // a cutscene is playing
        }
        if (player >= 0x80000000u && player < 0x80800000u - 0x300) {
            if (read_u8(rdram, player + kPlayerGunOut) != 0) {
                bits |= 1;
            }
            const uint8_t control_state = read_u8(rdram, player + kPlayerControlState);
            if (control_state == 2 || control_state == 3) {
                bits |= 2;          // first person (on land, in water)
            }
            if (control_state == 4 || control_state == 5 || control_state == 0x64 || control_state == 0x65) {
                bits |= 1 << 25;    // fairy camera (looking, taking a photo)
            }
            const uint32_t input_set = g_input_set.load();
            const uint64_t sets[2] = { g_sets_frame[0].load(), g_sets_frame[1].load() };
            if (sets[0] == 0 && sets[1] == 0) {
                bits |= move_availability(rdram, 0xFFFFFFFFu);
            }
            else {
                for (uint32_t i = 0; i < static_cast<uint32_t>(kControlStates); i++) {
                    if ((sets[i >> 6] >> (i & 63)) & 1) {
                        bits |= move_availability(rdram, i);
                    }
                }
            }
            bits |= static_cast<jint>(control_state) << 8;
            bits |= static_cast<jint>(input_set < 0xFF ? input_set : 0xFF) << 16;
            // Bit 24: on his feet (standing, walking or crouching input this frame).
            for (uint32_t i = 0; i < static_cast<uint32_t>(kControlStates); i++) {
                if (((sets[i >> 6] >> (i & 63)) & 1) && handler(rdram, static_cast<uint8_t>(i), kHandlerZ) == kZCrouch) {
                    bits |= 1 << 24;
                }
            }
            if (control_state == 0x3C) {
                bits |= (1 << 24) | 4; // crouching: Z + C moves come from here
            }
            // Bit 27: under the water; bit 28: swimming on the surface (water_mode).
            {
                const int w = dk64::android::water_mode(rdram);
                if (w == 2) {
                    bits |= 1 << 27;
                } else if (w == 1) {
                    bits |= 1 << 28;
                }
            }
        }
        values[kCount - 1] = bits;
    }

    env->SetIntArrayRegion(out, 0, kCount, values);
    return JNI_TRUE;
}

// Permanent flags, read-only: out[i] = 1 if flag ids[i] is set in the current file.
extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeReadFlags(JNIEnv* env, jclass, jintArray ids, jintArray out) {
    const uint8_t* rdram = g_rdram.load();
    if (rdram == nullptr || ids == nullptr || out == nullptr) {
        return JNI_FALSE;
    }
    const jsize count = env->GetArrayLength(ids);
    if (env->GetArrayLength(out) < count) {
        return JNI_FALSE;
    }
    const uint32_t block = permanent_flag_block(rdram);
    if (block == 0) {
        return JNI_FALSE;
    }
    jint* flags = env->GetIntArrayElements(ids, nullptr);
    jint* result = env->GetIntArrayElements(out, nullptr);
    for (jsize i = 0; i < count; i++) {
        result[i] = permanent_flag(rdram, block, flags[i]) ? 1 : 0;
    }
    env->ReleaseIntArrayElements(ids, flags, JNI_ABORT);
    env->ReleaseIntArrayElements(out, result, 0);
    return JNI_TRUE;
}

// 0 not swimming, 1 swimming on the surface, 2 under the water: the Kong's control state, as
// the game uses them (code_D78D0.c: 0x4E, swimming on the surface, becomes 0x4F once the Kong
// dives more than 10 below it). Standing in shallow water is neither (the land states).
int dk64::android::water_mode(const uint8_t* rdram) {
    const uint32_t player = read_u32(rdram, kPlayerPointer);
    if (player < 0x80000000u || player >= 0x80800000u - 0x300) {
        return 0;
    }
    const uint8_t state = read_u8(rdram, player + kPlayerControlState);
    if (state == 0x4E) {
        return 1;
    }
    if (state == 0x4F) {
        return 2;
    }
    return 0;
}

void dk64::android::set_touch_kong_swap(bool enabled) {
    g_touch_kong_swap.store(enabled);
}

void dk64::android::set_bottom_buttons(int mode) {
    g_bottom_buttons.store(mode);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeBottomButtonsMode(JNIEnv*, jclass) {
    return g_bottom_buttons.load();
}

void dk64::android::set_bottom_first_person(bool shown) {
    g_bottom_first_person.store(shown);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeBottomFirstPerson(JNIEnv*, jclass) {
    return g_bottom_first_person.load() ? JNI_TRUE : JNI_FALSE;
}

void dk64::android::set_touch_feedback(bool enabled) {
    g_touch_feedback.store(enabled);
}

void dk64::android::set_touch_feedback_strength(int strength) {
    g_touch_feedback_strength.store(strength < 1 ? 1 : strength > 3 ? 3 : strength);
}

// Touch button vibration from the Dual Screen settings: 0 off, 1 light, 2 medium, 3 strong.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeTouchFeedback(JNIEnv*, jclass) {
    return g_touch_feedback.load() ? g_touch_feedback_strength.load() : 0;
}

// Touch Kong swap (bottom screen + the Tag Anywhere mod), as bits:
//   1: the "Touch Kong Swap" setting is on
//   2: the Tag Anywhere mod is enabled
//   4: the game is in normal play (a player exists, not paused or in a cutscene), so a
//      D-pad press goes to the mod rather than a menu.
//   8: Krusha Expansion's own Tag Anywhere is on (it includes Krusha). The mod leaves the
//      D-pad to the standalone mod when that one is enabled.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeKongSwap(JNIEnv*, jclass) {
    jint bits = 0;
    if (g_touch_kong_swap.load()) {
        bits |= 1;
    }
    if (recomp::mods::is_mod_enabled(kTagAnywhereModId)) {
        bits |= 2;
    }
    const uint8_t* rdram = g_rdram.load();
    if (rdram != nullptr) {
        const uint32_t player = read_u32(rdram, kPlayerPointer);
        const bool has_player = player >= 0x80000000u && player < 0x80800000u;
        const bool paused = (read_u32(rdram, kGlobalProperties) & 2) != 0;
        const bool cutscene = read_u8(rdram, kCutsceneActive) != 0;
        if (has_player && !paused && !cutscene) {
            bits |= 4;
        }
        if ((bits & 2) == 0 && krusha_active(rdram) && krusha_tag_setting()) {
            bits |= 8;
        }
    }
    return bits;
}

extern "C" void dk64_android_report_input_handler(uint32_t index) {
    if (index < 128) {
        g_sets_building[index >> 6].fetch_or(1ull << (index & 63), std::memory_order_relaxed);
    }
}

// ---- Heavy areas: a fixed draw distance cap per place -----------------------------------
//
// Some enclosed areas (caves full of lights and enemies) can't hold 30 FPS with a long draw
// distance on a handheld, and gain nothing from it since the walls hide the distance anyway.
// In the places listed here the draw distance is held at the game's normal (vanilla) value;
// everywhere else the Draw Distance setting applies as usual. A place is a map and, inside
// it, a chunk (DK64 splits maps into chunks; CharacterChange->chunk at 0x290). chunk -1 is the
// whole map. Slow places are written to the log ("Slow area"), and with Show FPS on the
// counter shows the current place, so new ones can be added from testing.
namespace {
    constexpr uint32_t kCcChunk = 0x290;          // s16 CharacterChange::chunk

    struct HeavyArea {
        uint32_t map;
        int chunk;
    };
    constexpr HeavyArea kHeavyAreas[] = {
        // Filled in from testing on the AYN Thor.
        // Angry Aztec (map 0x26): the tunnels / lit caves.
        { 0x26, 5 }, { 0x26, 6 }, { 0x26, 7 }, { 0x26, 8 }, { 0x26, 9 }, { 0x26, 10 },
    };

    std::atomic<int32_t> g_area_map{-1};
    std::atomic<int32_t> g_area_chunk{-1};

    void read_area(const uint8_t* rdram) {
        const uint32_t map = read_u32(rdram, kCurrentMap);
        const uint32_t cc = read_u32(rdram, kCharacterChange);
        int chunk = -1;
        if (cc >= 0x80000000u && cc < 0x80800000u - 0x300) {
            chunk = static_cast<int16_t>(read_u16(rdram, cc + kCcChunk));
        }
        g_area_map.store(static_cast<int32_t>(map), std::memory_order_relaxed);
        g_area_chunk.store(chunk, std::memory_order_relaxed);
    }

    bool in_heavy_area() {
        const uint32_t map = static_cast<uint32_t>(g_area_map.load(std::memory_order_relaxed));
        const int chunk = g_area_chunk.load(std::memory_order_relaxed);
        for (const HeavyArea& a : kHeavyAreas) {
            if (a.map == map && (a.chunk == -1 || a.chunk == chunk)) {
                return true;
            }
        }
        return false;
    }

    // Logs places that run slow (at most once every 5 seconds), and feeds the slowdown recorder.
    std::chrono::steady_clock::time_point g_fps_start{};
    uint32_t g_fps_frames = 0;
    std::chrono::steady_clock::time_point g_last_slow_log{};

    void watch_frame_rate() {
        const auto now = std::chrono::steady_clock::now();
        if (g_fps_frames++ == 0) {
            g_fps_start = now;
            return;
        }
        const float elapsed = std::chrono::duration<float>(now - g_fps_start).count();
        if (elapsed < 1.0f) {
            return;
        }
        const float fps = (g_fps_frames - 1) / elapsed;
        g_fps_frames = 0;
        if (elapsed < 2.0f) {   // longer gaps are pauses (app in the background), not slowness
            dk64_android_slowdown_second(fps, g_area_map.load(), g_area_chunk.load());
        }
        if (elapsed < 2.0f && fps < 27.5f && now - g_last_slow_log > std::chrono::seconds(5)) {
            g_last_slow_log = now;
            __android_log_print(ANDROID_LOG_INFO, "DK64Recomp", "Slow area: map 0x%02X chunk %d, %.1f FPS%s",
                g_area_map.load(), g_area_chunk.load(), fps, in_heavy_area() ? " (heavy area: vanilla draw distance)" : "");
        }
    }
}

int dk64::android::draw_distance(int configured) {
    return in_heavy_area() ? 0 : configured;
}

// Show FPS: the current place, as "map-chunk" (hex map), for reporting slow spots.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeArea(JNIEnv*, jclass) {
    return (g_area_map.load() & 0xFFFF) << 16 | (g_area_chunk.load() & 0xFFFF);
}

extern "C" void dk64_android_perf_hint_add_thread();
extern "C" void dk64_android_set_thread_role(int role);

extern "C" void dk64_android_report_frame() {
    if (g_frames.fetch_add(1, std::memory_order_relaxed) == 0) {
        dk64_android_perf_hint_add_thread();   // the game's own thread: performance hints,
        dk64_android_set_thread_role(0);       // and the prime core(s) (cpu_layout.cpp)
    }
    if (const uint8_t* rdram = g_rdram.load(std::memory_order_relaxed)) {
        read_area(rdram);
    }
    watch_frame_rate();
    const uint64_t lo = g_sets_building[0].exchange(0, std::memory_order_relaxed);
    const uint64_t hi = g_sets_building[1].exchange(0, std::memory_order_relaxed);
    if (lo != 0 || hi != 0) {
        // Frames where the player isn't processed (pause, loading) keep the last ones.
        g_sets_frame[0].store(lo, std::memory_order_relaxed);
        g_sets_frame[1].store(hi, std::memory_order_relaxed);
        uint32_t first = 0xFFFFFFFFu;
        for (uint32_t i = 0; i < 128; i++) {
            if (((i < 64 ? lo : hi) >> (i & 63)) & 1) {
                first = i;
                break;
            }
        }
        g_input_set.store(first, std::memory_order_relaxed);
    }
}

void dk64::android::set_show_fps(bool enabled) {
    g_show_fps.store(enabled);
}

// Game frames so far, or -1 while both "Show FPS" and "Show Area" are off.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeFrameCount(JNIEnv*, jclass) {
    return (g_show_fps.load() || g_show_area.load()) ? static_cast<jint>(g_frames.load(std::memory_order_relaxed) & 0x7FFFFFFF) : -1;
}

// Frames shown on screen by RT64, counting the in-between frames a higher Framerate setting
// adds (the count above is the game's own frames, which stay at its normal 30).
extern "C" uint32_t rt64_android_presented_frames() __attribute__((weak));

extern "C" JNIEXPORT jint JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeDisplayFrameCount(JNIEnv*, jclass) {
    if (!(g_show_fps.load() || g_show_area.load()) || rt64_android_presented_frames == nullptr) {
        return -1;
    }
    return static_cast<jint>(rt64_android_presented_frames() & 0x7FFFFFFF);
}

// Which corner readouts are on: 1 FPS, 2 area.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeOverlay(JNIEnv*, jclass) {
    return (g_show_fps.load() ? 1 : 0) | (g_show_area.load() ? 2 : 0);
}

void dk64::android::set_show_area(bool enabled) {
    g_show_area.store(enabled);
}

// Touch Kong Swap: the Kong the bottom screen is taking the player to (-1: none).
// The swap takes a few hundred ms at most; a target older than 2 s is stale (e.g. the swap was
// interrupted without being cleared) and no longer counts, so it can't leave the other Kongs
// looking un-freed.
extern "C" int32_t dk64_android_tag_target() {
    const int32_t target = g_tag_target.load(std::memory_order_relaxed);
    if (target >= 0) {
        const auto set_at = g_tag_target_set_at.load(std::memory_order_relaxed);
        if (std::chrono::steady_clock::now().time_since_epoch().count() - set_at >
            std::chrono::duration_cast<std::chrono::steady_clock::duration>(std::chrono::seconds(2)).count()) {
            g_tag_target.store(-1, std::memory_order_relaxed);
            return -1;
        }
    }
    return target;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeSetTagTarget(JNIEnv*, jclass, jint kong) {
    g_tag_target_set_at.store(std::chrono::steady_clock::now().time_since_epoch().count(), std::memory_order_relaxed);
    g_tag_target.store(kong >= 0 && kong < kKongSlots ? kong : -1, std::memory_order_relaxed);
}

// The game's pause-screen font (text style 1, printStyledText in code_100180.c), so the bottom
// screen can draw its labels with it. Only the metrics are read here, from the game's static
// data in RDRAM; the glyph textures themselves are decoded from the player's ROM in Java.
//   0x80754A34: 8 style records { first texture, texture count, height, space, kerning, anim }
//   0x80754A18: 7 pointers to 96 glyphs { s16 x_start, u8 width, u8 texture (1-based) }
//   0x80754A64: style 1's character map (the game looks each character up with strchr)
// Out: 6 style bytes, 57 map bytes, then 96 x 4 glyph bytes. False until the data is there.
extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeFontMetrics(JNIEnv* env, jclass, jbyteArray out) {
    constexpr uint32_t kStyles = 0x80754A34;
    constexpr uint32_t kGlyphTables = 0x80754A18;
    constexpr uint32_t kStyle1Map = 0x80754A64;
    constexpr int kStyle = 1, kMapLength = 57, kGlyphs = 96;
    constexpr jsize kCount = 6 + kMapLength + kGlyphs * 4;
    const uint8_t* rdram = g_rdram.load();
    if (rdram == nullptr || out == nullptr || env->GetArrayLength(out) < kCount) {
        return JNI_FALSE;
    }
    const uint32_t glyphs = read_u32(rdram, kGlyphTables + kStyle * 4);
    if (glyphs < 0x80000000u || glyphs >= 0x80800000u - kGlyphs * 4) {
        return JNI_FALSE;
    }
    jbyte bytes[kCount];
    int n = 0;
    for (int i = 0; i < 6; i++) {
        bytes[n++] = static_cast<jbyte>(read_u8(rdram, kStyles + kStyle * 6 + i));
    }
    for (int i = 0; i < kMapLength; i++) {
        bytes[n++] = static_cast<jbyte>(read_u8(rdram, kStyle1Map + i));
    }
    for (int i = 0; i < kGlyphs * 4; i++) {
        bytes[n++] = static_cast<jbyte>(read_u8(rdram, glyphs + i));
    }
    env->SetByteArrayRegion(out, 0, kCount, bytes);
    return JNI_TRUE;
}

// ---- Walk in First Person: button prompts -------------------------------------------------
// The game feel option flags (touch_controller.cpp), for the app's first person prompts.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeGameFeel(JNIEnv*, jclass) {
    return dk64::android::game_feel_flags();
}

// Walk in First Person's state (1 on, 2 gun out), for the app's button prompts.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeFpStatus(JNIEnv*, jclass) {
    return dk64::android::fp_status();
}

#include "recompinput/profiles.h"

// The controller buttons (PromptFont glyphs, as the controls menu shows them) that press N64 B
// and N64 R for player 1, then the one-press Instrument, Fairy Camera, Gun and Orange buttons
// (Configure Inputs, Modern), one per line; an empty line for one that isn't bound.
extern "C" JNIEXPORT jstring JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeButtonGlyphs(JNIEnv* env, jclass) {
    std::string out;
    const int profile = recompinput::profiles::get_input_profile_for_player(0, recompinput::InputDevice::Controller);
    for (recompinput::GameInput input : { recompinput::GameInput::B, recompinput::GameInput::R,
            recompinput::GameInput::INSTRUMENT, recompinput::GameInput::FAIRY_CAMERA,
            recompinput::GameInput::GUN, recompinput::GameInput::ORANGE }) {
        std::string glyph;
        if (profile >= 0) {
            for (size_t i = 0; i < recompinput::num_bindings_per_input && glyph.empty(); i++) {
                glyph = recompinput::profiles::get_input_binding(profile, input, i).to_string();
            }
        }
        out += glyph;
        out += '\n';
    }
    return env->NewStringUTF(out.c_str());
}

// The button pictures (assets/button_icons, as the in-game prompts draw them) for what presses
// N64 B, N64 R, the one-press Instrument, Fairy Camera, Gun and Orange, and the scope's zoom
// out / in, one name per line;
// an empty line for one with no controller button (or no controller).
std::string dk64_android_input_icon_name(int game_input);   // src/game/recomp_api.cpp
extern "C" JNIEXPORT jstring JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeButtonIcons(JNIEnv* env, jclass) {
    std::string out;
    for (recompinput::GameInput input : { recompinput::GameInput::B, recompinput::GameInput::R,
            recompinput::GameInput::INSTRUMENT, recompinput::GameInput::FAIRY_CAMERA,
            recompinput::GameInput::GUN, recompinput::GameInput::ORANGE,
            recompinput::GameInput::SCOPE_ZOOM_OUT, recompinput::GameInput::SCOPE_ZOOM_IN }) {
        out += dk64_android_input_icon_name(static_cast<int>(input));
        out += '\n';
    }
    return env->NewStringUTF(out.c_str());
}

// Rainbow Coins: each dirt patch's level slot and flag, as the game numbers them at boot
// (recomp_report_rainbow_coin). Read by the bottom screen (GameState.rainbowCoinFlags).
namespace {
    std::mutex g_coins_mutex;
    std::vector<int32_t> g_coins;   // level, flag, level, flag...
}

void dk64::android::report_rainbow_coin(int level, int flag) {
    std::lock_guard<std::mutex> lock(g_coins_mutex);
    for (size_t i = 0; i + 1 < g_coins.size(); i += 2) {
        if (g_coins[i + 1] == flag) {
            return;
        }
    }
    g_coins.push_back(level);
    g_coins.push_back(flag);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_bownz_dk64recomp_GameState_nativeRainbowCoins(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(g_coins_mutex);
    jintArray out = env->NewIntArray(static_cast<jsize>(g_coins.size()));
    if (out != nullptr && !g_coins.empty()) {
        env->SetIntArrayRegion(out, 0, static_cast<jsize>(g_coins.size()), g_coins.data());
    }
    return out;
}
