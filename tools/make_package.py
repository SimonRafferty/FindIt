"""Makes a FindIt data package: a folder to copy to the phone or a USB stick (format: app/README.md).

    python make_package.py <new folder> [--set gb|devon] [--parts map,search,places,routing,closures,voice,trails,zones]
                           [--orders <folder>]

Big files are hard-linked where the disk allows, so the package takes no extra space on this PC.
--orders takes the closures and orders from another folder than data/routing/gb.
The "devon" set is a small one for testing. Python because the data pipeline is, and nothing else
here needs a compiler.
"""
import argparse
import datetime
import gzip
import hashlib
import json
import os
import shutil
import sqlite3
import sys
from pathlib import Path

DATA = Path(__file__).resolve().parents[2] / "data"
ROUTING_FILES = ["valhalla.android.json", "tiles.json", "way-splits.json", "warnings.json"]
DEVON = (50.1, -4.7, 51.4, -2.6)
TRAILS = DATA / "trails/approved-2026-12-24"
CLOSURE_FILES = ["closures.json.gz", "orders.json.gz", "closures-unmatched.json.gz", "orders-unmatched.json.gz"]


def place(source: Path, target: Path):
    target.parent.mkdir(parents=True, exist_ok=True)
    try:
        os.link(source, target)
    except OSError:
        shutil.copyfile(source, target)


def touches(tile: str, box: tuple) -> bool:
    """Is this routing tile inside (south, west, north, east)? Named level/id with slashes in the id."""
    level, number = tile.removesuffix(".gph.gz").split("/", 1)
    size = (4, 1, 0.25)[int(level)]
    row, column = divmod(int(number.replace("/", "")), int(360 / size))
    south, west = row * size - 90, column * size - 180
    return south < box[2] and south + size > box[0] and west < box[3] and west + size > box[1]


def meta(path: Path, key: str) -> str:
    with sqlite3.connect(f"file:{path.as_posix()}?mode=ro", uri=True) as db:
        row = db.execute("SELECT value FROM meta WHERE key=?", (key,)).fetchone()
    return row[0] if row else ""


def made(*paths: Path) -> str:
    """The build label: when the newest of these was made (UTC). The app compares labels to tell which data is newer, so that
    a second build on one day is seen as newer than the first, and an older package is never offered."""
    newest = max(p.stat().st_mtime for p in paths)
    return datetime.datetime.fromtimestamp(newest, datetime.timezone.utc).strftime("%Y-%m-%d %H:%M")


def built(path: Path) -> str:
    """A database says itself when it was built."""
    said = meta(path, "built_utc")
    return said[:16].replace("T", " ") if said else made(path)


