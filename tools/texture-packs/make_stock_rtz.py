#!/usr/bin/env python3
"""
Make a texture pack (.rtz) of DK64's own textures, from a texture dump.

The game can't be read straight from the ROM for this: RT64 (the renderer) finds a replacement
texture by a hash of the texture as the game loads it into the N64's texture memory (its format,
size, palette and layout as the game's display lists set them up), so the textures and their
hashes are collected while the game runs:

  1. In the app: Settings > Gameplay > Texture Packs > Dump Textures: On.
  2. Play through the areas you want in the pack. Every texture shown is saved once, as
     <hash>.png, to the texture_dump folder in the game's files, with rt64.json listing them.
     (It carries on where it left off, so this can take as many sessions as you like.)
  3. Copy the texture_dump folder to your PC and run:

         python make_stock_rtz.py texture_dump dk64-stock.rtz

The pack looks exactly like the original game; it's the starting point for repainting textures
by hand, or for gc_restyle.py. It's made from your own copy of the game: keep it to yourself,
don't share or upload it.

Needs only Python 3.8 or later.
"""

import argparse
import json
import os
import sys
import zipfile


def main():
    parser = argparse.ArgumentParser(description="Pack a DK64 texture dump folder into an RT64 texture pack (.rtz).")
    parser.add_argument("dump", help="the texture_dump folder (with rt64.json)")
    parser.add_argument("output", help="the .rtz to write, e.g. dk64-stock.rtz")
    args = parser.parse_args()

    db_path = os.path.join(args.dump, "rt64.json")
    if not os.path.isfile(db_path):
        sys.exit(f"No rt64.json in {args.dump}: is this the texture_dump folder? (Turn on Dump Textures and play a little first.)")
    with open(db_path, "r", encoding="utf-8") as f:
        db = json.load(f)

    textures = db.get("textures", [])
    kept, missing = [], 0
    for t in textures:
        path = t.get("path", "")
        if path and os.path.isfile(os.path.join(args.dump, path)):
            kept.append(t)
        else:
            missing += 1
    if not kept:
        sys.exit("The dump has no textures yet.")
    db["textures"] = kept

    out = args.output if args.output.lower().endswith(".rtz") else args.output + ".rtz"
    # PNGs are already compressed: store them (packs load faster too).
    with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_STORED) as z:
        z.writestr("rt64.json", json.dumps(db, indent=2))
        for t in kept:
            z.write(os.path.join(args.dump, t["path"]), t["path"])

    print(f"{out}: {len(kept)} textures" + (f" ({missing} listed but missing, left out)" if missing else ""))
    print("Install it in the app from Mods (or drop it in the mods folder), and keep it to yourself.")


if __name__ == "__main__":
    main()
