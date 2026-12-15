"""
Builds the 3-D view's sky from public catalogues (run once; the results are committed).

    python scripts/build_sky_assets.py <download dir>

The download dir holds:
  milkyway_2020_8k.exr      NASA SVS 4851, "Deep Star Maps 2020": the light of the 1.7 billion
                            Gaia DR2 stars that are not in Hipparcos or Tycho-2, ICRS plate carree
                            (centred on RA 0h, RA increasing to the left), linear half floats.
  tyc2.dat.00.gz ... .19.gz Tycho-2 (Hog et al. 2000, CDS I/259), and its suppl_1.dat.gz.

It writes into assets/sky/:
  stars.bin.gz      every Tycho-2 star to V = 10 that the Bright Star Catalogue (bsc5.csv,
                    drawn as before) does not already hold, as point sources.
  milkyway_gaia.jpg the sky's diffuse light: the Gaia map, plus every fainter Tycho-2 star
                    added at its pixel, averaged down to 4096 x 2048 (5.3'/pixel), in physical
                    units (see encode()).

Needs numpy, scipy, Pillow and OpenEXR.

Calibration. The Gaia map is linear in each star's flux but in arbitrary units. Its scale
comes from star counts: at galactic latitudes above 55 deg, the isolated point sources in the
map continue Tycho-2's counts per magnitude smoothly across Tycho's completeness limit
(V ~ 11.5) only when one V = 0 star has a summed luminance of K_MAP = 1500 map units
(+-20%). As a check, the Sagittarius star cloud then comes out at 20.7 mag/arcsec^2 (measured:
about 20.5) and the galactic poles at about 4 S10 from stars fainter than Tycho's limit.
"""
import gzip, glob, os, struct, sys
import numpy as np
from PIL import Image
from scipy.spatial import cKDTree

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..')
SKY = os.path.join(ROOT, 'assets', 'sky')

K_MAP = 1500.0                 # map luminance (Rec.709 of RGB) summed over one V = 0 star
V_POINTS = 10.0                # Tycho-2 stars at least this bright are points; fainter go into the map
# Encoding of milkyway_gaia.jpg: code = 255 * ln(1 + S/S0) / ln(1 + SMAX/S0), S in S10 per channel.
S0, SMAX = 4.0, 8000.0


def encode(s):
    return np.clip(np.round(255 * np.log1p(np.maximum(s, 0) / S0) / np.log1p(SMAX / S0)), 0, 255).astype(np.uint8)


def decode(c):
    return S0 * np.expm1(c / 255.0 * np.log1p(SMAX / S0))


# --- colour: B-V -> effective temperature -> blackbody -> linear sRGB of unit luminance -------
def _g(l, mu, s1, s2):
    s = np.where(l < mu, s1, s2)
    return np.exp(-0.5 * ((l - mu) / s) ** 2)


def blackbody_rgb(T):
    """Linear sRGB of a blackbody at temperature T (K), scaled to luminance Y = 1.
    CIE 1931 matching functions from Wyman, Sloan & Shirley's (2013) Gaussian fit."""
    l = np.arange(380.0, 781.0, 5.0)
    xb = 1.056 * _g(l, 599.8, 37.9, 31.0) + 0.362 * _g(l, 442.0, 16.0, 26.7) - 0.065 * _g(l, 501.1, 20.4, 26.2)
    yb = 0.821 * _g(l, 568.8, 46.9, 40.5) + 0.286 * _g(l, 530.9, 16.3, 31.1)
    zb = 1.217 * _g(l, 437.0, 11.8, 36.0) + 0.681 * _g(l, 459.0, 26.0, 13.8)
    lm = l * 1e-9
    T = np.atleast_1d(T)[:, None]
    B = 1 / (lm ** 5 * (np.exp(1.4388e-2 / (lm * T)) - 1))
    X, Y, Z = (B * xb).sum(1), (B * yb).sum(1), (B * zb).sum(1)
    M = np.array([[3.2406, -1.5372, -0.4986], [-0.9689, 1.8758, 0.0415], [0.0557, -0.2040, 1.0570]])
    rgb = np.maximum(np.stack([X, Y, Z], 1) @ M.T, 0)
    return rgb / (rgb @ np.array([0.2126, 0.7152, 0.0722]))[:, None]


def bv_temperature(bv):
    """Ballesteros (2012): T = 4600 (1/(0.92 B-V + 1.7) + 1/(0.92 B-V + 0.62))."""
    bv = np.clip(bv, -0.4, 2.0)
    return 4600 * (1 / (0.92 * bv + 1.7) + 1 / (0.92 * bv + 0.62))


def unit(ra, de):
    r, d = np.radians(ra), np.radians(de)
    return np.c_[np.cos(d) * np.cos(r), np.cos(d) * np.sin(r), np.sin(d)]


def read_tycho(dl):
    def f(s):
        s = s.strip()
        return float(s) if s else np.nan
    rows = []
    for fn in sorted(glob.glob(os.path.join(dl, 'tyc2.dat.*.gz'))):
        for line in gzip.open(fn, 'rt'):
            ra, de = f(line[15:27]), f(line[28:40])            # mean position, J2000
            if np.isnan(ra):
                ra, de = f(line[152:164]), f(line[165:177])    # else the observed one (~J1991)
            rows.append((ra, de, f(line[110:116]), f(line[123:129])))
    for line in gzip.open(os.path.join(dl, 'suppl_1.dat.gz'), 'rt'):
        rows.append((f(line[15:27]), f(line[28:40]), f(line[83:89]), f(line[96:102])))
    a = np.array(rows)
    ra, de, bt, vt = a.T
    # Johnson V and B-V from the Tycho magnitudes (ESA 1997, Hipparcos & Tycho Catalogues, 1.3).
    has_b = ~np.isnan(bt)
    v = np.where(has_b, vt - 0.090 * (bt - vt), vt)
    bv = np.where(has_b, 0.850 * (bt - vt), 0.6)
    ok = ~np.isnan(v) & ~np.isnan(ra)
    return ra[ok], de[ok], v[ok], bv[ok]