def gather(out: Path, which: str, parts: list, orders: Path) -> dict:
    """Puts the files in place; returns {part: build}."""
    gb = which == "gb"
    search = DATA / "mapsearch" / ("search.sqlite" if gb else "search-devon.sqlite")
    pmtiles = DATA / "mapsearch" / ("gb.pmtiles" if gb else "gb-devon.pmtiles")
    pois = DATA / which / "pois.sqlite"
    routing = DATA / "routing/gb"
    builds = {}
    if "map" in parts:
        place(pmtiles, out / "map/map.pmtiles")
        builds["map"] = made(pmtiles)
    if "search" in parts:
        place(search, out / "search/search.sqlite")
        builds["search"] = built(search)
    if "places" in parts:
        place(pois, out / "places/pois.sqlite")
        builds["places"] = built(pois)
    if "routing" in parts:
        for tile in (routing / "tiles").rglob("*.gph.gz"):
            name = tile.relative_to(routing / "tiles")
            if gb or touches(name.as_posix(), DEVON):
                place(tile, out / "routing/tiles" / name)
        for name in ROUTING_FILES:
            place((routing if name == "valhalla.android.json" else orders) / name, out / "routing" / name)
        tiles = out / "routing/tiles.json"
        builds["routing"] = json.loads(tiles.read_text())["osm_build"]
    if "closures" in parts:
        check_closures(orders)
        used = [p for name in CLOSURE_FILES if (p := orders / name).exists() or (p := orders / name.removesuffix(".gz")).exists()]
        for name in CLOSURE_FILES:
            if (orders / name).exists():
                place(orders / name, out / "closures" / name)
            else:  # an unpacked one will do
                (out / "closures" / name).write_bytes(gzip.compress((orders / name.removesuffix(".gz")).read_bytes()))
        builds["closures"] = made(*used)
    if "trails" in parts:  # only from a folder that has been checked and approved
        for name in ("trails.sqlite", "trail-orders.json"):
            place(TRAILS / name, out / "trails" / name)
        builds["trails"] = made(TRAILS / "trails.sqlite", TRAILS / "trail-orders.json")
    if "zones" in parts:
        place(DATA / "zones/zones.json", out / "zones/zones.json")
        builds["zones"] = made(DATA / "zones/zones.json")
    if "voice" in parts:  # made by make_voice.py
        check_clips()
        for file in (DATA / "voice").rglob("*"):
            if file.is_file() and not file.name.startswith("male."):  # the northern man of the first package
                place(file, out / "voice" / file.relative_to(DATA / "voice"))
        builds["voice"] = made(DATA / "voice/female.onnx", *(DATA / "voice/clips").glob("*.bin"))
    return builds


def check_clips():
    """Stops when a sentence of the app, a limit figure of the data included, has no clip."""
    listed = Path(__file__).resolve().parents[1] / "guidance/build/clips.tsv"
    if not listed.exists():
        sys.exit("run the tests FixedSpeechTest and LimitFiguresTest first: they write the list of sentences")
    wanted = {row.split("\t")[0] for row in listed.read_text(encoding="utf8").splitlines() if row}
    for voice in ("alice", "emma", "isabella", "lily", "daniel", "fable", "george", "lewis"):
        have = {row.split("\t")[0] for row in (DATA / f"voice/clips/{voice}.tsv").read_text(encoding="utf8").splitlines()[1:]}
        if wanted - have:
            sys.exit(f"{voice} has no clip of {len(wanted - have)} sentences, such as {sorted(wanted - have)[:3]}: run make_voice.py and pack_voice.py")


def check_closures(folder: Path):
    """The pipeline's own sums, where it made any."""
    listed = folder / "orders-manifest.json"
    if listed.exists():
        for name, want in json.loads(listed.read_text(encoding="utf8"))["files"].items():
            if digest(folder / name) != want["sha256"]:
                sys.exit(f"{name} doesn't match orders-manifest.json: rebuild the closures first")


def digest(path: Path) -> str:
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("out", type=Path)
    ap.add_argument("--set", choices=["gb", "devon"], default="gb")
    ap.add_argument("--parts", default="map,search,places,routing,closures,voice,trails,zones")
    ap.add_argument("--orders", type=Path, default=DATA / "routing/gb")
    a = ap.parse_args()
    if a.out.exists():
        sys.exit(f"{a.out} already exists")
    builds = gather(a.out, a.set, a.parts.split(","), a.orders)
    parts = []
    for part, build in builds.items():
        root = a.out / part
        files = [{"path": f.relative_to(root).as_posix(), "bytes": f.stat().st_size, "sha256": digest(f)}
                 for f in sorted(root.rglob("*")) if f.is_file()]
        parts.append({"id": part, "build": build, "files": files})
        print(f"{part:10s} {build:20s} {len(files):5d} files {sum(f['bytes'] for f in files) / 1e6:9.1f} MB")
    manifest = {"format": 1, "created": datetime.date.today().isoformat(), "parts": parts}
    # Last, so that a folder with a manifest is a complete one.
    (a.out / "manifest.json").write_text(json.dumps(manifest), encoding="utf8")
    print(f"{'total':10s} {sum(f['bytes'] for p in parts for f in p['files']) / 1e6:.1f} MB in {a.out}")


if __name__ == "__main__":
    main()
