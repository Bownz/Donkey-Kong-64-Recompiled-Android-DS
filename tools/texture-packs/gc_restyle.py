#!/usr/bin/env python3
"""
Restyle a DK64 texture pack towards a cleaner, GameCube-era look, to sit better next to HD Kong
models (such as SiliKong).

What it does to each texture:
  1. Cleans up the N64 look: smooths dithering and colour banding while keeping edges.
  2. Upscales (2x by default). With an AI upscaler (Real-ESRGAN, see below) this is where most
     of the improvement comes from; without one it uses a careful Lanczos resize.
  3. Grades it: a little more contrast and colour, cleaner shading (the N64's 3-point filtering
     and fog left most textures flat and muddy).
  4. Sharpens fine detail a touch.
Tiling textures stay seamless (edges are processed as wrapped), cut-outs (leaves, fences, hair)
keep clean edges, and tiny textures (text, icons) are only resized, not repainted.

Use it on a pack you've made yourself from your own game (make_stock_rtz.py) or on any pack you
have, as an .rtz, .zip or folder; it writes a new .rtz and leaves the input alone:

    python gc_restyle.py dk64-stock.rtz dk64-gc.rtz
    python gc_restyle.py dk64-stock.rtz dk64-gc.rtz --upscaler path/to/realesrgan-ncnn-vulkan
    python gc_restyle.py dk64-stock.rtz test.rtz --preview 24      # try settings on 24 textures

Options worth playing with: --strength (0 to 1, how far from the original; default 0.6),
--scale (1, 2 or 4), --max-size (keep phones happy: 1024 by default), --model (Real-ESRGAN).

The AI upscaler is optional but recommended (needs any recent GPU on Windows, Linux or macOS):
download realesrgan-ncnn-vulkan from https://github.com/xinntao/Real-ESRGAN/releases, unzip it,
and pass its program with --upscaler. The default model, realesr-animevideov3, suits DK64's
cartoon art; realesrgan-x4plus-anime is softer, realesrgan-x4plus more detailed.

Needs Python 3.8+ with:  pip install opencv-python numpy

The result is still made from the game's own art: keep it for yourself, don't share or upload it.
"""

import argparse
import concurrent.futures as futures
import json
import os
import random
import shutil
import subprocess
import sys
import tempfile
import zipfile

try:
    import cv2
    import numpy as np
except ImportError:
    sys.exit("This needs OpenCV and NumPy:  pip install opencv-python numpy")


# ----------------------------------------------------------------------------------------------
# Reading and writing packs

def open_pack(path, work):
    """Unpacks an .rtz / .zip, or uses a folder; returns the folder with rt64.json."""
    if os.path.isdir(path):
        root = path
    else:
        root = os.path.join(work, "in")
        with zipfile.ZipFile(path) as z:
            for name in z.namelist():
                # Stay inside the folder (no absolute or .. paths from a pack).
                target = os.path.abspath(os.path.join(root, name))
                if not target.startswith(os.path.abspath(root) + os.sep):
                    continue
                if name.endswith("/"):
                    continue
                os.makedirs(os.path.dirname(target), exist_ok=True)
                with z.open(name) as src, open(target, "wb") as dst:
                    shutil.copyfileobj(src, dst)
    for dirpath, _, files in os.walk(root):
        if "rt64.json" in files:
            return dirpath
    sys.exit(f"No rt64.json found in {path}: is it an RT64 texture pack?")


def write_pack(folder, out):
    with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_STORED) as z:
        for dirpath, _, files in os.walk(folder):
            for name in files:
                full = os.path.join(dirpath, name)
                z.write(full, os.path.relpath(full, folder).replace(os.sep, "/"))


def read_rgba(path):
    data = np.fromfile(path, dtype=np.uint8)
    img = cv2.imdecode(data, cv2.IMREAD_UNCHANGED)
    if img is None:
        return None
    if img.ndim == 2:
        img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGRA)
    elif img.shape[2] == 3:
        img = cv2.cvtColor(img, cv2.COLOR_BGR2BGRA)
    if img.dtype != np.uint8:
        img = (img / 257).astype(np.uint8)
    return img


def write_png(path, img):
    ok, buf = cv2.imencode(".png", img, [cv2.IMWRITE_PNG_COMPRESSION, 3])
    if ok:
        buf.tofile(path)


# ----------------------------------------------------------------------------------------------
# The look

