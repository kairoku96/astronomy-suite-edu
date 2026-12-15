"""
Builds the measured surface maps in assets/textures/ (run once; the results are committed).

    python scripts/build_texture_assets.py <download dir>

From the download dir:
  lroc_color_poles_8k.tif   NASA SVS 4720 "CGI Moon Kit": LRO WAC colour, poles from LOLA.
  ldem_16.tif               the same kit: LOLA elevation (km above 1737.4 km), 16 px/degree.
  megt90n000eb.img          MGS MOLA MEGDR topography (m, big-endian int16), 16 px/degree,
                            columns from 0 deg E (PDS MGS-M-MOLA-5-MEGDR-L3-V1.0).
  8k_earth_daymap.jpg       Solar System Scope (CC BY 4.0), from NASA Blue Marble.
  blackmarble_2016_3km.jpg  NASA Earth Observatory, Earth at Night 2016 (VIIRS day/night band).
  gebco_bath_5400.jpg       NASA Blue Marble Next Generation, GEBCO_08 ocean depth (land white).
  gebco_elev_5400.jpg       the same: land elevation, 25 m per level.
  8k_earth_clouds.jpg       Solar System Scope (CC BY 4.0), from NASA Blue Marble clouds.
  cloud_combined_2048.jpg   NASA Visible Earth 57747, Blue Marble clouds (the level reference).

Writes (equirectangular, longitude 0 at the centre, north at the top):
  moon_diffuse.jpg   8192 x 4096   LROC colour
  moon_normal.jpg    5760 x 2880   from LOLA elevation
  mars_normal.jpg    5760 x 2880   from MOLA elevation (replaces a guess from image brightness)
  earth_diffuse.jpg  8192 x 4096
  earth_night.jpg    8192 x 4096   city lights, the map's blue backdrop taken out
  earth_water.png    5400 x 2700   open water (1) and land (0), for the ocean glint
  earth_normal.jpg   5400 x 2700   from GEBCO land elevation
  earth_clouds.jpg   8192 x 4096   cloud cover, levels matched to NASA's original

Normal maps are tangent-space: red east, green north, blue up, each (n + 1) / 2. A slope is
the height difference across neighbouring pixels over their true distance on the sphere,
so relief is shown at its real steepness, never exaggerated.

Needs numpy, scipy, Pillow and tifffile.
"""
import os, sys
import numpy as np
from PIL import Image
from scipy.ndimage import gaussian_filter

Image.MAX_IMAGE_PIXELS = None
TEX = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'assets', 'textures')


def normal_map(height_m, radius_m, smooth_px=0.0):
    """Tangent-space normals of an equirectangular height map (metres) on a sphere."""
    h = gaussian_filter(height_m, smooth_px, mode=('nearest', 'wrap')) if smooth_px > 0 else height_m
    rows, cols = h.shape
    dlon = 2 * np.pi / cols
    dlat = np.pi / rows
    lat = np.pi / 2 - (np.arange(rows) + 0.5) * dlat
    # Central differences: east wraps round the globe, north stops at the poles.
    dh_e = (np.roll(h, -1, axis=1) - np.roll(h, 1, axis=1)) / 2
    dh_n = np.zeros_like(h)
    dh_n[1:-1] = (h[:-2] - h[2:]) / 2                    # row above is further north
    sx = dh_e / (radius_m * dlon * np.maximum(np.cos(lat), 1e-3))[:, None]
    sy = dh_n / (radius_m * dlat)
    n = np.stack([-sx, -sy, np.ones_like(h)], axis=-1)
    n /= np.linalg.norm(n, axis=-1, keepdims=True)
    return n


