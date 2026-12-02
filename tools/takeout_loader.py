"""Photos Frame Takeout loader: puts a whole Google Photos library on the TV (asked 2026-12-02).

The owner exports Google Photos with Google Takeout (takeout.google.com, Google Photos only, 10 GB zips)
and downloads the zips. This script watches the Downloads folder and, for each takeout-*.zip:

  1. reads every photo in it (videos and other files are skipped);
  2. finds its date (the photo's own EXIF, else the date in Google's .json next to it) and its album
     (an album folder; "Photos from 2019" year folders are not albums);
  3. skips photos already on the TV (sent before, or added from the phone with the same date and shape);
  4. keeps the sharpest shot of each burst (photos within 5 s of the burst's first), like the TV's rounds;
  5. shrinks it to frame size (fits 1920x1440, JPEG quality 70, about 330 KB) with the date written in;
  6. sends it to the TV over the home Wi-Fi (the phone remote's address and private key);
  7. deletes the zip once all of it is on the TV, then waits for the next one.

If the TV is asleep or the PC loses Wi-Fi it waits and carries on. If the TV's "Space for photos" is
full it stops and says so, keeping the zip. Run it again any time: what is on the TV is skipped.

Usage (the shortcut tools/takeout_loader.bat runs the first one):
  python takeout_loader.py                 watch Downloads, forever
  python takeout_loader.py ZIP [ZIP...]    just these zips (kept afterwards)
  options: --dry-run (send nothing, delete nothing), --keep-bursts, --keep-zips,
           --years 2015-2020, --folder DIR, --setup (paste the phone remote's address again)

Needs Pillow. HEIC photos need pillow-heif too (they are skipped and counted without it).
"""
import argparse
import datetime as dt
import hashlib
import io
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

from PIL import Image, ImageFilter, ImageOps, ImageStat

try:
    import pillow_heif
    pillow_heif.register_heif_opener()
    HEIC = True
except ImportError:
    HEIC = False

MAX_W, MAX_H = 1920, 1440          # the TV's frame size (Shrinker.java)
QUALITY = 70                       # measured 2026-12-01: no visible loss on the 85" TV, ~330 KB
BURST_SECONDS = 5                  # PhotoLibrary.BURST_SECONDS
FLUSH_EVERY = 300                  # the TV reads new photos' dates in lots of this many
PHOTO_EXT = {".jpg", ".jpeg", ".png", ".webp", ".heic", ".heif"}
SKIP_FOLDERS = {"trash", "bin", "failed videos"}
YEAR_FOLDER = re.compile(r"^(Photos from|Fotos von|Photos de|Fotos de|Foto dal) \d{4}$", re.I)

HOME = os.path.join(os.environ.get("LOCALAPPDATA", os.path.expanduser("~")), "PhotosFrameLoader")
CONFIG = os.path.join(HOME, "config.json")
LOG = os.path.join(HOME, "loader.log")


def say(msg):
    line = time.strftime("%H:%M:%S ") + msg
    print(line, flush=True)
    try:
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(time.strftime("%Y-%m-%d ") + line + "\n")
    except OSError:
        pass


# ---- The TV ----

class Full(Exception):
    pass


class Tv:
    def __init__(self, base, key):
        self.base, self.key = base.rstrip("/"), key

    def _url(self, path, **q):
        q["k"] = self.key
        return self.base + path + "?" + urllib.parse.urlencode(q)

    def _call(self, req, timeout=60):
        """Retries until the TV answers (asleep, Wi-Fi blip). Returns the body bytes."""
        wait = 10
        while True:
            try:
                with urllib.request.urlopen(req, timeout=timeout) as r:
                    return r.read()
            except urllib.error.HTTPError as e:
                if e.code == 403:
                    sys.exit("The TV refused the key. Run with --setup and paste the phone remote's address again.")
                say(f"TV answered {e.code}; trying again in {wait} s")
            except (urllib.error.URLError, OSError) as e:
                say(f"Can't reach the TV ({getattr(e, 'reason', e)}). Is it on? Trying again in {wait} s")
            time.sleep(wait)
            wait = min(wait * 2, 300)

    def have(self):
        """{name}, and {taken seconds: [aspect, name]} for matching photos added from the phone."""
        names, by_time = set(), {}
        for line in self._call(self._url("/takeout/have"), timeout=180).decode("utf-8").splitlines():
            p = line.split("\t")
            if len(p) < 3:
                continue
            names.add(p[0])
            try:
                t, a = int(p[1]), float(p[2])
            except ValueError:
                continue
            if t >= 0:
                by_time.setdefault(t, []).append((a, p[0]))
        return names, by_time

    def upload(self, name, data, album):
        req = urllib.request.Request(self._url("/takeout/upload", file=name, name=album), data=data or b"",
                                     method="POST", headers={"Content-Type": "image/jpeg"})
        r = json.loads(self._call(req))
        if not r.get("ok"):
            if r.get("full"):
                raise Full(r.get("error", "The TV is full."))
            raise ValueError(r.get("error", "refused"))
        return r.get("already", False)

    def flush(self):
        return json.loads(self._call(self._url("/takeout/flush"), timeout=600))