def read_bsc():
    ra, de, v = [], [], []
    for line in open(os.path.join(SKY, 'bsc5.csv'), encoding='utf-8'):
        if line.startswith('#') or not line.strip():
            continue
        p = line.split(',')
        ra.append(float(p[1])); de.append(float(p[2])); v.append(float(p[3]))
    return np.array(ra), np.array(de), np.array(v)


def main(dl):
    import OpenEXR
    ra, de, v, bv = read_tycho(dl)
    print(len(ra), 'Tycho-2 stars')
    # Drop what the Bright Star Catalogue already draws: a Tycho star within 60" of a BSC star
    # and not much fainter (a double the BSC lists as one star counts as the same star).
    bra, bde, bv5 = read_bsc()
    tree = cKDTree(unit(bra, bde))
    d, j = tree.query(unit(ra, de), distance_upper_bound=np.radians(60 / 3600))
    dup = np.isfinite(d) & (v < bv5[np.minimum(j, len(bv5) - 1)] + 3)
    ra, de, v, bv = ra[~dup], de[~dup], v[~dup], bv[~dup]
    print(dup.sum(), 'already in the BSC;', len(ra), 'left')

    # Points.
    pt = v <= V_POINTS
    order = np.argsort(v[pt])
    pra, pde, pv, pbv = ra[pt][order], de[pt][order], v[pt][order], bv[pt][order]
    with gzip.open(os.path.join(SKY, 'stars.bin.gz'), 'wb', compresslevel=9) as out:
        out.write(struct.pack('>i', len(pra)))
        rec = np.zeros(len(pra), dtype=[('ra', '>f4'), ('de', '>f4'), ('v', '>i2'), ('bv', '>i2')])
        rec['ra'] = np.radians(pra); rec['de'] = np.radians(pde)
        rec['v'] = np.round(pv * 1000); rec['bv'] = np.round(np.clip(pbv, -0.5, 3) * 1000)
        out.write(rec.tobytes())
    print(len(pra), 'point stars to V', V_POINTS)

    # Diffuse light, in S10 (10th-magnitude stars per square degree) in each channel.
    with OpenEXR.File(os.path.join(dl, 'milkyway_2020_8k.exr')) as e:
        m = e.channels()['RGB'].pixels.astype(np.float64)
    h, w, _ = m.shape
    lat = 90 - (np.arange(h) + 0.5) / h * 180
    pix_deg2 = (360 / w) * (180 / h) * np.cos(np.radians(lat))[:, None, None]
    s = m / K_MAP / 1e-4 / pix_deg2
    # Fainter Tycho stars, each at its pixel (bilinear), coloured by its temperature.
    f = ~pt
    flux = 10 ** (-0.4 * (v[f] - 10))                            # in V = 10 stars
    col = blackbody_rgb(bv_temperature(bv[f])) * flux[:, None]
    x = ((0.5 - ra[f] / 360) * w) % w - 0.5
    y = (90 - de[f]) / 180 * h - 0.5
    x0, y0 = np.floor(x).astype(int), np.floor(y).astype(int)
    fx, fy = x - x0, y - y0
    acc = np.zeros((h, w, 3))
    for dx, dy, wt in ((0, 0, (1 - fx) * (1 - fy)), (1, 0, fx * (1 - fy)), (0, 1, (1 - fx) * fy), (1, 1, fx * fy)):
        yy = np.clip(y0 + dy, 0, h - 1); xx = (x0 + dx) % w
        for c in range(3):
            np.add.at(acc[..., c], (yy, xx), col[:, c] * wt)
    s += acc / pix_deg2
    print(f.sum(), 'fainter Tycho stars added to the map')
    s = s.reshape(h // 2, 2, w // 2, 2, 3).mean(axis=(1, 3))   # surface brightness: the mean
    lum = s @ np.array([0.2126, 0.7152, 0.0722])
    lat = np.radians(90 - (np.arange(h // 2) + 0.5) / (h // 2) * 180)
    total = (lum * np.cos(lat)[:, None]).sum() * (360 / (w // 2)) * (180 / (h // 2))
    # Toward the poles a texel spans less sky across than down (by cos lat): average each row
    # over 1/cos(lat) texels, so every texel is about as wide as it is tall and a renderer's
    # mip levels filter the sky evenly in every direction.
    for r in range(h // 2):
        k = min(w // 2, int(round(1 / max(np.cos(lat[r]), 1e-6))))
        if k > 1:
            c = np.concatenate([s[r, -(k // 2):], s[r], s[r, :k - k // 2]], axis=0)
            cs = np.cumsum(np.concatenate([np.zeros((1, 3)), c], axis=0), axis=0)
            s[r] = (cs[k:k + w // 2] - cs[:w // 2]) / k
    print('S10: median %.1f, 99.9%% %.0f, max %.0f; whole sky V = %.2f'
          % (np.median(lum), np.percentile(lum, 99.9), lum.max(), 10 - 2.5 * np.log10(total)))
    out = os.path.join(SKY, 'milkyway_gaia.jpg')
    Image.fromarray(encode(s)).save(out, quality=92, subsampling=2)
    print('wrote', os.path.getsize(out) // 1024, 'KB')


if __name__ == '__main__':
    main(sys.argv[1])
