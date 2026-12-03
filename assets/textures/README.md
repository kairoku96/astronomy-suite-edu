# Planet texture assets

The renderer looks in this directory for equirectangular surface maps. Drop
files in with the naming convention below and they are picked up automatically
on the next launch — no code changes needed. Bodies without a map fall back to
their flat data-table color.

## Naming convention

```
<key>_diffuse.png|jpg     color/albedo map
<key>_normal.png|jpg      tangent-space normals   (GPU renderer)
<key>_specular.png|jpg    specular/gloss mask     (GPU renderer)
earth_night.jpg           city lights (emissive)
earth_clouds.jpg          cloud layer
earth_water.png           open water (white) and land (black), for the ocean glint
```

`<key>` is the lowercase body name:

`sun, mercury, venus, earth, mars, jupiter, saturn, uranus, neptune, pluto,
ceres, haumea, eris, moon`

Examples: `earth_diffuse.jpg`, `mars_diffuse.png`, `jupiter_diffuse.jpg`,
`moon_normal.jpg`. See `ATTRIBUTION.md` for where each map here comes from.

Maps must be equirectangular (2:1 longitude/latitude) projections. The
renderer aligns texture poles with each body's obliquity-tilted rotation axis
and spins them at the true sidereal rate.

## Recommended sources (public domain / free)

- NASA Visible Earth (Blue Marble): https://visibleearth.nasa.gov
- USGS Astrogeology planetary mosaics: https://astrogeology.usgs.gov
- Solar System Scope textures (CC BY 4.0): https://www.solarsystemscope.com/textures/
- JPL photojournal: https://photojournal.jpl.nasa.gov

The renderer keeps a 2K working copy of each map and loads the full resolution (up to
16K) only for close-ups, so 8K maps cost memory only while you are close to that body.
