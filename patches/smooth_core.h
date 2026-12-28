// Smooth Shapes: rounds off low-poly map geometry by curving it (PN triangles with an
// auto-smooth crease angle) and re-tessellating, without cracks between pieces.
// Plain C, no libc: runs in the game patch (MIPS) and in a host test harness.
#ifndef SM_CORE_H
#define SM_CORE_H

#ifdef SM_HOST
#include <stdint.h>
typedef int8_t s8; typedef int16_t s16; typedef uint16_t u16; typedef int32_t s32; typedef uint32_t u32; typedef uint8_t u8; typedef float f32;
#else
#include "ultra64.h"
#endif

// One N64 vertex (same layout as Vtx_t).
typedef struct { s16 ob[3]; u16 flag; s16 tc[2]; u8 cn[4]; } SmVtx;

// Where a generated vertex takes its colour from, each frame: a blend of up to three of
// the original block's (lit) vertices. Weights are out of 255 (wa = 255 - wb - wc).
typedef struct { u16 a, b, c; u8 wb, wc, shade; } SmSrc;

// A water vertex: its index in new_vtx, resting height, and how much it moves (0 at the edges).
typedef struct SmWave { u32 idx; s16 y; u8 amount; u8 pad; } SmWave;  // shade: soft-shadow multiplier (255 = none)

// One original display list ("block") the game draws with segment 6 = its vertex base.
typedef struct {
    const u32 *dl;        // original DL (pairs of words), ends with G_ENDDL
    const SmVtx *vtx;     // its vertices (segment 6 base at load time)
    u8 group;             // only blocks of the same group are joined (the draw pass/type)
    // Results:
    u32 *new_dl;          // replacement DL (0 if left as it was)
    SmVtx *new_vtx; SmSrc *src; u32 new_count;   // generated vertices and their colour sources
    struct SmWave *wave; u32 wave_count;          // water vertices that move with the waves
} SmBlock;

typedef struct {
    int segments;         // 2..4 pieces per curved edge
    f32 crease_cos;       // edges sharper than this stay sharp (cos of the crease angle)
    f32 floor_lo, floor_hi; // floors (normal.y above floor_hi on both sides) aren't rounded; full rounding below floor_lo
    f32 strength;         // 0..1 scale of the bulge (0: shapes unchanged)
    f32 ao_strength;      // soft shadows in corners: 0 off .. 1 full
    f32 ao_radius;        // how far (map units) a corner's walls count
    int ao_rays;          // rays per vertex (<= 32)
    int water;            // moving water: flat surfaces of see-through passes get a grid of waves
    f32 water_spacing;    // target grid spacing (map units)
    int water_budget;     // most triangles for one body of water
} SmParams;

// Physical address of pool memory, for G_VTX/G_DL commands (supplied by the caller).
u32 sm_phys(const void *p);

// Builds replacements for all blocks using memory from pool. Returns bytes used, or 0 if
// it ran out (then no block is changed).
u32 sm_build(SmBlock *blocks, int nblocks, const SmParams *p, void *pool, u32 pool_size);

// Copies colours for one block from its current lit vertex buffer (segment 6 this frame).
void sm_update_colors(const SmBlock *b, const SmVtx *lit);

// Moves a block's water vertices for time t (seconds) and brightens the crests. After sm_update_colors.
void sm_animate_water(const SmBlock *b, f32 t);

#endif