def setup():
    os.makedirs(HOME, exist_ok=True)
    print("On the TV press ▲, choose YouTube corner, scan the code with the phone and copy the page's")
    print("address (it looks like http://192.168.0.x:8081/?k=abc...). Paste it here:")
    addr = input("> ").strip()
    u = urllib.parse.urlparse(addr)
    key = urllib.parse.parse_qs(u.query).get("k", [""])[0]
    if not u.netloc or not key:
        sys.exit("That address has no key in it.")
    cfg = {"tv": f"{u.scheme or 'http'}://{u.netloc}", "key": key}
    with open(CONFIG, "w", encoding="utf-8") as f:
        json.dump(cfg, f)
    return cfg


# ---- One photo ----

def exif_taken(img):
    """Camera-local 'yyyy:MM:dd HH:mm:ss' from the photo's own EXIF, or None."""
    try:
        ex = img.getexif()
        v = ex.get_ifd(0x8769).get(0x9003) or ex.get(0x0132)
        if v and len(v) >= 19 and v[:4].isdigit() and v[:4] != "0000":
            return v[:19]
    except Exception:
        pass
    return None


def json_taken(meta):
    try:
        ts = int(meta["photoTakenTime"]["timestamp"])
        if ts > 0:   # Google stores UTC; the PC's own time zone is the best guess for the camera's
            return dt.datetime.fromtimestamp(ts).strftime("%Y:%m:%d %H:%M:%S")
    except (KeyError, ValueError, TypeError, OSError):
        pass
    return None


def seconds(taken):
    """The TV's 'taken' number: the camera's wall clock read as if it were UTC."""
    d = dt.datetime.strptime(taken, "%Y:%m:%d %H:%M:%S").replace(tzinfo=dt.timezone.utc)
    return int(d.timestamp())


def shrink(img, taken):
    img = ImageOps.exif_transpose(img)
    if img.mode != "RGB":
        img = img.convert("RGB")
    img.thumbnail((MAX_W, MAX_H), Image.LANCZOS)
    ex = Image.Exif()
    if taken:
        ex[0x0132] = taken
        ex.get_ifd(0x8769)[0x9003] = taken
    out = io.BytesIO()
    img.save(out, "JPEG", quality=QUALITY, optimize=True, exif=ex.tobytes())
    return out.getvalue(), img.width / img.height


def sharpness(img):
    small = ImageOps.exif_transpose(img).convert("L")
    small.thumbnail((512, 512))
    return ImageStat.Stat(small.filter(ImageFilter.FIND_EDGES)).var[0]


# ---- One zip ----

class Item:
    __slots__ = ("entry", "folder", "album", "taken", "name", "aspect")


def album_of(folder, titles):
    if folder.lower() in SKIP_FOLDERS or YEAR_FOLDER.match(folder):
        return ""
    name = titles.get(folder, folder)
    return "" if name.lower().startswith("untitled") else name


