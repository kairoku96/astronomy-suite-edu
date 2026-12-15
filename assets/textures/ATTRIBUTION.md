# Texture attribution

The `*_diffuse.jpg` equirectangular surface maps in this directory are from
**Solar System Scope** (https://www.solarsystemscope.com/textures/), sourced at
8K where available and downsampled to 4K (2K for venus/uranus/neptune, which have
no higher-res source), and are licensed under **Creative Commons Attribution 4.0
International (CC BY 4.0)** — https://creativecommons.org/licenses/by/4.0/

These maps are derived from NASA / public planetary imagery.

Files: sun, mercury, venus (atmosphere), earth (daymap, at 8192 × 4096), mars, jupiter,
saturn, uranus, neptune — each as `<key>_diffuse.jpg`. (The Sun's map is used only with
shading off; shaded, the photosphere is computed, see `src/SolarDisc.java`.)

Bodies without a map here (pluto, ceres, haumea, eris) fall back to their
flat data-table color.

## Measured maps (NASA and others; public domain unless noted)

`scripts/build_texture_assets.py` builds these from the downloads named below.

- `moon_diffuse.jpg` (8192 × 4096) — NASA Scientific Visualization Studio 4720, "CGI Moon
  Kit" (E. Wright): Lunar Reconnaissance Orbiter Camera (LROC) Wide Angle Camera colour
  mosaic, poles from LOLA. NASA/GSFC/Arizona State University.
  https://svs.gsfc.nasa.gov/4720
- `moon_normal.jpg` (5760 × 2880) — normals from the same kit's Lunar Orbiter Laser
  Altimeter (LOLA) elevation, 16 px/degree. NASA/GSFC.
- `mars_normal.jpg` (5760 × 2880) — normals from the Mars Global Surveyor MOLA Mission
  Experiment Gridded Data Record (MEGDR, megt90n000eb), 16 px/degree. NASA/JPL/GSFC,
  PDS Geosciences Node.
- `earth_night.jpg` (8192 × 4096) — NASA Earth Observatory, "Earth at Night" 2016 (Black
  Marble, Suomi NPP VIIRS day/night band; M. Román, NASA GSFC), with the map's blue backdrop
  taken out. https://earthobservatory.nasa.gov/features/NightLights
- `earth_water.png` and `earth_normal.jpg` (5400 × 2700) — NASA Blue Marble Next
  Generation's topography and bathymetry maps (R. Stöckli, NASA Earth Observatory), from
  GEBCO_08 (General Bathymetric Chart of the Oceans) and SRTM elevation: open water for the
  ocean glint, and normals from land elevation.
- `earth_clouds.jpg` (8192 × 4096) — NASA Visible Earth Blue Marble cloud composite (MODIS),
  https://visibleearth.nasa.gov/images/57747/blue-marble-clouds, from Solar System Scope's 8K
  copy (https://www.solarsystemscope.com/textures/, CC BY 4.0), with its levels matched to
  NASA's own 2048 × 1024 release, since the renderer reads the map's linear value as cloud cover.

NASA imagery is not copyrighted and may be used freely (with attribution) per NASA
media guidelines. The night lights and clouds are an emissive night-side layer and a
rotating cloud layer on Earth.

- `patches/moon_earthrise_*.jpg` — detail for close-ups (see `patches/README.md`), built by
  `scripts/build_detail_patch.py`: normals from LOLA gridded elevation at 256 px/degree
  (LDEM_256, PDS LRO-L-LOLA-4-GDR-V1.0; NASA/GSFC/MIT), https://imbrium.mit.edu/DATA/LOLA_GDR/,
  and colour cropped from the CGI Moon Kit's full-resolution LROC mosaic (lroc_color_poles.tif,
  27360 × 13680; NASA SVS 4720, above).

## Normal maps

The `*_normal.jpg` maps are tangent-space (red east, green north, blue up, each stored as
(n + 1) / 2), with each slope the measured height difference over the true distance on the
sphere, so relief is shown at its real steepness. The GPU renderer (`GLSphereRenderer`) uses
them; drop a `<key>_normal.jpg` / `<key>_specular.jpg` beside any body's diffuse map to give
that body the same.
