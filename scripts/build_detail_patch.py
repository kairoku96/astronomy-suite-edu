"""
Builds a detail patch: a crop of the Moon's maps, finer than the global ones, which the GPU
renderer draws where a close-up would magnify those (see assets/textures/patches/README.md).

    python scripts/build_detail_patch.py <name> <west> <east> <south> <north>

Edges are map longitude (degrees east, -180..180, as the global map's columns run) and
latitude, rounded out to whole degrees. Only the part of each source file under the patch is
read, by HTTP range requests:

  relief  LOLA gridded elevation, 256 px/degree (118 m), PDS LRO-L-LOLA-4-GDR-V1.0:
          https://imbrium.mit.edu/DATA/LOLA_GDR/CYLINDRICAL/IMG/LDEM_256_<lat>_<lon>.IMG
          (little-endian int16, 0.5 m per unit above 1737.4 km, rows from the north).
  colour  NASA SVS 4720 "CGI Moon Kit" LROC WAC colour, 27360 x 13680 (76 px/degree), the
          source of the global moon_diffuse.jpg, so the patch blends into it without a seam:
          https://svs.gsfc.nasa.gov/vis/a000000/a004700/a004720/lroc_color_poles.tif

Writes assets/textures/patches/moon_<name>.patch with moon_<name>_normal.jpg and
moon_<name>_diffuse.jpg. Normals are tangent-space (red east, green north, blue up, each
(n + 1) / 2), with each slope the measured height difference over the true distance on the
sphere, as in build_texture_assets.py. East-west, heights are averaged over as many columns
as keep a pixel no wider than it is tall at the patch's equatorward edge (the meridians close
up toward the pole), so the map isn't wider than its detail.

Needs numpy and Pillow.
"""
import io, math, os, re, struct, sys, time, urllib.request
import numpy as np
from PIL import Image

Image.MAX_IMAGE_PIXELS = None
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'assets', 'textures', 'patches')
LOLA = 'https://imbrium.mit.edu/DATA/LOLA_GDR/CYLINDRICAL/IMG/'
LOLA_PPD = 256
COLOUR = 'https://svs.gsfc.nasa.gov/vis/a000000/a004700/a004720/lroc_color_poles.tif'
COLOUR_W, COLOUR_H = 27360, 13680
R_MOON = 1737.4e3


def get(url, ranges, tries=4):
    """The bytes of each (start, end) range (end inclusive) of url, in order."""
    hdr = 'bytes=' + ','.join('%d-%d' % r for r in ranges)
    for attempt in range(tries):
        try:
            req = urllib.request.Request(url, headers={'Range': hdr, 'User-Agent': 'detail-patch-builder'})
            with urllib.request.urlopen(req, timeout=120) as resp:
                body = resp.read()
                ctype = resp.headers.get('Content-Type', '')
                if resp.status != 206:
                    raise IOError('expected 206 Partial Content, got %d' % resp.status)
            if len(ranges) == 1 and not ctype.startswith('multipart/'):
                if len(body) != ranges[0][1] - ranges[0][0] + 1:
                    raise IOError('short read')
                return [body]
            return split_multipart(body, ctype, ranges)
        except Exception as e:
            if attempt == tries - 1:
                raise
            print('  retrying after', e)
            time.sleep(2 * (attempt + 1))


def split_multipart(body, ctype, ranges):
    boundary = re.search(r'boundary=("?)([^";]+)\1', ctype).group(2).encode()
    parts = {}
    for chunk in body.split(b'--' + boundary)[1:]:
        if chunk.startswith(b'--'):
            break
        head, _, data = chunk.partition(b'\r\n\r\n')
        m = re.search(rb'Content-Range:\s*bytes (\d+)-(\d+)/', head, re.I)
        a, b = int(m.group(1)), int(m.group(2))
        parts[(a, b)] = data[:b - a + 1]
    out = []
    for r in ranges:
        if r not in parts or len(parts[r]) != r[1] - r[0] + 1:
            raise IOError('range %s missing from the reply' % (r,))
        out.append(parts[r])
    return out


