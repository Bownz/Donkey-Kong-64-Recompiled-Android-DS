# Texture pack tools

Two scripts for making your own DK64 texture packs (`.rtz`, the format RT64 and the mod menu use).

They work on textures from **your own copy of the game**, which the app saves while you play.
None of the game's art is in this repository, and packs you make with these tools are for your
own use: don't share or upload them.

## 1. A pack of the game's own textures: `make_stock_rtz.py`

RT64 finds each replacement texture by a hash of the texture as the game loads it into the N64's
texture memory, so textures can't simply be pulled out of the ROM file. The app collects them
for you instead:

1. In the app: **Settings > Gameplay > Texture Packs > Dump Textures: On**.
2. Play through the levels and menus you want in the pack. Every texture shown is saved once to
   the `texture_dump` folder in the game's files (`<hash>.png`, with `rt64.json`). It picks up
   where it left off, so spread this over as many sessions as you like. Turn it off when done.
3. Copy `texture_dump` to your PC and run:

   ```
   python make_stock_rtz.py texture_dump dk64-stock.rtz
   ```

The result looks exactly like the original game. It's the base for repainting textures by hand
in an image editor (keep each file's name), or for the restyle script below.

## 2. A GameCube-era look: `gc_restyle.py`

Cleans up N64 dithering and colour banding, upscales, adds a little contrast and colour, and
sharpens, so the world sits better next to HD Kong models. Tiling textures stay seamless,
cut-outs (leaves, fences) keep clean edges, and tiny textures (text, icons) are only resized.

```
pip install opencv-python numpy
python gc_restyle.py dk64-stock.rtz dk64-gc.rtz --preview 24     # try it on 24 textures first
python gc_restyle.py dk64-stock.rtz dk64-gc.rtz                  # the whole pack
```

For a much better result, add an AI upscaler: download `realesrgan-ncnn-vulkan` from
https://github.com/xinntao/Real-ESRGAN/releases (Windows, Linux or macOS; any recent GPU), unzip
it, and add `--upscaler path/to/realesrgan-ncnn-vulkan`. The default model,
`realesr-animevideov3`, suits DK64's cartoon art (`--model realesrgan-x4plus-anime` is softer).

Options: `--strength 0..1` (default 0.6), `--scale 1|2|4` (default 2), `--max-size` (default
1024, which keeps phones happy; use 2048 on PC).

It works on any RT64 pack with PNG textures (`.rtz`, `.zip` or a folder), not only ones made
with step 1. DDS textures are copied unchanged.

## Installing a pack

In the app, open **Mods** and install the `.rtz` (or put it in the `mods` folder), then enable it.
Put it below the SiliKong models (or any other model mod) in the list if they overlap.
