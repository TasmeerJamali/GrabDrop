"""Copies the release APKs and the desktop companion into dist/ and writes SHA256SUMS.txt.

Usage: package_dist.py ROOT VERSION [--keep]. With --keep, the earlier versions' APKs and zips stay
(and stay in SHA256SUMS.txt); only the unpacked companion is replaced by this version's."""
import hashlib
import pathlib
import shutil
import sys
import zipfile

root = pathlib.Path(sys.argv[1])
version = sys.argv[2]
keep = "--keep" in sys.argv[3:]
dist = root / "dist"
apks = root / "app" / "build" / "outputs" / "apk" / "release"
cli_zip = root / "cli" / "build" / "distributions" / "grabdrop.zip"

# Start from an empty dist/ (only files this script made ever live there), or, with --keep, from the
# earlier versions' files.
if dist.exists():
    for p in dist.iterdir():
        if keep and p.is_file() and p.name != "SHA256SUMS.txt":
            continue
        shutil.rmtree(p) if p.is_dir() else p.unlink()
dist.mkdir(exist_ok=True)

outputs = {
    f"GrabDrop-{version}-arm64.apk": apks / "app-arm64-v8a-release.apk",
    f"GrabDrop-{version}-universal.apk": apks / "app-universal-release.apk",
}
for name, src in outputs.items():
    shutil.copyfile(src, dist / name)

# The companion, unpacked and ready to run: dist/grabdrop-cli/bin/grabdrop(.bat).
with zipfile.ZipFile(cli_zip) as z:
    for info in z.infolist():
        rel = pathlib.PurePosixPath(info.filename)
        parts = rel.parts[1:]  # drop the top-level "grabdrop/" folder
        if not parts:
            continue
        target = dist / "grabdrop-cli" / pathlib.Path(*parts)
        if info.is_dir():
            target.mkdir(parents=True, exist_ok=True)
        else:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(z.read(info))
shutil.copyfile(cli_zip, dist / f"grabdrop-cli-{version}.zip")

lines = []
for p in sorted(dist.iterdir()):
    if p.is_file():
        lines.append(f"{hashlib.sha256(p.read_bytes()).hexdigest()}  {p.name}")
(dist / "SHA256SUMS.txt").write_bytes(("\n".join(lines) + "\n").encode("utf-8"))
for line in lines:
    print(line)
for p in sorted(dist.rglob("*")):
    if p.is_file():
        print(f"{p.stat().st_size:>11,}  {p.relative_to(dist)}")