def bleed_colour(bgr, alpha):
    """Fills fully transparent pixels with nearby colours, so filters and upscaling don't pull
    dark or wrong colours in around cut-out edges."""
    mask = (alpha == 0)
    if not mask.any() or mask.all():
        return bgr
    out = bgr.copy()
    filled = ~mask
    for _ in range(8):
        grown = cv2.dilate(out, np.ones((3, 3), np.uint8))
        grown_mask = cv2.dilate(filled.astype(np.uint8), np.ones((3, 3), np.uint8)).astype(bool)
        new = grown_mask & ~filled
        if not new.any():
            break
        # Average of filled neighbours: blur the filled colours and normalise by the coverage.
        cov = cv2.blur(filled.astype(np.float32), (3, 3))
        avg = cv2.blur(out.astype(np.float32) * filled[..., None], (3, 3)) / np.maximum(cov[..., None], 1e-6)
        out[new] = np.clip(avg[new], 0, 255).astype(np.uint8)
        filled |= new
    return out


def is_cutout(alpha):
    """Alpha that's (almost) only fully on or off: leaves, fences, hair."""
    hard = np.count_nonzero((alpha < 8) | (alpha > 247))
    return hard >= 0.97 * alpha.size and np.count_nonzero(alpha < 8) > 0


def make_grade_lut(strength):
    """Lightness S-curve for LAB L: a little more contrast, lifted shadows kept soft."""
    x = np.arange(256, dtype=np.float32) / 255.0
    s = 0.18 * strength
    curve = x + s * np.sin((x - 0.5) * np.pi) * 0.5 * (1.0 - np.abs(2 * x - 1) ** 3)
    curve = 0.02 * strength + curve * (1.0 - 0.03 * strength)   # shadows not crushed
    return np.clip(curve * 255.0, 0, 255).astype(np.uint8)


def grade(bgr, strength, lut):
    lab = cv2.cvtColor(bgr, cv2.COLOR_BGR2LAB)
    l, a, b = cv2.split(lab)
    l = cv2.LUT(l, lut)
    chroma = 1.0 + 0.22 * strength
    a = cv2.addWeighted(a, chroma, np.full_like(a, 128), 1.0 - chroma, 0)
    b = cv2.addWeighted(b, chroma, np.full_like(b, 128), 1.0 - chroma, 0)
    return cv2.cvtColor(cv2.merge((l, a, b)), cv2.COLOR_LAB2BGR)


def clean_n64(bgr, strength):
    """Smooths N64 dithering / banding, keeping edges."""
    if strength <= 0:
        return bgr
    sigma = 12 + 30 * strength
    return cv2.bilateralFilter(bgr, 5, sigma, 3)


def sharpen(bgr, strength, scale):
    if strength <= 0:
        return bgr
    radius = 0.8 + 0.4 * scale
    blur = cv2.GaussianBlur(bgr, (0, 0), radius)
    amount = 0.35 * strength
    return cv2.addWeighted(bgr, 1 + amount, blur, -amount, 0)


def resize(img, scale, interp):
    if scale == 1:
        return img
    return cv2.resize(img, (img.shape[1] * scale, img.shape[0] * scale), interpolation=interp)


# ----------------------------------------------------------------------------------------------
# Per texture

class Settings:
    def __init__(self, args):
        self.strength = max(0.0, min(1.0, args.strength))
        self.scale = args.scale
        self.max_size = args.max_size
        self.small = args.small
        self.lut = make_grade_lut(self.strength)