def lola_heights(w, e, s, n, k):
    """Heights (m) on a 256 px/degree grid over [w, e] x [s, n], with a margin of one row and k columns."""
    if s < 0 < n:
        raise SystemExit('a patch must lie in one hemisphere (LOLA tiles split at the equator)')
    lon_e = lambda x: x % 360                                # map longitude -> degrees east, 0..360
    w360, e360 = lon_e(w), lon_e(w) + (e - w)
    half = 0 if w360 < 180 else 180
    if e360 > half + 180:
        raise SystemExit('a patch must lie in one LOLA tile: 0..180 or 180..360 degrees east')
    tile = 'LDEM_256_%s_%03d_%03d.IMG' % ('00N_90N' if s >= 0 else '90S_00S', half, half + 180)
    lat_top = 90 if s >= 0 else 0
    cols, rows = 180 * LOLA_PPD, 90 * LOLA_PPD
    c0 = round((w360 - half) * LOLA_PPD) - k
    c1 = round((e360 - half) * LOLA_PPD) + k                 # exclusive
    r0 = round((lat_top - n) * LOLA_PPD) - 1
    r1 = round((lat_top - s) * LOLA_PPD) + 1
    c0c, c1c, r0c, r1c = max(c0, 0), min(c1, cols), max(r0, 0), min(r1, rows)
    print('relief: %s rows %d..%d, columns %d..%d (%.1f MB)'
          % (tile, r0c, r1c, c0c, c1c, (r1c - r0c) * (c1c - c0c) * 2 / 1e6))
    h = np.empty((r1c - r0c, c1c - c0c), dtype='<i2')
    per = 96
    for i in range(r0c, r1c, per):
        rs = range(i, min(i + per, r1c))
        got = get(LOLA + tile, [(r * cols * 2 + c0c * 2, r * cols * 2 + c1c * 2 - 1) for r in rs])
        for r, b in zip(rs, got):
            h[r - r0c] = np.frombuffer(b, dtype='<i2')
        print('  %d / %d rows' % (rs[-1] - r0c + 1, r1c - r0c), end='\r')
    print()
    h = h.astype(np.float64) * 0.5
    # A patch at a tile's own edge: repeat the last row or column for the margin.
    h = np.pad(h, ((r0c - r0, r1 - r1c), (c0c - c0, c1 - c1c)), mode='edge')
    return h


def normals(h, s, n, k):
    """
    Tangent-space normals of heights h (m; 256 px/degree with a margin of one row and k columns,
    rows from the north) over latitudes [s, n], east-west averaged over k columns.
    """
    hp = h.reshape(h.shape[0], -1, k).mean(axis=2)           # the margins pool to one column each
    rows = hp.shape[0] - 2
    dlat = math.radians(1 / LOLA_PPD)
    dlon = math.radians(k / LOLA_PPD)
    lat = np.radians(n - (np.arange(rows) + 0.5) / LOLA_PPD)
    c = hp[1:-1, 1:-1]
    dh_e = (hp[1:-1, 2:] - hp[1:-1, :-2]) / 2
    dh_n = (hp[:-2, 1:-1] - hp[2:, 1:-1]) / 2                # the row above is further north
    sx = dh_e / (R_MOON * dlon * np.cos(lat))[:, None]
    sy = dh_n / (R_MOON * dlat)
    nv = np.stack([-sx, -sy, np.ones_like(c)], axis=-1)
    nv /= np.linalg.norm(nv, axis=-1, keepdims=True)
    return nv


def colour(w, e, s, n):
    """The CGI Moon Kit colour over [w, e] x [s, n] (whole degrees), as an RGB image."""
    ppd = COLOUR_W // 360
    r0, r1 = (90 - n) * ppd, (90 - s) * ppd
    c0, c1 = (w + 180) * ppd, (e + 180) * ppd
    if c0 < 0 or c1 > COLOUR_W:
        raise SystemExit('the colour crop must not cross longitude 180')
    head = get(COLOUR, [(0, 7)])[0]
    if head[:4] != b'II*\0':
        raise SystemExit('unexpected TIFF header')
    ifd_at = struct.unpack('<I', head[4:8])[0]
    ifd = get(COLOUR, [(ifd_at, ifd_at + 2 + 12 * 40 + 4)])[0]
    tags = {}
    for i in range(struct.unpack('<H', ifd[:2])[0]):
        tag, typ, cnt, val = struct.unpack('<HHII', ifd[2 + 12 * i:14 + 12 * i])
        if typ == 3 and cnt == 1:
            val &= 0xFFFF
        tags[tag] = (typ, cnt, val)
    width, height, comp, spp, per = (tags[t][2] for t in (256, 257, 259, 277, 278))
    if (width, height) != (COLOUR_W, COLOUR_H) or comp != 5:
        raise SystemExit('unexpected colour TIFF layout')
    nstrips = tags[273][1]
    offs = np.frombuffer(get(COLOUR, [(tags[273][2], tags[273][2] + 4 * nstrips - 1)])[0], '<u4')
    cnts = np.frombuffer(get(COLOUR, [(tags[279][2], tags[279][2] + 4 * nstrips - 1)])[0], '<u4')
    s0, s1 = r0 // per, (r1 - 1) // per + 1
    print('colour: strips %d..%d of %d (%.1f MB)' % (s0, s1, nstrips, int(cnts[s0:s1].sum()) / 1e6))
    # One span from the first strip's start to the last one's end (the server merges ranges of
    # adjacent strips into one reply anyway), cut into the strips.
    a, b = int(offs[s0:s1].min()), int((offs[s0:s1] + cnts[s0:s1]).max())
    span = get(COLOUR, [(a, b - 1)])[0]
    strips = [span[int(offs[i]) - a:int(offs[i] + cnts[i]) - a] for i in range(s0, s1)]
    img = decode_strips(strips, width, (s1 - s0) * per, spp, per, tags)
    img = img.crop((c0, r0 - s0 * per, c1, r1 - s0 * per))
    return img.convert('RGB')