def plan(z, years):
    """Reads the zip's photos (dates, albums, duplicates). Returns (items, counts)."""
    entries = [e for e in z.infolist() if not e.is_dir()]
    metas, titles = {}, {}
    for e in entries:
        if not e.filename.lower().endswith(".json"):
            continue
        parts = e.filename.split("/")
        if len(parts) < 2:
            continue
        try:
            m = json.loads(z.read(e).decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            continue
        folder = parts[-2]
        if parts[-1] == "metadata.json" and "photoTakenTime" not in m:
            if m.get("title"):
                titles[folder] = m["title"]
        elif m.get("title"):
            metas[(folder, m["title"])] = m

    counts = {"photos": 0, "videos/other": 0, "heic skipped": 0, "edited original": 0, "years": 0}
    names = {e.filename for e in entries}
    items = []
    for e in entries:
        path = e.filename
        parts = path.split("/")
        base, ext = os.path.splitext(parts[-1])
        ext = ext.lower()
        if ext == ".json":
            continue
        if ext not in PHOTO_EXT:
            counts["videos/other"] += 1
            continue
        if ext in (".heic", ".heif") and not HEIC:
            counts["heic skipped"] += 1
            continue
        folder = parts[-2] if len(parts) > 1 else ""
        if folder.lower() in SKIP_FOLDERS:
            continue
        # Google keeps the original beside its edit (IMG_1-edited.jpg): show the edit only.
        prefix = "/".join(parts[:-1]) + "/" + base
        if any(prefix + "-edited" + x in names for x in (ext, ext.upper(), ".jpg", ".JPG")):
            counts["edited original"] += 1
            continue
        it = Item()
        it.entry, it.folder = e, folder
        it.album = album_of(folder, titles)
        orig = base[:-7] + ext if base.endswith("-edited") else parts[-1]
        it.taken = json_taken(metas.get((folder, orig)) or metas.get((folder, parts[-1])) or {})
        items.append(it)
        counts["photos"] += 1
    return items, counts


def bursts(items):
    """Groups dated items: each burst is photos taken within BURST_SECONDS of its first."""
    dated = sorted((i for i in items if i.taken), key=lambda i: seconds(i.taken))
    groups, cur, start = [], [], None
    for i in dated:
        s = seconds(i.taken)
        if cur and s - start <= BURST_SECONDS:
            cur.append(i)
        else:
            if cur:
                groups.append(cur)
            cur, start = [i], s
    if cur:
        groups.append(cur)
    groups += [[i] for i in items if not i.taken]
    return groups


def load_zip(path, tv, args):
    say(f"Opening {os.path.basename(path)}")
    with zipfile.ZipFile(path) as z:
        items, counts = plan(z, args.years)
        say(f"  {counts['photos']} photos, skipping {counts['videos/other']} videos/other"
            + (f", {counts['heic skipped']} HEIC (install pillow-heif)" if counts["heic skipped"] else "")
            + (f", {counts['edited original']} originals of edited photos" if counts["edited original"] else ""))
        have, by_time = tv.have() if tv else (set(), {})
        say(f"  The TV has {len(have)} photos now")

        stats = {"sent": 0, "already": 0, "from phone": 0, "burst extras": 0, "other years": 0, "unreadable": 0}
        seen = {}                      # name → album, this zip (year folder and album folder copies)
        since_flush = 0

        def read(it):
            raw = z.read(it.entry)
            it.name = "tk_" + hashlib.sha1(raw).hexdigest()[:16] + ".jpg"
            img = Image.open(io.BytesIO(raw))   # decoded only when needed (shrink, sharpness)
            it.taken = exif_taken(img) or it.taken
            return img

        # Dates first (EXIF beats the .json) so bursts group correctly: read headers only.
        for it in items:
            try:
                with z.open(it.entry) as f:
                    img = Image.open(f)
                    it.taken = exif_taken(img) or it.taken
            except Exception:
                pass

        for group in bursts(items):
            # Same photo twice (year folder + album folder): one copy decides, but keep any album.
            loaded = []
            for it in group:
                try:
                    img = read(it)
                except Exception as e:
                    stats["unreadable"] += 1
                    say(f"  can't read {it.entry.filename}: {e}")
                    continue
                if it.name in seen:
                    if it.album and not seen[it.name]:
                        seen[it.name] = it.album
                        if not args.dry_run and it.name in have:
                            tv.upload(it.name, None, it.album)
                    continue
                seen[it.name] = it.album
                loaded.append((it, img))
            if not loaded:
                continue
            if args.years and not any(i.taken and args.years[0] <= int(i.taken[:4]) <= args.years[1] for i, _ in loaded):
                stats["other years"] += len(loaded)
                continue
            if len(loaded) > 1 and not args.keep_bursts and not all(i.name in have for i, _ in loaded):
                best = max(loaded, key=lambda p: sharpness(p[1]))
                stats["burst extras"] += len(loaded) - 1
                album = next((i.album for i, _ in loaded if i.album), "")
                best[0].album = best[0].album or album
                loaded = [best]
            for it, img in loaded:
                if it.name in have:
                    stats["already"] += 1
                    if it.album and not args.dry_run:
                        tv.upload(it.name, None, it.album)
                    continue
                if it.taken:   # added from the phone already: same second, same shape
                    w, h = img.size
                    if img.getexif().get(0x0112) in (5, 6, 7, 8):
                        w, h = h, w
                    if any(abs(a - w / h) < 0.03 for a, n in by_time.get(seconds(it.taken), [])):
                        stats["from phone"] += 1
                        continue
                data, aspect = shrink(img, it.taken)
                if not args.dry_run:
                    tv.upload(it.name, data, it.album)
                    have.add(it.name)
                stats["sent"] += 1
                since_flush += 1
                if since_flush >= FLUSH_EVERY:
                    if not args.dry_run:
                        tv.flush()
                    since_flush = 0
                    say(f"  ... {stats['sent']} sent so far")
        if tv and not args.dry_run:
            r = tv.flush()
            say(f"  The TV now has {r.get('photos', '?')} photos, {r.get('free', 0) / 2**30:.1f} GB free")
        say("  Done: " + ", ".join(f"{v} {k}" for k, v in stats.items() if v))
        return stats


def stable(path):
    """True when the download has finished (size steady for 20 s, file openable)."""
    try:
        a = os.path.getsize(path)
        time.sleep(20)
        if os.path.getsize(path) != a:
            return False
        with zipfile.ZipFile(path):   # opens only when the zip's index (written last) is there
            return True
    except (OSError, zipfile.BadZipFile):
        return False


def main():
    ap = argparse.ArgumentParser(description="Send Google Takeout photos to Photos Frame on the TV.")
    ap.add_argument("zips", nargs="*")
    ap.add_argument("--folder", default=os.path.join(os.path.expanduser("~"), "Downloads"))
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--keep-bursts", action="store_true")
    ap.add_argument("--keep-zips", action="store_true")
    ap.add_argument("--years", help="e.g. 2015-2020")
    ap.add_argument("--setup", action="store_true")
    args = ap.parse_args()
    if args.years:
        a, _, b = args.years.partition("-")
        args.years = (int(a), int(b or a))
    os.makedirs(HOME, exist_ok=True)

    if args.setup or not os.path.exists(CONFIG):
        cfg = setup()
    else:
        with open(CONFIG, encoding="utf-8") as f:
            cfg = json.load(f)
    tv = Tv(cfg["tv"], cfg["key"])
    if args.dry_run:
        say("Dry run: nothing is sent or deleted.")
    if not HEIC:
        say("Note: HEIC photos will be skipped (pillow-heif isn't installed).")

    try:
        if args.zips:
            for p in args.zips:
                load_zip(p, tv, args)
            return
        say(f"Watching {args.folder} for takeout-*.zip. Leave this window open; close it to stop.")
        failed = set()
        while True:
            zips = sorted(f for f in os.listdir(args.folder)
                          if f.lower().startswith("takeout-") and f.lower().endswith(".zip"))
            for f in zips:
                p = os.path.join(args.folder, f)
                if p in failed or not stable(p):
                    continue
                try:
                    load_zip(p, tv, args)
                except zipfile.BadZipFile:
                    say(f"{f} is damaged; download it again from Google's email.")
                    failed.add(p)
                    continue
                if not (args.dry_run or args.keep_zips):
                    os.remove(p)
                    say(f"Deleted {f} (everything in it is on the TV).")
                else:
                    failed.add(p)   # kept: don't load it again this session
            time.sleep(30)
    except Full as e:
        say(str(e))
        say("Stopped. The zip was kept; run this again after making room.")
        sys.exit(1)
    except KeyboardInterrupt:
        say("Stopped.")


if __name__ == "__main__":
    main()