def save_normals(n, name):
    rgb = np.clip(np.round((n + 1) * 127.5), 0, 255).astype(np.uint8)
    Image.fromarray(rgb).save(os.path.join(TEX, name), quality=92, subsampling=0)
    print('wrote', name, rgb.shape[1], 'x', rgb.shape[0], os.path.getsize(os.path.join(TEX, name)) // 1024, 'KB')


def save_jpg(img, name, quality=90):
    img.save(os.path.join(TEX, name), quality=quality, subsampling=0)
    print('wrote', name, img.size, os.path.getsize(os.path.join(TEX, name)) // 1024, 'KB')


def to_linear(c):
    c = c / 255.0
    return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)


def to_srgb(x):
    x = np.clip(x, 0, 1)
    return np.round(255 * np.where(x <= 0.0031308, 12.92 * x, 1.055 * x ** (1 / 2.4) - 0.055)).astype(np.uint8)


def main(dl):
    import tifffile
    p = lambda f: os.path.join(dl, f)

    # Moon.
    save_jpg(Image.fromarray(tifffile.imread(p('lroc_color_poles_8k.tif'))), 'moon_diffuse.jpg')
    ldem = tifffile.imread(p('ldem_16.tif')).astype(np.float64) * 1000       # km -> m
    save_normals(normal_map(ldem, 1737.4e3), 'moon_normal.jpg')

    # Mars: the MEGDR starts at 0 deg E; turn it to centre on 0 deg like the colour map.
    mola = np.fromfile(p('megt90n000eb.img'), dtype='>i2').reshape(2880, 5760).astype(np.float64)
    mola = np.roll(mola, mola.shape[1] // 2, axis=1)
    save_normals(normal_map(mola, 3396.0e3), 'mars_normal.jpg')

    # Earth.
    save_jpg(Image.open(p('8k_earth_daymap.jpg')).convert('RGB'), 'earth_diffuse.jpg')
    # Night lights: the map draws land and sea in a dim blue (b about 3x min(r, g), in linear
    # light); city light is white to orange. Take the backdrop's share out of each pixel.
    bm = Image.open(p('blackmarble_2016_3km.jpg')).convert('RGB').resize((8192, 4096), Image.LANCZOS)
    lin = to_linear(np.asarray(bm).astype(np.float64))
    m = np.minimum(lin[..., 0], lin[..., 1])
    city = np.maximum(0, m - 0.33 * lin[..., 2])
    w = np.where(m > 0, city / np.maximum(m, 1e-9), 0)[..., None]
    out = lin * w
    out[..., 2] = np.minimum(out[..., 2], out[..., 1])
    save_jpg(Image.fromarray(to_srgb(out)), 'earth_night.jpg')
    # Open water: everything the bathymetry map doesn't paint as land.
    bath = np.asarray(Image.open(p('gebco_bath_5400.jpg')).convert('L')).astype(np.float64)
    water = gaussian_filter((bath < 250).astype(np.float64), 0.6)            # soften the JPEG edge
    Image.fromarray(np.round(water * 255).astype(np.uint8)).save(os.path.join(TEX, 'earth_water.png'), optimize=True)
    print('wrote earth_water.png', os.path.getsize(os.path.join(TEX, 'earth_water.png')) // 1024, 'KB')
    elev = np.asarray(Image.open(p('gebco_elev_5400.jpg')).convert('L')).astype(np.float64) * 25.0
    save_normals(normal_map(elev, 6371.0e3, smooth_px=0.8), 'earth_normal.jpg')
    clouds(dl)


def clouds(dl):
    p = lambda f: os.path.join(dl, f)
    # Clouds: the 8K map is NASA's cloud composite with its highlights compressed (top 5% about
    # 8% dark, peak 0.81). The renderer reads the linear value as cover, so the levels are mapped
    # onto NASA's own 2K map's (same clouds, correlation 0.99) by matching quantiles at 2K.
    cl = to_linear(np.asarray(Image.open(p('8k_earth_clouds.jpg')).convert('L')).astype(np.float64))
    ref = to_linear(np.asarray(Image.open(p('cloud_combined_2048.jpg')).convert('RGB')).astype(np.float64)).mean(axis=2)
    small = np.asarray(Image.fromarray(cl.astype(np.float32)).resize(ref.shape[::-1], Image.BOX)).astype(np.float64)
    q = np.linspace(0, 100, 2049)
    src, dst = np.percentile(small, q), np.percentile(ref, q)
    src, keep = np.unique(src, return_index=True)
    cl = np.interp(cl, src, dst[keep])
    save_jpg(Image.fromarray(to_srgb(cl)).convert('RGB'), 'earth_clouds.jpg')


if __name__ == '__main__':
    main(sys.argv[1])
