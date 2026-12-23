#!/usr/bin/env python3
"""Reads the recordings of Auri Collect and says whether each is usable. Needs numpy; Pillow for --preview.

Usage: training_scene.py [--preview] file.zip|folder ...

scene: brightness of the noisy frames against the clean ones, and their noise against what the phone promises
shake: how far the hand moved between the frames        dark: noise and offset without light for every ISO
"""
import json, sys, zipfile
from pathlib import Path
import numpy as np


class Recording:
    """Pictures are linear light, 0 = black, 1 = white, as the sensor's colour mosaic."""

    def __init__(self, path):
        self.zip = zipfile.ZipFile(path)
        self.info = json.loads(self.zip.read("scene.json"))
        assert self.info["format"] == 2, "unknown format"
        self.whole = [0, 0, self.info["width"], self.info["height"]]

    def _read(self, frame, pieces, scale=1):
        data = np.frombuffer(self.zip.read(frame["name"]), np.uint8)
        out, at = [], 0
        for x, y, w, h in pieces:
            d = data[at:at + 2 * w * h].reshape(2, h, w)
            at += 2 * w * h
            out.append((d[0].astype(np.uint16) << 8 | d[1]).astype(np.float32) / scale)
        assert at == len(data), "wrong size"
        return out

    def _light(self, frame, pieces, scale=1):
        out = []
        for (x, y, w, h), v in zip(pieces, self._read(frame, pieces, scale)):
            # Pieces start on even places
            black = np.tile(np.array(frame["black"], np.float32).reshape(2, 2), (h // 2 + 1, w // 2 + 1))[:h, :w]
            out.append((v - black) / (self.info["white"] - black))
        return out

    def means(self):
        """scene: the clean halves before and after the noisy frames, each a list of pieces. dark: one whole picture per ISO."""
        pieces = [self.whole] if self.info["kind"] == "dark" else self.info["pieces"]
        for m in self.info["means"]:
            yield m, self._light(m, pieces, m["scale"])

    def frames(self):
        """Single frames, each a list of pieces."""
        for f in self.info["frames"]:
            yield f, self._light(f, self.info["pieces"])

    def small(self):
        """shake: whole frames in small, raw values."""
        k = self.info["smaller"]
        for f in self.info["frames"]:
            yield f, self._read(f, [[0, 0, self.info["width"] // k, self.info["height"] // k]])[0]


def noise_told(f, light):
    if not f["noise"]:
        return float("nan")
    k = np.array(f["noise"]).reshape(4, 2).mean(0)
    return float(np.sqrt(np.mean(k[0] * np.maximum(light, 0) + k[1])))


def scene(r, path, preview):
    i = r.info
    halves = [np.stack(p) for _, p in r.means()]
    clean = (halves[0] + halves[1]) / 2
    m = i["means"][0]
    print(f"  {'still' if i['still'] else 'NOT STILL'} (light x{i['light']:.3f}, moved {i['moved']:.2%}), {len(i['pieces'])} pieces, "
          f"clean ISO {m['iso']:.0f} {m['ns'] / 1e6:.1f} ms, burnt out {np.mean(clean > 0.98):.1%}")
    jumps = jumped(r)
    if jumps:
        print(f"  UNUSABLE: the lens jumped in {', '.join(jumps)}; the clean picture is a double one (Auri Collect 2 on some phones)")
    groups = {}
    for f, p in r.frames():
        n = np.stack(p)
        use = (clean > 0.002) & (clean < 0.9)
        light = float(np.sum(n[use]) / np.sum(clean[use])) if use.any() else float("nan")
        found = float(np.sqrt(np.mean((n - clean * light)[use] ** 2)))
        groups.setdefault((f["iso"], f["ns"]), []).append((light, found, noise_told(f, clean[use])))
        last = n
    for (iso, ns), v in groups.items():
        a = np.array(v)
        print(f"  {len(v)} noisy ISO {iso:.0f} {ns / 1e6:.2f} ms: brightness x{a[:, 0].min():.3f}..{a[:, 0].max():.3f}, noise {a[:, 1].mean():.4f} (promised {a[:, 2].mean():.4f})")
    if preview:
        from PIL import Image
        def show(m):
            q = {c: [] for c in "RGB"}
            for k, c in enumerate(i["cfa"]):
                q[c].append(m[k // 2::2, k % 2::2])
            rgb = np.stack([np.mean(q[c], 0) / (i["neutral"] or [1, 1, 1])[n] for n, c in enumerate("RGB")], -1)
            return np.clip(rgb / np.percentile(rgb, 99), 0, 1) ** (1 / 2.2)
        both = np.concatenate([np.concatenate([show(c), show(n)], 1) for c, n in zip(clean, last)], 0)
        out = Path(path).with_suffix(".jpg")
        Image.fromarray((both * 255).astype(np.uint8)).save(out, quality=90)
        print(f"  clean | noisy: {out}")
    return i["still"] and not jumps


def jumped(r):
    """Noisy frames whose picture lies elsewhere than in most frames of the same exposure."""
    groups = {}
    for f, p in r.frames():
        small = np.stack([x.reshape(x.shape[0] // 32, 32, x.shape[1] // 32, 32).mean((1, 3)) for x in p])
        groups.setdefault((f["iso"], f["ns"]), []).append((f["name"], small))
    out = []
    for v in groups.values():
        usual = np.median([s for _, s in v], 0)
        out += [name for name, s in v if np.mean(np.abs((s + 0.005) / (usual + 0.005) - 1) > 0.05) > 0.03]
    return out


def shift(a, b):
    """How far b lies from a, in pixels: phase correlation with a parabola through the peak."""
    win = np.outer(np.hanning(a.shape[0]), np.hanning(a.shape[1]))
    f = np.fft.rfft2((a - a.mean()) * win) * np.conj(np.fft.rfft2((b - b.mean()) * win))
    c = np.fft.irfft2(f / (np.abs(f) + 1e-6 * np.abs(f).max()), a.shape)
    y, x = np.unravel_index(np.argmax(c), c.shape)
    def fine(l, m, r):
        d = l - 2 * m + r
        return 0 if d == 0 else 0.5 * (l - r) / d
    h, w = c.shape
    dy = y + fine(c[y - 1, x], c[y, x], c[(y + 1) % h, x])
    dx = x + fine(c[y, x - 1], c[y, x], c[y, (x + 1) % w])
    return -((dx + w / 2) % w - w / 2), -((dy + h / 2) % h - h / 2)


def shake(r, path, preview):
    k = r.info["smaller"]
    frames = [f for _, f in r.small()]
    moves = [tuple(k * v for v in shift(frames[0], f)) for f in frames[1:]]
    print("  moved in pixels: " + " ".join(f"{x:+.1f},{y:+.1f}" for x, y in moves))
    return True


def dark(r, path, preview):
    single = {}
    for f, p in r.frames():
        single.setdefault(f["iso"], []).append(np.std(np.stack(p)))
    for m, (p,) in r.means():
        print(f"  ISO {m['iso']:.0f}: noise {np.mean(single[m['iso']]):.5f} (promised {noise_told(m, np.zeros(1)):.5f}), offset {p.mean():+.5f}, fixed pattern {np.std(p):.5f}")
    return True


if __name__ == "__main__":
    args = [a for a in sys.argv[1:] if a != "--preview"]
    files = [f for a in args for f in (sorted(Path(a).glob("*.zip")) if Path(a).is_dir() else [Path(a)])]
    if not files:
        sys.exit(__doc__)
    good = 0
    for f in files:
        r = Recording(f)
        i = r.info
        print(f"{f.name}: {i['model']} {i['lens']} {i['width']}x{i['height']} {i['cfa']}, {f.stat().st_size / 1e6:.0f} MB")
        good += {"scene": scene, "shake": shake, "dark": dark}[i["kind"]](r, f, "--preview" in sys.argv)
    print(f"{good} of {len(files)} recordings are good")
