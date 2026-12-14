# Detail patches

A patch is a crop of a body's maps, finer than its global maps, for one stretch of ground
that a close-up shows. The GPU renderer (`GLSphereRenderer`) draws a body with a patch only
where its own map would be magnified (a texel wider than a pixel) on that patch's ground, so
a patch is read from disk only for those close-ups. Inside the patch its maps replace the
global ones, easing back to them over the outer 4% of its width and height, so there is no
seam. (The CPU renderer doesn't use patches.)

Each patch is `<key>_<name>.patch`, with its maps beside it:

```
lon -114 -63                     # west and east edges: map longitude, degrees east (-180..180)
lat 69 78                        # south and north edges, degrees
normal moon_earthrise_normal.jpg # tangent-space normals, as <key>_normal.jpg
diffuse moon_earthrise_diffuse.jpg   # optional: albedo (sRGB), as <key>_diffuse.jpg
```

The maps are equirectangular over exactly those edges, north at the top.

## Patches here

- `moon_earthrise` — 114°W to 63°W, 69°N to 78°N: the ground `cinematics/earthrise.cine`
  looks across. Relief from LOLA LDEM_256 (118 m per pixel north-south; east-west, two
  columns averaged, about 60 m at 69°N), colour from the CGI Moon Kit's full-resolution LROC
  mosaic (400 m). Built by `python scripts/build_detail_patch.py earthrise -114 -63 69 78`.

To find the ground a shot needs, render it with `-Dsss.patchprobe`: each frame prints the
longitudes and latitudes where the Moon's own map is magnified.
