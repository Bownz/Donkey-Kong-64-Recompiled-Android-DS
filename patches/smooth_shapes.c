// Smooth Shapes and Soft Shadows (Settings > Video): when an area loads, its level geometry is
// rounded off and re-tessellated, and/or darkened in corners and crevices (ambient occlusion,
// smooth_core.c), and the game is pointed at the new display lists. The
// game lights map vertices every frame into its own buffers, so the new vertices take their
// colours from those buffers just before each chunk is drawn. Off: nothing here runs.
#include "patches.h"
#include "options.h"
#include "smooth_core.h"

// Chunk records (0x1C8 bytes, chunk_array_pointer): +0x05 mode, +0x2C.. four DLs (one per draw
// pass), +0x4C sub-blocks (mode 2: 0x24 bytes each: +4.. four DLs, +0x14.. four vertex bases),
// +0x50 sub-block count, +0x58 vertex base.
extern u8 *chunk_array_pointer;
extern s32 D_global_asm_807F6C28;   // chunk count
extern u8 D_global_asm_807F5FED;
extern void *D_global_asm_807F5DE0; // the loaded map geometry

#define SM_CHUNK_SIZE 0x1C8
#define SM_POOL_SIZE (5u << 20)
#define SM_MAXBLOCKS 1536
#define SM_MAXCHUNKS 256

static u8 sm_pool[SM_POOL_SIZE] __attribute__((aligned(16)));
static SmBlock sm_blocks[SM_MAXBLOCKS];
static void **sm_lit_slot[SM_MAXBLOCKS];
static void **sm_dl_slot[SM_MAXBLOCKS];   // where the game keeps this block's segment 6 base for the frame
static u8 sm_block_type[SM_MAXBLOCKS];
static u16 sm_chunk_first[SM_MAXCHUNKS + 1];
static int sm_nblocks;
static void *sm_geometry;                  // the map these were built for

u32 sm_phys(const void *p) { return osVirtualToPhysical((void *)p); }

static void sm_add(void **dl_slot, void **lit_slot, u8 type) {
    u32 dl = (u32)*dl_slot;
    if (sm_nblocks >= SM_MAXBLOCKS || dl == 0xFFFFFFFF || dl == 0 || *lit_slot == 0) return;
    SmBlock *b = &sm_blocks[sm_nblocks];
    b->dl = (const u32 *)dl; b->vtx = (const SmVtx *)*lit_slot; b->group = type;
    sm_lit_slot[sm_nblocks] = lit_slot; sm_dl_slot[sm_nblocks] = dl_slot; sm_block_type[sm_nblocks] = type;
    sm_nblocks++;
}

static void smooth_shapes_map_loaded(void) {
    int opts = recomp_get_smooth_shapes(), level = opts & 0xF, shadows = (opts >> 4) & 1, c, t, e, n, bi;
    sm_nblocks = 0; sm_geometry = 0;
    if (level <= 0 && !shadows) return;
    n = D_global_asm_807F6C28;
    if (n <= 0 || n > SM_MAXCHUNKS || chunk_array_pointer == 0) return;
    for (c = 0; c < n; c++) {
        u8 *ch = chunk_array_pointer + c * SM_CHUNK_SIZE;
        sm_chunk_first[c] = sm_nblocks;
        if (ch[5] != 2) {
            for (t = 0; t < 4; t++) sm_add((void **)(ch + 0x2C + t * 4), (void **)(ch + 0x58), t);
        } else {
            u8 *ents = *(u8 **)(ch + 0x4C); s32 cnt = *(s32 *)(ch + 0x50);
            for (e = 0; ents && e < cnt; e++) {
                u8 *ent = ents + e * 0x24;
                for (t = 0; t < 4; t++) sm_add((void **)(ent + 4 + t * 4), (void **)(ent + 0x14 + t * 4), t);
            }
        }
    }
    sm_chunk_first[n] = sm_nblocks;

    SmParams p;
    p.segments = level >= 2 ? 4 : 3;
    p.crease_cos = level >= 2 ? 0.50f : 0.574f;   // 60 / 55 degrees
    p.floor_lo = 0.75f; p.floor_hi = 0.92f;        // flat floors stay as they are (you walk on them)
    p.strength = level > 0 ? 1.0f : 0.0f;          // Soft Shadows alone: shapes unchanged
    p.ao_strength = shadows ? 0.6f : 0.0f; p.ao_radius = 450.0f; p.ao_rays = 10;
    u32 used = sm_build(sm_blocks, sm_nblocks, &p, sm_pool, SM_POOL_SIZE);
    if (used == 0 && level >= 2) { p.segments = 3; used = sm_build(sm_blocks, sm_nblocks, &p, sm_pool, SM_POOL_SIZE); }
    if (used == 0) { sm_nblocks = 0; return; }
    // Point the game at the new display lists.
    for (bi = 0; bi < sm_nblocks; bi++) if (sm_blocks[bi].new_dl) *sm_dl_slot[bi] = sm_blocks[bi].new_dl;
    sm_geometry = D_global_asm_807F5DE0;
}

// Called by the chunk drawing (patches_main.c) just before a chunk's pass is drawn.
void smooth_shapes_before_draw(s32 chunk, s32 type) {
    int i;
    if (sm_geometry == 0 || sm_geometry != D_global_asm_807F5DE0 || chunk < 0 || chunk >= D_global_asm_807F6C28 || chunk >= SM_MAXCHUNKS) return;
    for (i = sm_chunk_first[chunk]; i < sm_chunk_first[chunk + 1]; i++) {
        if (sm_block_type[i] != type || sm_blocks[i].new_dl == 0) continue;
        const SmVtx *lit = (const SmVtx *)*sm_lit_slot[i];
        if (lit) sm_update_colors(&sm_blocks[i], lit);
    }
}

// End of the map geometry setup (func_global_asm_8062F050).
RECOMP_PATCH void func_global_asm_8062F318(void) {
    D_global_asm_807F5FED = 1;
    smooth_shapes_map_loaded();
}