def decode_strips(strips, width, height, spp, per, tags):
    """A small TIFF holding just these LZW strips (bit depth, predictor and alpha as the source), read by Pillow."""
    data = b''.join(strips)
    entries = []
    extra = bytearray()
    base = 8 + len(data)
    n_tags = 11 + (1 if 338 in tags else 0)
    ifd_size = 2 + 12 * n_tags + 4
    def add(tag, typ, values):
        size = {3: 2, 4: 4}[typ]
        fmt = {3: 'H', 4: 'I'}[typ]
        raw = struct.pack('<%d%s' % (len(values), fmt), *values)
        if len(raw) <= 4:
            entries.append(struct.pack('<HHI', tag, typ, len(values)) + raw.ljust(4, b'\0'))
        else:
            entries.append(struct.pack('<HHII', tag, typ, len(values), base + ifd_size + len(extra)))
            extra.extend(raw)
    offs, o = [], 8
    for st in strips:
        offs.append(o); o += len(st)
    add(256, 3, [width]); add(257, 3, [height]); add(258, 3, [8] * spp); add(259, 3, [5])
    add(262, 3, [2]); add(273, 4, offs); add(277, 3, [spp]); add(278, 3, [per])
    add(279, 4, [len(st) for st in strips]); add(284, 3, [1]); add(317, 3, [tags[317][2] if 317 in tags else 1])
    if 338 in tags:
        add(338, 3, [tags[338][2]])
    tif = b'II*\0' + struct.pack('<I', base) + data + struct.pack('<H', n_tags) + b''.join(entries) + b'\0\0\0\0' + bytes(extra)
    img = Image.open(io.BytesIO(tif))
    img.load()
    return img


def main(name, w, e, s, n):
    w, e, s, n = math.floor(w), math.ceil(e), math.floor(s), math.ceil(n)
    os.makedirs(OUT, exist_ok=True)
    # A power of two, so the pooled columns still end on the patch's edges.
    k = 2 ** int(math.log2(1 / math.cos(math.radians(min(abs(s), abs(n)) if s * n > 0 else 0))))
    h = lola_heights(w, e, s, n, k)
    nv = normals(h, s, n, k)
    rgb = np.clip(np.round((nv + 1) * 127.5), 0, 255).astype(np.uint8)
    base = 'moon_' + name
    Image.fromarray(rgb).save(os.path.join(OUT, base + '_normal.jpg'), quality=94, subsampling=0)
    print('wrote %s_normal.jpg %d x %d (east-west pooled %d:1)' % (base, rgb.shape[1], rgb.shape[0], k))
    col = colour(w, e, s, n)
    col.save(os.path.join(OUT, base + '_diffuse.jpg'), quality=92, subsampling=0)
    print('wrote %s_diffuse.jpg %d x %d' % (base, col.size[0], col.size[1]))
    with open(os.path.join(OUT, base + '.patch'), 'w', newline='\n') as f:
        f.write('# Built by scripts/build_detail_patch.py from LOLA LDEM_256 and the CGI Moon Kit colour.\n')
        f.write('lon %d %d\nlat %d %d\nnormal %s_normal.jpg\ndiffuse %s_diffuse.jpg\n' % (w, e, s, n, base, base))
    print('wrote %s.patch' % base)


if __name__ == '__main__':
    if len(sys.argv) != 6:
        raise SystemExit(__doc__)
    main(sys.argv[1], *map(float, sys.argv[2:]))