def pad_amount(w, h):
    return max(2, min(16, min(w, h) // 4))


def prepare(img, s):
    """Step 1 (before upscaling): wrap-padded, colour-bled, cleaned RGB, plus the alpha."""
    h, w = img.shape[:2]
    bgr, alpha = img[..., :3], img[..., 3]
    bgr = bleed_colour(bgr, alpha)
    p = pad_amount(w, h)
    bgr = cv2.copyMakeBorder(bgr, p, p, p, p, cv2.BORDER_WRAP)
    alpha_p = cv2.copyMakeBorder(alpha, p, p, p, p, cv2.BORDER_WRAP)
    bgr = clean_n64(bgr, s.strength)
    return bgr, alpha_p, p


def finish(img, up_bgr, alpha_p, p, s, scale):
    """Steps 3-4 after upscaling, then crop the padding and put the alpha back."""
    h, w = img.shape[:2]
    out = grade(up_bgr, s.strength, s.lut)
    out = sharpen(out, s.strength, scale)
    pp = p * scale
    out = out[pp:pp + h * scale, pp:pp + w * scale]
    a = resize(alpha_p, scale, cv2.INTER_CUBIC)[pp:pp + h * scale, pp:pp + w * scale]
    if is_cutout(img[..., 3]):
        a = cv2.GaussianBlur(a, (0, 0), 0.6 * scale)
        _, a = cv2.threshold(a, 127, 255, cv2.THRESH_BINARY)
        a = cv2.GaussianBlur(a, (3, 3), 0) if scale > 1 else a
    result = np.dstack((out, a))
    # Keep within --max-size, by whole halvings (texture packs like power-of-two-ish steps).
    while max(result.shape[:2]) > s.max_size and min(result.shape[:2]) >= 2:
        result = cv2.resize(result, (result.shape[1] // 2, result.shape[0] // 2), interpolation=cv2.INTER_AREA)
    return result


def simple_scale(img, s):
    """Tiny textures (text, icons, gradients): resized only, kept crisp."""
    return resize(img, s.scale, cv2.INTER_NEAREST if max(img.shape[:2]) <= 8 else cv2.INTER_CUBIC)


# ----------------------------------------------------------------------------------------------
# AI upscaling (optional): Real-ESRGAN ncnn-vulkan, run on whole folders for speed

def ai_upscale_folder(exe, model, src, dst, scale):
    os.makedirs(dst, exist_ok=True)
    cmd = [exe, "-i", src, "-o", dst, "-s", str(scale), "-n", model, "-f", "png"]
    print("Upscaling with", os.path.basename(exe), model, "x%d" % scale, "...")
    r = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if r.returncode != 0:
        print(r.stdout[-2000:])
        sys.exit("The upscaler failed (see above). Check --upscaler and --model, or leave --upscaler out.")


# ----------------------------------------------------------------------------------------------

def main():
    parser = argparse.ArgumentParser(description="Restyle a DK64 texture pack towards a GameCube-era look.")
    parser.add_argument("input", help="texture pack: .rtz, .zip or folder")
    parser.add_argument("output", help="the .rtz to write")
    parser.add_argument("--strength", type=float, default=0.6, help="0 (barely changed) to 1 (strongest); default 0.6")
    parser.add_argument("--scale", type=int, choices=(1, 2, 4), default=2, help="upscale factor; default 2")
    parser.add_argument("--max-size", type=int, default=1024, help="largest side, in pixels; default 1024")
    parser.add_argument("--small", type=int, default=8, help="textures this small or smaller (largest side) are only resized; default 8")
    parser.add_argument("--upscaler", help="path to realesrgan-ncnn-vulkan (optional, recommended)")
    parser.add_argument("--model", default="realesr-animevideov3", help="Real-ESRGAN model; default realesr-animevideov3")
    parser.add_argument("--preview", type=int, default=0, help="only do this many random textures, and write a before/after sheet")
    parser.add_argument("--jobs", type=int, default=os.cpu_count() or 2, help="parallel jobs")
    args = parser.parse_args()

    s = Settings(args)
    out = args.output if args.output.lower().endswith(".rtz") else args.output + ".rtz"
    if args.upscaler and not shutil.which(args.upscaler) and not os.path.isfile(args.upscaler):
        sys.exit(f"Upscaler not found: {args.upscaler}")

    work = tempfile.mkdtemp(prefix="dk64-gc-")
    try:
        src_root = open_pack(args.input, work)
        with open(os.path.join(src_root, "rt64.json"), "r", encoding="utf-8") as f:
            db = json.load(f)

        dst_root = os.path.join(work, "out")
        # Everything that isn't a texture we restyle is copied as it is (rt64.json, extra files).
        shutil.copytree(src_root, dst_root)

        pngs = []
        dds = 0
        for t in db.get("textures", []):
            path = t.get("path", "")
            full = os.path.join(src_root, path)
            if path.lower().endswith(".png") and os.path.isfile(full):
                pngs.append(path)
            elif path.lower().endswith(".dds"):
                dds += 1
        if not pngs:
            # Packs listed by auto path: take every PNG in the folder.
            for dirpath, _, files in os.walk(src_root):
                for name in files:
                    if name.lower().endswith(".png"):
                        pngs.append(os.path.relpath(os.path.join(dirpath, name), src_root))
        if dds:
            print(f"Note: {dds} textures are DDS (compressed) and are copied unchanged; use the pack's PNG version to restyle them too.")
        if not pngs:
            sys.exit("No PNG textures in the pack.")

        if args.preview:
            random.seed(64)
            pngs = random.sample(pngs, min(args.preview, len(pngs)))
        print(f"{len(pngs)} textures, strength {s.strength}, x{s.scale}" + (" with AI upscaling" if args.upscaler else ""))

        # Step 1 for all.
        prep_dir = os.path.join(work, "prep")
        os.makedirs(prep_dir, exist_ok=True)
        jobs = {}

        def do_prepare(i, rel):
            img = read_rgba(os.path.join(src_root, rel))
            if img is None:
                return i, rel, None
            if max(img.shape[:2]) <= s.small:
                return i, rel, ("simple", img)
            bgr, alpha_p, p = prepare(img, s)
            write_png(os.path.join(prep_dir, f"{i:06d}.png"), bgr)
            return i, rel, ("full", img, alpha_p, p)

        with futures.ThreadPoolExecutor(args.jobs) as ex:
            for i, rel, info in ex.map(lambda a: do_prepare(*a), enumerate(pngs)):
                jobs[i] = (rel, info)

        # Step 2: upscale the prepared images.
        up_dir = os.path.join(work, "up")
        if args.upscaler and any(v[1] and v[1][0] == "full" for v in jobs.values()):
            ai_upscale_folder(args.upscaler, args.model, prep_dir, up_dir, s.scale)

        def do_finish(i):
            rel, info = jobs[i]
            if info is None:
                return rel, None
            if info[0] == "simple":
                result = simple_scale(info[1], s)
            else:
                _, img, alpha_p, p = info
                prep = cv2.imread(os.path.join(prep_dir, f"{i:06d}.png"), cv2.IMREAD_COLOR)
                up_path = os.path.join(up_dir, f"{i:06d}.png")
                if args.upscaler and os.path.isfile(up_path):
                    up = cv2.imread(up_path, cv2.IMREAD_COLOR)
                    want = (prep.shape[1] * s.scale, prep.shape[0] * s.scale)
                    if (up.shape[1], up.shape[0]) != want:
                        up = cv2.resize(up, want, interpolation=cv2.INTER_AREA)
                else:
                    up = resize(prep, s.scale, cv2.INTER_LANCZOS4)
                    if s.scale > 1:
                        # Lanczos alone looks soft and ringy: an edge-preserving pass cleans it.
                        up = cv2.edgePreservingFilter(up, flags=cv2.RECURS_FILTER, sigma_s=8 * s.scale, sigma_r=0.08 + 0.12 * s.strength)
                result = finish(img, up, alpha_p, p, s, s.scale)
            write_png(os.path.join(dst_root, rel), result)
            return rel, result

        done = 0
        results = {}
        with futures.ThreadPoolExecutor(args.jobs) as ex:
            for rel, result in ex.map(do_finish, sorted(jobs)):
                done += 1
                if args.preview and result is not None:
                    results[rel] = result
                if done % 200 == 0:
                    print(f"  {done}/{len(jobs)}")

        if args.preview:
            sheet = preview_sheet(src_root, results)
            sheet_path = os.path.splitext(out)[0] + "-preview.png"
            write_png(sheet_path, sheet)
            print("Before / after sheet:", sheet_path)

        write_pack(dst_root, out)
        print("Wrote", out, "- install it from Mods in the app (keep it to yourself).")
    finally:
        shutil.rmtree(work, ignore_errors=True)


def preview_sheet(src_root, results, cell=192):
    """Before (left, sharp pixels) and after (right), on a checkerboard so alpha shows."""
    rows = []
    for rel, after in results.items():
        before = read_rgba(os.path.join(src_root, rel))
        pair = []
        for img, interp in ((before, cv2.INTER_NEAREST), (after, cv2.INTER_AREA)):
            h, w = img.shape[:2]
            k = cell / max(h, w)
            img = cv2.resize(img, (max(1, int(w * k)), max(1, int(h * k))), interpolation=interp)
            canvas = np.zeros((cell, cell, 3), np.uint8)
            yy, xx = np.mgrid[0:cell, 0:cell]
            canvas[((yy // 12 + xx // 12) % 2) == 0] = (70, 70, 70)
            canvas[((yy // 12 + xx // 12) % 2) == 1] = (100, 100, 100)
            oy, ox = (cell - img.shape[0]) // 2, (cell - img.shape[1]) // 2
            region = canvas[oy:oy + img.shape[0], ox:ox + img.shape[1]].astype(np.float32)
            a = img[..., 3:4].astype(np.float32) / 255.0
            region = img[..., :3].astype(np.float32) * a + region * (1 - a)
            canvas[oy:oy + img.shape[0], ox:ox + img.shape[1]] = region.astype(np.uint8)
            pair.append(canvas)
        rows.append(np.hstack((pair[0], np.full((cell, 6, 3), 30, np.uint8), pair[1])))
    gap = np.full((6, rows[0].shape[1], 3), 30, np.uint8)
    # Two columns of pairs.
    half = (len(rows) + 1) // 2
    col1 = np.vstack([x for r in rows[:half] for x in (r, gap)])
    col2 = np.vstack([x for r in rows[half:] for x in (r, gap)]) if rows[half:] else np.zeros_like(col1)
    if col2.shape[0] < col1.shape[0]:
        col2 = np.vstack((col2, np.full((col1.shape[0] - col2.shape[0], col2.shape[1], 3), 30, np.uint8)))
    return np.hstack((col1, np.full((col1.shape[0], 18, 3), 30, np.uint8), col2))


if __name__ == "__main__":
    main()
