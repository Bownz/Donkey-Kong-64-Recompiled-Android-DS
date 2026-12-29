// Smooth Shapes core. See sm_core.h.
#include "smooth_core.h"

#ifdef SM_HOST
#include <math.h>
#define SQRTF(x) sqrtf(x)
#else
#include "misc_funcs.h"
#define SQRTF(x) sqrtf_recomp(x)
#endif

#define MAXCACHE 64
#define BATCH 32

typedef struct { f32 x, y, z; } V3;
static inline V3 v3(f32 x, f32 y, f32 z) { V3 r = { x, y, z }; return r; }
static inline V3 vadd(V3 a, V3 b) { return v3(a.x + b.x, a.y + b.y, a.z + b.z); }
static inline V3 vsub(V3 a, V3 b) { return v3(a.x - b.x, a.y - b.y, a.z - b.z); }
static inline V3 vmul(V3 a, f32 s) { return v3(a.x * s, a.y * s, a.z * s); }
static inline f32 vdot(V3 a, V3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
static inline V3 vcross(V3 a, V3 b) { return v3(a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x); }
static inline f32 vlen(V3 a) { return SQRTF(vdot(a, a)); }
static inline V3 vnorm(V3 a) { f32 l = vlen(a); return l > 1e-12f ? vmul(a, 1.0f / l) : v3(0, 0, 0); }

// acos for weights only (max error ~0.01 rad)
static f32 sm_acos(f32 x) {
    int neg = x < 0; if (neg) x = -x; if (x > 1) x = 1;
    f32 r = (((-0.0187293f * x + 0.0742610f) * x - 0.2121144f) * x + 1.5707288f) * SQRTF(1.0f - x);
    return neg ? 3.14159265f - r : r;
}

// ---- memory: outputs grow up from the bottom, scratch grows down from the top ----
typedef struct { u8 *lo, *hi; int fail; } Pool;
static void *alloc_lo(Pool *p, u32 n) { n = (n + 7) & ~7u; if (p->fail || p->lo + n > p->hi) { p->fail = 1; return 0; } void *r = p->lo; p->lo += n; return r; }
static void *alloc_hi(Pool *p, u32 n) { n = (n + 7) & ~7u; if (p->fail || p->hi - n < p->lo) { p->fail = 1; return 0; } p->hi -= n; return p->hi; }
static void zero(void *d, u32 n) { u8 *b = d; while (n--) *b++ = 0; }

// ---- mesh ----
typedef struct { int block; u16 c[3]; int iv[3]; int w[3]; int e[3]; u8 dir[3]; u8 curved, degenerate, water; u16 wn; } Face;
typedef struct { int wa, wb; int f[2]; u8 cnt, dir0, bad, smooth, curved, split; V3 o1, o2; } Edge; // o1/o2 = control point offsets from the straight line

typedef struct {
    const SmParams *p;
    int nf, nw, ne;
    Face *f; Edge *e;
    V3 *wpos;            // welded positions
    int *fan;            // per corner (f*3+k) union-find parent
    V3 *fann;            // per corner root: accumulated normal
    V3 *fn;              // face normals
    u8 *wbound;          // per welded vertex: on the edge of a body of water
} Mesh;

static int uf_find(int *p, int x) { while (p[x] != x) { p[x] = p[p[x]]; x = p[x]; } return x; }
static void uf_union(int *p, int a, int b) { a = uf_find(p, a); b = uf_find(p, b); if (a != b) p[a] = b; }

static u32 hash3(int a, int b, int c, int d) { u32 h = (u32)a * 73856093u ^ (u32)b * 19349663u ^ (u32)c * 83492791u ^ (u32)d * 2654435761u; return h ^ (h >> 15); }

// Walk a DL: calls tri() for each triangle with block-local vertex indices; returns 0 if the DL has something we can't handle.
typedef struct { int block; Mesh *m; int count_only; int nt; Face *out; int maxidx; } WalkCtx;
static int walk_dl(const u32 *dl, WalkCtx *w) {
    int cache[MAXCACHE]; int i;
    for (i = 0; i < MAXCACHE; i++) cache[i] = -1;
    for (i = 0; i < 0x10000; i++) {
        u32 w0 = dl[i * 2], w1 = dl[i * 2 + 1]; u32 op = w0 >> 24;
        if (op == 0xDF) return 1;
        if (op == 0x01) {
            int n = (w0 >> 12) & 0xFF, v0 = ((w0 >> 1) & 0x7F) - n, k;
            if ((w1 >> 24) != 6 || v0 < 0 || v0 + n > MAXCACHE) return 0;
            for (k = 0; k < n; k++) cache[v0 + k] = (int)((w1 & 0xFFFFFF) / 16) + k;
        } else if (op == 0x05 || op == 0x06 || op == 0x07) {
            u32 ws[2]; int nt = op == 0x05 ? 1 : 2, t;
            ws[0] = w0; ws[1] = w1;
            for (t = 0; t < nt; t++) {
                int a = ((ws[t] >> 16) & 0xFF) / 2, b = ((ws[t] >> 8) & 0xFF) / 2, c = (ws[t] & 0xFF) / 2;
                if (op == 0x07) { // quad: (a b c d) -> (a b c), (a c d)
                    int q0 = ((w1 >> 24) & 0xFF) / 2, q1 = ((w1 >> 16) & 0xFF) / 2, q2 = ((w1 >> 8) & 0xFF) / 2, q3 = (w1 & 0xFF) / 2;
                    if (t == 0) { a = q0; b = q1; c = q2; } else { a = q0; b = q2; c = q3; }
                }
                if (a >= MAXCACHE || b >= MAXCACHE || c >= MAXCACHE || cache[a] < 0 || cache[b] < 0 || cache[c] < 0) return 0;
                if (!w->count_only) {
                    Face *f = &w->out[w->nt]; zero(f, sizeof(*f));
                    f->block = w->block; f->c[0] = cache[a]; f->c[1] = cache[b]; f->c[2] = cache[c];
                }
                if (cache[a] > w->maxidx) w->maxidx = cache[a];
                if (cache[b] > w->maxidx) w->maxidx = cache[b];
                if (cache[c] > w->maxidx) w->maxidx = cache[c];
                w->nt++;
            }
        } else if (op == 0x02) {
            return 0; // G_MODIFYVTX: leave this block alone
        }
    }
    return 0;
}

static f32 floor_factor(const SmParams *p, f32 ny0, f32 ny1) {
    f32 ny = ny0 < ny1 ? ny0 : ny1;
    if (ny >= p->floor_hi) return 0;
    if (ny <= p->floor_lo) return 1;
    return (p->floor_hi - ny) / (p->floor_hi - p->floor_lo);
}

// Point i of N along edge e, measured from the face corner 'from' (a welded id).
static V3 edge_point(const Mesh *m, int ei, int i, int N, int from) {
    const Edge *e = &m->e[ei];
    int ic = from == e->wa ? i : N - i; // canonical: always computed from wa
    f32 t = (f32)ic / (f32)N, s = 1.0f - t;
    V3 A = m->wpos[e->wa], B = m->wpos[e->wb];
    V3 b1 = vadd(vmul(vadd(vmul(A, 2), B), 1.0f / 3.0f), e->o1);
    V3 b2 = vadd(vmul(vadd(vmul(B, 2), A), 1.0f / 3.0f), e->o2);
    return vadd(vadd(vmul(A, s * s * s), vmul(b1, 3 * s * s * t)), vadd(vmul(b2, 3 * s * t * t), vmul(B, t * t * t)));
}

static s16 rnd16(f32 x) { if (x > 32767) x = 32767; if (x < -32768) x = -32768; return (s16)(x < 0 ? (int)(x - 0.5f) : (int)(x + 0.5f)); }

// ---- output of one face as generated vertices + triangles (indices into the face's own list) ----
typedef struct { s16 pos[3]; s16 tc[2]; SmSrc src; V3 n; u8 wave; } GV;
#define WATER_MAXN 48
typedef struct { GV *v; int nv, cap; u16 (*t)[3]; int nt, tcap; int *idx; } FaceOut;

static void gv_make(GV *g, Mesh *m, const SmBlock *b, const Face *f, V3 pos, f32 w0, f32 w1, f32 w2) {
    const SmVtx *c0 = &b->vtx[f->c[0]], *c1 = &b->vtx[f->c[1]], *c2 = &b->vtx[f->c[2]];
    int k, i1, i2; u16 ids[3]; int ws[3];
    g->pos[0] = rnd16(pos.x); g->pos[1] = rnd16(pos.y); g->pos[2] = rnd16(pos.z);
    g->tc[0] = rnd16(c0->tc[0] * w0 + c1->tc[0] * w1 + c2->tc[0] * w2);
    g->tc[1] = rnd16(c0->tc[1] * w0 + c1->tc[1] * w1 + c2->tc[1] * w2);
    // colour sources, merged and in a canonical order so shared vertices match
    ids[0] = f->c[0]; ids[1] = f->c[1]; ids[2] = f->c[2];
    i1 = (int)(w1 * 255 + 0.5f); i2 = (int)(w2 * 255 + 0.5f); if (i1 + i2 > 255) i2 = 255 - i1;
    ws[0] = 255 - i1 - i2; ws[1] = i1; ws[2] = i2;
    for (k = 0; k < 3; k++) { int j; for (j = k + 1; j < 3; j++) if (ws[j] > 0 && (ws[k] == 0 || ids[j] < ids[k])) { u16 ti = ids[k]; int tw = ws[k]; ids[k] = ids[j]; ws[k] = ws[j]; ids[j] = ti; ws[j] = tw; } }
    for (k = 1; k < 3; k++) if (ws[k] == 0) ids[k] = ids[0];
    g->src.a = ids[0]; g->src.b = ids[1]; g->src.c = ids[2]; g->src.wb = (u8)ws[1]; g->src.wc = (u8)ws[2]; g->src.shade = 255; g->wave = 0;
    {   // normal: the corners' smoothed normals blended (just the face's own when it's flat)
        int fi = (int)(f - m->f);
        if (f->curved) {
            V3 n0 = m->fann[uf_find(m->fan, fi * 3)], n1 = m->fann[uf_find(m->fan, fi * 3 + 1)], n2 = m->fann[uf_find(m->fan, fi * 3 + 2)];
            g->n = vnorm(vadd(vadd(vmul(n0, w0), vmul(n1, w1)), vmul(n2, w2)));
        } else g->n = m->fn[fi];
    }
}

static int fo_add(FaceOut *o, GV *g) { if (o->nv >= o->cap) return 0; o->v[o->nv] = *g; return o->nv++; }
static void fo_tri(FaceOut *o, int a, int b, int c) { if (o->nt < o->tcap) { o->t[o->nt][0] = a; o->t[o->nt][1] = b; o->t[o->nt][2] = c; o->nt++; } }

static void face_out(Mesh *m, const SmBlock *b, const Face *f, FaceOut *o) {
    int N = m->p->segments; GV g; int k;
    V3 P[3]; for (k = 0; k < 3; k++) P[k] = m->wpos[f->w[k]];
    o->nv = 0; o->nt = 0;
    int split[3]; int anysplit = 0;
    for (k = 0; k < 3; k++) { split[k] = m->e[f->e[k]].split && !f->degenerate; anysplit |= split[k]; }
    if (f->water) {
        // a flat grid; points on shared edges come from the edge (so both sides match exactly)
        int Nw = f->wn, a, bb, row = Nw + 1;
        for (a = 0; a <= Nw; a++) for (bb = 0; bb <= Nw - a; bb++) {
            int cc = Nw - a - bb; f32 u = (f32)cc / Nw, v = (f32)a / Nw, w = (f32)bb / Nw; V3 pos; int moving;
            const Edge *e0 = &m->e[f->e[0]], *e1 = &m->e[f->e[1]], *e2 = &m->e[f->e[2]];
            #define WOPEN(e) ((e)->cnt == 2 && m->f[(e)->f[0]].water && m->f[(e)->f[1]].water && m->f[(e)->f[0]].wn == m->f[(e)->f[1]].wn)
            if ((a == 0 && bb == 0) || (a == Nw) || (bb == Nw)) { int ci = (a == Nw) ? 1 : ((bb == Nw) ? 2 : 0); pos = P[ci]; moving = !m->wbound[f->w[ci]]; }
            else if (bb == 0) { pos = edge_point(m, f->e[0], a, Nw, f->w[0]); moving = WOPEN(e0); }
            else if (cc == 0) { pos = edge_point(m, f->e[1], bb, Nw, f->w[1]); moving = WOPEN(e1); }
            else if (a == 0) { pos = edge_point(m, f->e[2], cc, Nw, f->w[2]); moving = WOPEN(e2); }
            else { pos = vadd(vadd(vmul(P[0], u), vmul(P[1], v)), vmul(P[2], w)); moving = 1; }
            #undef WOPEN
            gv_make(&g, m, b, f, pos, u, v, w); g.wave = moving ? 255 : 0;
            o->idx[a * row + bb] = fo_add(o, &g);
        }
        for (a = 0; a < Nw; a++) for (bb = 0; bb < Nw - a; bb++) {
            fo_tri(o, o->idx[a * row + bb], o->idx[(a + 1) * row + bb], o->idx[a * row + bb + 1]);
            if (a + bb <= Nw - 2) fo_tri(o, o->idx[(a + 1) * row + bb], o->idx[(a + 1) * row + bb + 1], o->idx[a * row + bb + 1]);
        }
        return;
    }
    if (!anysplit) {
        for (k = 0; k < 3; k++) { gv_make(&g, m, b, f, P[k], k == 0, k == 1, k == 2); fo_add(o, &g); }
        fo_tri(o, 0, 1, 2); return;
    }
    if (f->curved) {
        // cubic Bezier triangle; edges come from the shared edge curves
        V3 c[3][2]; // control points along edge k (corner k -> k+1)
        for (k = 0; k < 3; k++) {
            const Edge *e = &m->e[f->e[k]]; V3 A = P[k], B = P[(k + 1) % 3];
            V3 l1 = vmul(vadd(vmul(A, 2), B), 1.0f / 3.0f), l2 = vmul(vadd(vmul(B, 2), A), 1.0f / 3.0f);
            if (f->w[k] == e->wa) { c[k][0] = vadd(l1, e->o1); c[k][1] = vadd(l2, e->o2); }
            else { c[k][0] = vadd(l1, e->o2); c[k][1] = vadd(l2, e->o1); }
        }
        V3 E = vmul(vadd(vadd(vadd(c[0][0], c[0][1]), vadd(c[1][0], c[1][1])), vadd(c[2][0], c[2][1])), 1.0f / 6.0f);
        V3 Vc = vmul(vadd(vadd(P[0], P[1]), P[2]), 1.0f / 3.0f);
        V3 b111 = vadd(E, vmul(vsub(E, Vc), 0.5f));
        int a, bb, row = N + 1;
        for (a = 0; a <= N; a++) for (bb = 0; bb <= N - a; bb++) {
            int cc = N - a - bb; // weights: corner0 = cc/N, corner1 = a/N, corner2 = bb/N
            f32 u = (f32)cc / N, v = (f32)a / N, w = (f32)bb / N; V3 pos;
            if (bb == 0) pos = edge_point(m, f->e[0], a, N, f->w[0]);
            else if (cc == 0) pos = edge_point(m, f->e[1], bb, N, f->w[1]);
            else if (a == 0) pos = edge_point(m, f->e[2], cc, N, f->w[2]);
            else {
                // b300=P0(u) b030=P1(v) b003=P2(w)
                pos = vadd(vadd(vmul(P[0], u * u * u), vmul(P[1], v * v * v)), vmul(P[2], w * w * w));
                pos = vadd(pos, vmul(c[0][0], 3 * u * u * v)); pos = vadd(pos, vmul(c[0][1], 3 * u * v * v));
                pos = vadd(pos, vmul(c[1][0], 3 * v * v * w)); pos = vadd(pos, vmul(c[1][1], 3 * v * w * w));
                pos = vadd(pos, vmul(c[2][0], 3 * w * w * u)); pos = vadd(pos, vmul(c[2][1], 3 * w * u * u));
                pos = vadd(pos, vmul(b111, 6 * u * v * w));
            }
            gv_make(&g, m, b, f, pos, u, v, w); o->idx[a * row + bb] = fo_add(o, &g);
        }
        for (a = 0; a < N; a++) for (bb = 0; bb < N - a; bb++) {
            fo_tri(o, o->idx[a * row + bb], o->idx[(a + 1) * row + bb], o->idx[a * row + bb + 1]);
            if (a + bb <= N - 2) fo_tri(o, o->idx[(a + 1) * row + bb], o->idx[(a + 1) * row + bb + 1], o->idx[a * row + bb + 1]);
        }
        return;
    }
    // flat face next to curved ones: points along split edges, then a fan
    int ring[3 * 4 + 3]; f32 rw[3 * 4 + 3][3]; int nr = 0, nsplit = 0, only = -1;
    for (k = 0; k < 3; k++) {
        int n = split[k] ? N : 1, i;
        if (split[k]) { nsplit++; only = k; }
        for (i = 0; i < n; i++) {
            f32 t = (f32)i / n; V3 pos = i == 0 ? P[k] : edge_point(m, f->e[k], i, N, f->w[k]);
            f32 w[3] = { 0, 0, 0 }; w[k] = 1 - t; w[(k + 1) % 3] = t;
            gv_make(&g, m, b, f, pos, w[0], w[1], w[2]); ring[nr] = fo_add(o, &g); rw[nr][0] = w[0]; rw[nr][1] = w[1]; rw[nr][2] = w[2]; nr++;
        }
    }
    if (nsplit == 1) {
        // fan from the corner opposite the split edge
        int opp = (only + 2) % 3, start = 0, i;
        for (i = 0; i < nr; i++) if (rw[i][opp] == 1.0f) start = i;
        for (i = 1; i + 1 < nr; i++) fo_tri(o, ring[start], ring[(start + i) % nr], ring[(start + i + 1) % nr]);
    } else {
        int i, cidx;
        gv_make(&g, m, b, f, vmul(vadd(vadd(P[0], P[1]), P[2]), 1.0f / 3.0f), 1.0f / 3, 1.0f / 3, 1.0f / 3);
        cidx = fo_add(o, &g);
        for (i = 0; i < nr; i++) fo_tri(o, cidx, ring[i], ring[(i + 1) % nr]);
    }
}


// ---- soft shadows: rays from each vertex against the level (a small BVH over the triangles) ----
typedef struct { f32 mn[3], mx[3]; int a, n; } BNode;   // n > 0: leaf of tris [a, a+n); else children a, a+1
typedef struct { s16 p[3]; s8 n[3]; u8 used, shade; } AoCache;
#define AO_CACHE 65536
typedef struct { BNode *nodes; int nn; int *tri; V3 *p0, *e1, *e2; int nt; f32 radius; int rays; f32 strength; AoCache *cache; int ncache; } Bvh;

static void bvh_bounds(Bvh *b, int first, int n, f32 *mn, f32 *mx, int cent) {
    int i, k; for (k = 0; k < 3; k++) { mn[k] = 1e30f; mx[k] = -1e30f; }
    for (i = first; i < first + n; i++) {
        int t = b->tri[i]; V3 v[3]; v[0] = b->p0[t]; v[1] = vadd(b->p0[t], b->e1[t]); v[2] = vadd(b->p0[t], b->e2[t]);
        if (cent) { V3 c = vmul(vadd(vadd(v[0], v[1]), v[2]), 1.0f / 3); v[0] = v[1] = v[2] = c; }
        for (k = 0; k < 3; k++) { f32 *q = &v[k].x;
            if (q[0] < mn[0]) mn[0] = q[0]; if (q[1] < mn[1]) mn[1] = q[1]; if (q[2] < mn[2]) mn[2] = q[2];
            if (q[0] > mx[0]) mx[0] = q[0]; if (q[1] > mx[1]) mx[1] = q[1]; if (q[2] > mx[2]) mx[2] = q[2]; }
    }
}
static int bvh_build(Bvh *b) {
    int stack[64], sp = 0; b->nn = 1;
    b->nodes[0].a = 0; b->nodes[0].n = b->nt; stack[sp++] = 0;
    while (sp) {
        BNode *nd = &b->nodes[stack[--sp]]; int first = nd->a, n = nd->n, ax, i, j; f32 cmn[3], cmx[3], mid;
        bvh_bounds(b, first, n, nd->mn, nd->mx, 0);
        if (n <= 4) continue;
        bvh_bounds(b, first, n, cmn, cmx, 1);
        ax = 0; if (cmx[1] - cmn[1] > cmx[ax] - cmn[ax]) ax = 1; if (cmx[2] - cmn[2] > cmx[ax] - cmn[ax]) ax = 2;
        mid = (cmn[ax] + cmx[ax]) * 0.5f;
        for (i = first, j = first + n - 1; i <= j;) {
            int t = b->tri[i]; V3 c = vmul(vadd(vadd(vmul(b->p0[t], 3), b->e1[t]), b->e2[t]), 1.0f / 3);
            if ((&c.x)[ax] < mid) i++; else { int x = b->tri[i]; b->tri[i] = b->tri[j]; b->tri[j] = x; j--; }
        }
        int nl = i - first; if (nl == 0 || nl == n) nl = n / 2;
        if (sp + 2 > 64) continue;
        int c0 = b->nn; b->nn += 2;
        b->nodes[c0].a = first; b->nodes[c0].n = nl; b->nodes[c0 + 1].a = first + nl; b->nodes[c0 + 1].n = n - nl;
        nd->a = c0; nd->n = 0;
        stack[sp++] = c0; stack[sp++] = c0 + 1;
    }
    return 1;
}
static int ray_box(const BNode *nd, V3 o, V3 inv, f32 tmax) {
    f32 t0 = 0, t1 = tmax; int k;
    for (k = 0; k < 3; k++) {
        f32 a = ((&o.x)[k]), iv = (&inv.x)[k];
        f32 ta = (nd->mn[k] - a) * iv, tb = (nd->mx[k] - a) * iv;
        if (ta > tb) { f32 x = ta; ta = tb; tb = x; }
        if (ta > t0) t0 = ta; if (tb < t1) t1 = tb;
        if (t0 > t1) return 0;
    }
    return 1;
}
static int ray_hit(const Bvh *b, V3 o, V3 d, f32 tmax) {
    int stack[64], sp = 0; V3 inv = v3(1.0f / (d.x != 0 ? d.x : 1e-9f), 1.0f / (d.y != 0 ? d.y : 1e-9f), 1.0f / (d.z != 0 ? d.z : 1e-9f));
    stack[sp++] = 0;
    while (sp) {
        const BNode *nd = &b->nodes[stack[--sp]];
        if (!ray_box(nd, o, inv, tmax)) continue;
        if (nd->n == 0) { if (sp + 2 <= 64) { stack[sp++] = nd->a; stack[sp++] = nd->a + 1; } continue; }
        int i;
        for (i = nd->a; i < nd->a + nd->n; i++) {
            int t = b->tri[i]; V3 e1 = b->e1[t], e2 = b->e2[t], pv = vcross(d, e2); f32 det = vdot(e1, pv);
            if (det > -1e-6f && det < 1e-6f) continue;
            f32 id = 1.0f / det; V3 tv = vsub(o, b->p0[t]); f32 u = vdot(tv, pv) * id; if (u < 0 || u > 1) continue;
            V3 qv = vcross(tv, e1); f32 v = vdot(d, qv) * id; if (v < 0 || u + v > 1) continue;
            f32 tt = vdot(e2, qv) * id; if (tt > 0 && tt < tmax) return 1;
        }
    }
    return 0;
}
// cosine-weighted directions around +Z (precomputed spiral), and 8 turns to vary them per vertex
static const f32 ao_dirs[32][3] = {
#define D(x, y, z) { x, y, z }
    D(0.125f, 0.000f, 0.992f), D(-0.160f, 0.146f, 0.976f), D(0.024f, -0.278f, 0.960f), D(0.201f, 0.262f, 0.944f),
    D(-0.369f, -0.065f, 0.927f), D(0.350f, -0.223f, 0.910f), D(-0.117f, 0.435f, 0.893f), D(-0.223f, -0.430f, 0.875f),
    D(0.484f, 0.177f, 0.857f), D(-0.504f, 0.208f, 0.839f), D(0.243f, -0.519f, 0.820f), D(0.179f, 0.572f, 0.800f),
    D(-0.541f, -0.313f, 0.781f), D(0.634f, -0.139f, 0.760f), D(-0.387f, 0.551f, 0.740f), D(-0.089f, -0.690f, 0.718f),
    D(0.549f, 0.463f, 0.696f), D(-0.739f, 0.031f, 0.673f), D(0.539f, -0.536f, 0.650f), D(-0.036f, 0.780f, 0.625f),
    D(-0.513f, -0.615f, 0.599f), D(0.812f, 0.109f, 0.573f), D(-0.688f, 0.479f, 0.545f), D(0.188f, -0.836f, 0.515f),
    D(0.435f, 0.759f, 0.484f), D(-0.850f, -0.271f, 0.451f), D(0.826f, -0.382f, 0.415f), D(-0.358f, 0.855f, 0.375f),
    D(-0.319f, -0.888f, 0.331f), D(0.850f, 0.447f, 0.280f), D(-0.944f, 0.249f, 0.217f), D(0.537f, -0.835f, 0.125f)
#undef D
};
static const f32 ao_rot[8][2] = { {1, 0}, {0.707f, 0.707f}, {0, 1}, {-0.707f, 0.707f}, {-1, 0}, {-0.707f, -0.707f}, {0, -1}, {0.707f, -0.707f} };
static u8 ao_shade_calc(const Bvh *b, V3 p, V3 n);
// Same spot and facing as before (shared corners, other batches): reuse the answer.
static u8 ao_shade(Bvh *b, V3 p, V3 n) {
    if (!b || b->strength <= 0 || vdot(n, n) < 0.5f) return 255;
    if (!b->cache) return ao_shade_calc(b, p, n);
    s16 key[3] = { (s16)p.x, (s16)p.y, (s16)p.z }; s8 nk[3] = { (s8)(n.x * 100), (s8)(n.y * 100), (s8)(n.z * 100) };
    u32 h = hash3(key[0], key[1], key[2], nk[0] * 65536 + nk[1] * 256 + nk[2]) & (AO_CACHE - 1);
    for (;;) {
        AoCache *c = &b->cache[h];
        if (!c->used) {
            u8 r = ao_shade_calc(b, p, n);
            if (b->ncache < AO_CACHE * 3 / 4) { c->used = 1; c->p[0] = key[0]; c->p[1] = key[1]; c->p[2] = key[2]; c->n[0] = nk[0]; c->n[1] = nk[1]; c->n[2] = nk[2]; c->shade = r; b->ncache++; }
            return r;
        }
        if (c->p[0] == key[0] && c->p[1] == key[1] && c->p[2] == key[2] && c->n[0] == nk[0] && c->n[1] == nk[1] && c->n[2] == nk[2]) return c->shade;
        h = (h + 1) & (AO_CACHE - 1);
    }
}
static u8 ao_shade_calc(const Bvh *b, V3 p, V3 n) {
    V3 t = vnorm(vcross(n, (n.y > 0.9f || n.y < -0.9f) ? v3(1, 0, 0) : v3(0, 1, 0))), bt = vcross(n, t);
    u32 h = hash3((int)p.x, (int)p.y, (int)p.z, 5); const f32 *r = ao_rot[h & 7];
    V3 tt = vadd(vmul(t, r[0]), vmul(bt, r[1])), bb = vcross(n, tt);
    V3 o = vadd(p, vmul(n, 4.0f)); int i, hits = 0, step = 32 / b->rays;
    for (i = 0; i < b->rays; i++) {
        const f32 *q = ao_dirs[(i * step + (h >> 3) % step) & 31];
        V3 d = vadd(vadd(vmul(tt, q[0]), vmul(bb, q[1])), vmul(n, q[2]));
        hits += ray_hit(b, o, d, b->radius);
    }
    f32 open = 1.0f - (f32)hits / b->rays, m = 1.0f - b->strength * (1.0f - open);
    return (u8)(m * 255 + 0.5f);
}

// ---- display list writer ----
typedef struct { u32 *dl; u32 ndl; SmVtx *vtx; SmSrc *src; u32 nv; int dry; Bvh *bvh; SmWave *wave; u32 nwave; GV batch[BATCH]; int nb; u8 tris[BATCH * 4][3]; int nt; } Writer;
static void put(Writer *w, u32 a, u32 b) { if (!w->dry) { w->dl[w->ndl * 2] = a; w->dl[w->ndl * 2 + 1] = b; } w->ndl++; }
static void flush(Writer *w) {
    int i;
    if (w->nt == 0) { w->nb = 0; return; }
    if (!w->dry) {
        for (i = 0; i < w->nb; i++) {
            SmVtx *v = &w->vtx[w->nv + i]; GV *g = &w->batch[i];
            v->ob[0] = g->pos[0]; v->ob[1] = g->pos[1]; v->ob[2] = g->pos[2]; v->flag = 0;
            v->tc[0] = g->tc[0]; v->tc[1] = g->tc[1]; v->cn[0] = v->cn[1] = v->cn[2] = v->cn[3] = 0xFF;
            w->src[w->nv + i] = g->src; w->src[w->nv + i].shade = ao_shade(w->bvh, v3(g->pos[0], g->pos[1], g->pos[2]), g->n);
        }
    }
    for (i = 0; i < w->nb; i++) if (w->batch[i].wave) {
        if (!w->dry) { SmWave *wv = &w->wave[w->nwave]; wv->idx = w->nv + i; wv->y = w->batch[i].pos[1]; wv->amount = w->batch[i].wave; wv->pad = 0; }
        w->nwave++;
    }
    put(w, (0x01u << 24) | ((u32)w->nb << 12) | ((u32)w->nb << 1), w->dry ? 0 : sm_phys(&w->vtx[w->nv]));
    w->nv += w->nb;
    for (i = 0; i < w->nt; i += 2) {
        u32 t0 = ((u32)w->tris[i][0] * 2 << 16) | ((u32)w->tris[i][1] * 2 << 8) | ((u32)w->tris[i][2] * 2);
        if (i + 1 < w->nt) put(w, (0x06u << 24) | t0, ((u32)w->tris[i + 1][0] * 2 << 16) | ((u32)w->tris[i + 1][1] * 2 << 8) | ((u32)w->tris[i + 1][2] * 2));
        else put(w, (0x05u << 24) | t0, 0);
    }
    w->nb = 0; w->nt = 0;
}
static int gv_eq(const GV *a, const GV *b) {
    return a->pos[0] == b->pos[0] && a->pos[1] == b->pos[1] && a->pos[2] == b->pos[2] && a->tc[0] == b->tc[0] && a->tc[1] == b->tc[1] &&
           a->src.a == b->src.a && a->src.b == b->src.b && a->src.c == b->src.c && a->src.wb == b->src.wb && a->src.wc == b->src.wc && a->wave == b->wave;
}
static void add_tri(Writer *w, const GV *g0, const GV *g1, const GV *g2) {
    const GV *g[3] = { g0, g1, g2 }; int slot[3], k, need = 0, i;
    if (g0->pos[0] == g1->pos[0] && g0->pos[1] == g1->pos[1] && g0->pos[2] == g1->pos[2]) return; // collapsed by rounding
    if (g1->pos[0] == g2->pos[0] && g1->pos[1] == g2->pos[1] && g1->pos[2] == g2->pos[2]) return;
    if (g0->pos[0] == g2->pos[0] && g0->pos[1] == g2->pos[1] && g0->pos[2] == g2->pos[2]) return;
    for (k = 0; k < 3; k++) { slot[k] = -1; for (i = 0; i < w->nb; i++) if (gv_eq(&w->batch[i], g[k])) { slot[k] = i; break; } if (slot[k] < 0) need++; }
    if (w->nb + need > BATCH || w->nt >= BATCH * 4) { flush(w); for (k = 0; k < 3; k++) slot[k] = -1; }
    for (k = 0; k < 3; k++) {
        if (slot[k] < 0) { for (i = 0; i < w->nb; i++) if (gv_eq(&w->batch[i], g[k])) { slot[k] = i; break; } }
        if (slot[k] < 0) { w->batch[w->nb] = *g[k]; slot[k] = w->nb++; }
    }
    w->tris[w->nt][0] = slot[0]; w->tris[w->nt][1] = slot[1]; w->tris[w->nt][2] = slot[2]; w->nt++;
}

// Re-emits block bi's DL: geometry runs replaced by the generated triangles, everything else copied.
static void emit_block(Mesh *m, const SmBlock *b, int bi, int face0, Writer *w, FaceOut *fo) {
    const u32 *dl = b->dl; int i, fi = face0;
    for (i = 0;; i++) {
        u32 w0 = dl[i * 2], w1 = dl[i * 2 + 1], op = w0 >> 24;
        if (op == 0x01) continue;              // our own loads replace these
        if (op == 0x03) continue;              // G_CULLDL refers to the old vertex cache
        if (op == 0x05 || op == 0x06 || op == 0x07) {
            int nt = op == 0x05 ? 1 : 2, t;
            for (t = 0; t < nt; t++, fi++) {
                int j; face_out(m, b, &m->f[fi], fo);
                for (j = 0; j < fo->nt; j++) add_tri(w, &fo->v[fo->t[j][0]], &fo->v[fo->t[j][1]], &fo->v[fo->t[j][2]]);
            }
            // end of a geometry run: next command isn't geometry
            { u32 nop = dl[(i + 1) * 2] >> 24; if (nop != 0x01 && nop != 0x05 && nop != 0x06 && nop != 0x07 && nop != 0x03) flush(w); }
            continue;
        }
        flush(w);
        put(w, w0, w1);
        if (op == 0xDF) break;
    }
    (void)bi;
}

u32 sm_build(SmBlock *blocks, int nblocks, const SmParams *p, void *pool_mem, u32 pool_size) {
    Pool pool; Mesh M; Mesh *m = &M; int bi, i, k;
    pool.lo = (u8 *)pool_mem; pool.hi = (u8 *)pool_mem + pool_size; pool.fail = 0;
    zero(m, sizeof(*m)); m->p = p;
    for (bi = 0; bi < nblocks; bi++) { blocks[bi].new_dl = 0; blocks[bi].new_vtx = 0; blocks[bi].src = 0; blocks[bi].new_count = 0; blocks[bi].wave = 0; blocks[bi].wave_count = 0; }

    // 1. count triangles
    int *face0 = alloc_hi(&pool, sizeof(int) * (nblocks + 1)); u8 *ok = alloc_hi(&pool, nblocks + 1);
    int *maxidx = alloc_hi(&pool, sizeof(int) * (nblocks + 1));
    if (pool.fail) return 0;
    int nf = 0;
    for (bi = 0; bi < nblocks; bi++) {
        WalkCtx w; zero(&w, sizeof(w)); w.count_only = 1; w.maxidx = -1;
        ok[bi] = (u8)walk_dl(blocks[bi].dl, &w);
        face0[bi] = nf; maxidx[bi] = w.maxidx;
        if (ok[bi]) nf += w.nt;
    }
    face0[nblocks] = nf;
    if (nf == 0) return 0;
    m->f = alloc_hi(&pool, sizeof(Face) * nf); m->fn = alloc_hi(&pool, sizeof(V3) * nf);
    if (pool.fail) return 0;
    for (bi = 0; bi < nblocks; bi++) if (ok[bi]) {
        WalkCtx w; zero(&w, sizeof(w)); w.out = &m->f[face0[bi]]; w.block = bi; w.maxidx = -1;
        walk_dl(blocks[bi].dl, &w);
    }
    m->nf = nf;

    // 2. weld vertices by position (within a group)
    u32 hsz = 1; while (hsz < (u32)nf * 4) hsz <<= 1;
    int *wh = alloc_hi(&pool, sizeof(int) * hsz); m->wpos = alloc_hi(&pool, sizeof(V3) * nf * 3);
    s16 (*wkey)[4] = alloc_hi(&pool, sizeof(s16) * 4 * nf * 3);
    if (pool.fail) return 0;
    for (i = 0; i < (int)hsz; i++) wh[i] = -1;
    for (i = 0; i < nf; i++) {
        Face *f = &m->f[i]; const SmBlock *b = &blocks[f->block];
        for (k = 0; k < 3; k++) {
            const SmVtx *v = &b->vtx[f->c[k]]; u32 h = hash3(v->ob[0], v->ob[1], v->ob[2], 0) & (hsz - 1);
            for (;;) {
                int id = wh[h];
                if (id < 0) { id = m->nw++; wh[h] = id; wkey[id][0] = v->ob[0]; wkey[id][1] = v->ob[1]; wkey[id][2] = v->ob[2]; wkey[id][3] = 0; m->wpos[id] = v3(v->ob[0], v->ob[1], v->ob[2]); f->w[k] = id; break; }
                if (wkey[id][0] == v->ob[0] && wkey[id][1] == v->ob[1] && wkey[id][2] == v->ob[2] ) { f->w[k] = id; break; }
                h = (h + 1) & (hsz - 1);
            }
        }
    }

    // 3. face normals
    for (i = 0; i < nf; i++) {
        Face *f = &m->f[i]; V3 n = vcross(vsub(m->wpos[f->w[1]], m->wpos[f->w[0]]), vsub(m->wpos[f->w[2]], m->wpos[f->w[0]]));
        f32 l = vlen(n);
        f->degenerate = (l < 1e-3f) || f->w[0] == f->w[1] || f->w[1] == f->w[2] || f->w[0] == f->w[2];
        m->fn[i] = f->degenerate ? v3(0, 0, 0) : vmul(n, 1.0f / l);
    }

    // 4. edges
    int *eh = alloc_hi(&pool, sizeof(int) * hsz); m->e = alloc_hi(&pool, sizeof(Edge) * nf * 3);
    if (pool.fail) return 0;
    for (i = 0; i < (int)hsz; i++) eh[i] = -1;
    for (i = 0; i < nf; i++) {
        Face *f = &m->f[i];
        for (k = 0; k < 3; k++) {
            int a = f->w[k], b = f->w[(k + 1) % 3], lo = a < b ? a : b, hi = a < b ? b : a; u8 dir = a < b;
            u32 h = hash3(lo, hi, 7, 11) & (hsz - 1);
            for (;;) {
                int id = eh[h];
                if (id < 0) { id = m->ne++; eh[h] = id; Edge *e = &m->e[id]; zero(e, sizeof(*e)); e->wa = lo; e->wb = hi; e->f[0] = i; e->f[1] = -1; e->cnt = 1; e->dir0 = dir; f->e[k] = id; break; }
                if (m->e[id].wa == lo && m->e[id].wb == hi) {
                    Edge *e = &m->e[id];
                    if (e->cnt == 1) { e->f[1] = i; if (dir == e->dir0) e->bad = 1; }
                    e->cnt = e->cnt < 255 ? e->cnt + 1 : 255; f->e[k] = id; break;
                }
                h = (h + 1) & (hsz - 1);
            }
            f->dir[k] = dir;
        }
    }

    // 5. smooth edges and fans (groups of face corners around a vertex that are smoothed together)
    m->fan = alloc_hi(&pool, sizeof(int) * nf * 3); m->fann = alloc_hi(&pool, sizeof(V3) * nf * 3);
    if (pool.fail) return 0;
    for (i = 0; i < nf * 3; i++) { m->fan[i] = i; m->fann[i] = v3(0, 0, 0); }
    for (i = 0; i < m->ne; i++) {
        Edge *e = &m->e[i];
        if (e->cnt != 2 || e->bad || m->f[e->f[0]].degenerate || m->f[e->f[1]].degenerate) continue;
        if (blocks[m->f[e->f[0]].block].group != blocks[m->f[e->f[1]].block].group) continue;
        if (vdot(m->fn[e->f[0]], m->fn[e->f[1]]) < p->crease_cos) continue;
        e->smooth = 1;
        for (k = 0; k < 3; k++) {
            if (m->f[e->f[0]].w[k] == e->wa) { int j; for (j = 0; j < 3; j++) if (m->f[e->f[1]].w[j] == e->wa) uf_union(m->fan, e->f[0] * 3 + k, e->f[1] * 3 + j); }
            if (m->f[e->f[0]].w[k] == e->wb) { int j; for (j = 0; j < 3; j++) if (m->f[e->f[1]].w[j] == e->wb) uf_union(m->fan, e->f[0] * 3 + k, e->f[1] * 3 + j); }
        }
    }
    for (i = 0; i < nf; i++) {
        Face *f = &m->f[i]; if (f->degenerate) continue;
        for (k = 0; k < 3; k++) {
            V3 a = vnorm(vsub(m->wpos[f->w[(k + 1) % 3]], m->wpos[f->w[k]])), b = vnorm(vsub(m->wpos[f->w[(k + 2) % 3]], m->wpos[f->w[k]]));
            f32 ang = sm_acos(vdot(a, b)); int r = uf_find(m->fan, i * 3 + k);
            m->fann[r] = vadd(m->fann[r], vmul(m->fn[i], ang));
        }
    }
    for (i = 0; i < nf * 3; i++) if (m->fan[i] == i) m->fann[i] = vnorm(m->fann[i]);

    // 5b. moving water: flat, level faces of the see-through passes, grouped into bodies of water
    m->wbound = alloc_hi(&pool, m->nw + 8);
    if (pool.fail) return 0;
    zero(m->wbound, m->nw);
    int maxwn = 4;
    if (p->water) {
        int *wp = alloc_hi(&pool, sizeof(int) * (nf + 1)); f32 *wlen = alloc_hi(&pool, sizeof(f32) * (nf + 1)); int *wcnt = alloc_hi(&pool, sizeof(int) * (nf + 1));
        if (pool.fail) return 0;
        for (i = 0; i < nf; i++) {
            Face *f = &m->f[i]; f32 ny = m->fn[i].y;
            f->water = !f->degenerate && blocks[f->block].group != 0 && (ny > 0.97f || ny < -0.97f) &&
                m->wpos[f->w[0]].y == m->wpos[f->w[1]].y && m->wpos[f->w[1]].y == m->wpos[f->w[2]].y;   // water is exactly level
            if (f->water) {
                // ...and see-through by a fixed amount (the DK Isles sea is 191; 0 where it fades at the shore).
                // Ground layers that blend fully solid with fully clear (Japes' paths into grass) aren't water.
                const SmVtx *bv = blocks[f->block].vtx; int amax = 0;
                for (k = 0; k < 3; k++) { int al = bv[f->c[k]].cn[3]; if (al > amax) amax = al; }
                if (amax < 64 || amax > 250) f->water = 0;
            }
            wp[i] = i; wlen[i] = 0; wcnt[i] = 0;
        }
        for (i = 0; i < m->ne; i++) {
            Edge *e = &m->e[i];
            if (e->cnt == 2 && m->f[e->f[0]].water && m->f[e->f[1]].water && blocks[m->f[e->f[0]].block].group == blocks[m->f[e->f[1]].block].group) uf_union(wp, e->f[0], e->f[1]);
        }
        for (i = 0; i < nf; i++) {
            Face *f = &m->f[i]; if (!f->water) continue;
            int r = uf_find(wp, i); wcnt[r]++;
            for (k = 0; k < 3; k++) { f32 l = vlen(vsub(m->wpos[f->w[(k + 1) % 3]], m->wpos[f->w[k]])); if (l > wlen[r]) wlen[r] = l; }
        }
        for (i = 0; i < nf; i++) {
            Face *f = &m->f[i]; if (!f->water) continue;
            int r = uf_find(wp, i), N = (int)(wlen[r] / p->water_spacing + 0.999f);
            if (N > WATER_MAXN) N = WATER_MAXN;
            while (N > 1 && N * N * wcnt[r] > p->water_budget) N--;
            if (N <= 1) { f->water = 0; continue; }
            f->wn = (u16)N; if (N > maxwn) maxwn = N;
        }
        for (i = 0; i < m->ne; i++) {
            Edge *e = &m->e[i]; int fa = e->f[0], fb = e->f[1];
            int wa = m->f[fa].water, wb = (fb >= 0) && m->f[fb].water;
            int open = e->cnt == 2 && wa && wb && m->f[fa].wn == m->f[fb].wn;
            if ((wa || wb) && !open) { m->wbound[e->wa] = 1; m->wbound[e->wb] = 1; }
            if (e->cnt > 2) { m->wbound[e->wa] = 1; m->wbound[e->wb] = 1; }
        }
    }

    // 6. edge curves. Vertices on open or tangled edges are pinned: edges touching them stay straight.
    u8 *pinned = alloc_hi(&pool, m->nw + 8);
    if (pool.fail) return 0;
    zero(pinned, m->nw);
    for (i = 0; i < m->ne; i++) { Edge *e = &m->e[i]; if (e->cnt != 2 || e->bad) { pinned[e->wa] = 1; pinned[e->wb] = 1; } }
    for (i = 0; i < m->ne; i++) {
        Edge *e = &m->e[i]; e->o1 = e->o2 = v3(0, 0, 0);
        if (!e->smooth) continue;
        if (pinned[e->wa] || pinned[e->wb]) continue;
        if (m->f[e->f[0]].water || m->f[e->f[1]].water) continue;
        f32 s = p->strength * floor_factor(p, m->fn[e->f[0]].y, m->fn[e->f[1]].y);
        if (s <= 0) continue;
        Face *f = &m->f[e->f[0]]; V3 N0 = v3(0, 0, 0), N1 = v3(0, 0, 0);
        for (k = 0; k < 3; k++) {
            if (f->w[k] == e->wa) N0 = m->fann[uf_find(m->fan, e->f[0] * 3 + k)];
            if (f->w[k] == e->wb) N1 = m->fann[uf_find(m->fan, e->f[0] * 3 + k)];
        }
        V3 A = m->wpos[e->wa], B = m->wpos[e->wb];
        f32 w01 = vdot(vsub(B, A), N0), w10 = vdot(vsub(A, B), N1);
        // fan normals that disagree with the faces they belong to give wild curves: skip
        if (vdot(N0, m->fn[e->f[0]]) < 0.6f || vdot(N0, m->fn[e->f[1]]) < 0.6f || vdot(N1, m->fn[e->f[0]]) < 0.6f || vdot(N1, m->fn[e->f[1]]) < 0.6f) continue;
        e->o1 = vmul(N0, -w01 * s / 3.0f); e->o2 = vmul(N1, -w10 * s / 3.0f);
        { f32 lim = vlen(vsub(B, A)) * 0.12f, l1 = vlen(e->o1), l2 = vlen(e->o2);
          if (l1 > lim) e->o1 = vmul(e->o1, lim / l1);
          if (l2 > lim) e->o2 = vmul(e->o2, lim / l2); }
        V3 mid = vmul(vadd(e->o1, e->o2), 3.0f / 8.0f);
        if (vlen(mid) < 0.75f) { e->o1 = e->o2 = v3(0, 0, 0); continue; }
        e->curved = 1;
    }
    for (i = 0; i < nf; i++) { Face *f = &m->f[i]; if (f->degenerate || f->water) continue; for (k = 0; k < 3; k++) if (m->e[f->e[k]].curved) f->curved = 1; }
    for (i = 0; i < nf; i++) { Face *f = &m->f[i]; if (f->curved) for (k = 0; k < 3; k++) m->e[f->e[k]].split = 1; }

    // 7. soft shadows: a BVH over the solid (first pass) triangles
    Bvh bvh, *bvhp = 0;
    if (p->ao_strength > 0 && p->ao_rays > 0) {
        int nt = 0;
        for (i = 0; i < nf; i++) if (!m->f[i].degenerate && blocks[m->f[i].block].group == 0) nt++;
        bvh.nt = nt; bvh.radius = p->ao_radius; bvh.rays = p->ao_rays > 32 ? 32 : p->ao_rays; bvh.strength = p->ao_strength;
        bvh.tri = alloc_hi(&pool, sizeof(int) * (nt + 1)); bvh.p0 = alloc_hi(&pool, sizeof(V3) * (nf + 1));
        bvh.e1 = alloc_hi(&pool, sizeof(V3) * (nf + 1)); bvh.e2 = alloc_hi(&pool, sizeof(V3) * (nf + 1));
        bvh.nodes = alloc_hi(&pool, sizeof(BNode) * (2 * nt + 2));
        if (pool.fail) return 0;
        for (i = 0, k = 0; i < nf; i++) {
            Face *f = &m->f[i];
            bvh.p0[i] = m->wpos[f->w[0]]; bvh.e1[i] = vsub(m->wpos[f->w[1]], m->wpos[f->w[0]]); bvh.e2[i] = vsub(m->wpos[f->w[2]], m->wpos[f->w[0]]);
            if (!f->degenerate && blocks[f->block].group == 0) bvh.tri[k++] = i;
        }
        bvh.cache = alloc_hi(&pool, sizeof(AoCache) * AO_CACHE); bvh.ncache = 0;
        if (pool.fail) return 0;
        zero(bvh.cache, sizeof(AoCache) * AO_CACHE);
        if (nt > 0) { bvh_build(&bvh); bvhp = &bvh; }
    }

    // 8. write each block: a dry run to size it, then for real
    FaceOut *fo = alloc_hi(&pool, sizeof(FaceOut)); Writer *w = alloc_hi(&pool, sizeof(Writer));
    if (pool.fail) return 0;
    fo->cap = (maxwn + 1) * (maxwn + 2) / 2 + 8; fo->tcap = maxwn * maxwn + 8;
    fo->v = alloc_hi(&pool, sizeof(GV) * fo->cap); fo->t = alloc_hi(&pool, sizeof(u16) * 3 * fo->tcap); fo->idx = alloc_hi(&pool, sizeof(int) * (maxwn + 1) * (maxwn + 1));
    if (pool.fail) return 0;
    for (bi = 0; bi < nblocks; bi++) {
        if (!ok[bi] || face0[bi] == face0[bi + 1]) continue;
        zero(w, sizeof(*w)); w->dry = 1; emit_block(m, &blocks[bi], bi, face0[bi], w, fo);
        u32 ndl = w->ndl, nv = w->nv, nwave = w->nwave;
        u32 *dl = alloc_lo(&pool, ndl * 8); SmVtx *vt = alloc_lo(&pool, nv * sizeof(SmVtx) + 8); SmSrc *sr = alloc_lo(&pool, nv * sizeof(SmSrc) + 8);
        SmWave *wv = nwave ? alloc_lo(&pool, nwave * sizeof(SmWave) + 8) : 0;
        if (pool.fail) break;
        zero(w, sizeof(*w)); w->dl = dl; w->vtx = vt; w->src = sr; w->bvh = bvhp; w->wave = wv; emit_block(m, &blocks[bi], bi, face0[bi], w, fo);
        blocks[bi].new_dl = dl; blocks[bi].new_vtx = vt; blocks[bi].src = sr; blocks[bi].new_count = nv; blocks[bi].wave = wv; blocks[bi].wave_count = nwave;
        sm_update_colors(&blocks[bi], blocks[bi].vtx);
    }
    if (pool.fail) {
        for (bi = 0; bi < nblocks; bi++) { blocks[bi].new_dl = 0; blocks[bi].new_vtx = 0; blocks[bi].src = 0; blocks[bi].new_count = 0; blocks[bi].wave = 0; blocks[bi].wave_count = 0; }
        return 0;
    }
    return (u32)(pool.lo - (u8 *)pool_mem);
}

void sm_update_colors(const SmBlock *b, const SmVtx *lit) {
    u32 i; int k;
    if (!b->new_vtx) return;
    for (i = 0; i < b->new_count; i++) {
        const SmSrc *s = &b->src[i]; SmVtx *v = &b->new_vtx[i];
        const u8 *ca = lit[s->a].cn;
        if (s->wb == 0 && s->wc == 0) { v->cn[0] = ca[0]; v->cn[1] = ca[1]; v->cn[2] = ca[2]; v->cn[3] = ca[3]; }
        else {
            const u8 *cb = lit[s->b].cn, *cc = lit[s->c].cn; u32 wa = 255 - s->wb - s->wc;
            for (k = 0; k < 4; k++) v->cn[k] = (u8)((ca[k] * wa + cb[k] * s->wb + cc[k] * s->wc + 127) / 255);
        }
        if (s->shade != 255) for (k = 0; k < 3; k++) v->cn[k] = (u8)((v->cn[k] * (u32)s->shade + 127) / 255);
    }
}

// Water: two crossing swells (long, slow; and shorter, quicker), with the crests a little brighter.
static f32 sm_sin(f32 x) {
    x = x * 0.15915494f; x -= (f32)(int)(x + (x < 0 ? -0.5f : 0.5f)); // -0.5..0.5 turns
    x *= 6.2831853f;
    f32 x2 = x * x;
    return x * (1.0f - x2 * (0.16666667f - x2 * (0.0083333f - x2 * 0.000198f)));
}

void sm_animate_water(const SmBlock *b, f32 t) {
    u32 i; int k;
    if (!b->wave || !b->new_vtx) return;
    for (i = 0; i < b->wave_count; i++) {
        const SmWave *wv = &b->wave[i]; SmVtx *v = &b->new_vtx[wv->idx];
        f32 x = v->ob[0], z = v->ob[2];
        f32 h = 0.62f * sm_sin(x * 0.0061f + z * 0.0037f + t * 1.05f) + 0.38f * sm_sin(x * -0.0043f + z * 0.0079f + t * 1.63f);
        f32 amt = wv->amount * (1.0f / 255.0f);
        v->ob[1] = (s16)(wv->y + (int)(h * 9.0f * amt + (h > 0 ? 0.5f : -0.5f)));
        f32 lift = 1.0f + 0.28f * h * amt;
        for (k = 0; k < 3; k++) { f32 c = v->cn[k] * lift; v->cn[k] = (u8)(c > 255 ? 255 : (c < 0 ? 0 : c)); }
    }
}
