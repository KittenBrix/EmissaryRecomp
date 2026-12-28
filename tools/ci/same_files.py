#!/usr/bin/env python3
"""Dates of files a fresh runner has anew, so Ninja reuses a restored build folder (game_code.py cache-restore).

A checkout's files are dated when they were checked out: newer than every object of the restored build, so everything
made from them compiled again, changed or not.

    same_files.py record --root brawlonline --out build/checkout.json core dolphin/Externals   # after a build
    same_files.py restore --root brawlonline --from build/checkout.json                        # before the next
    same_files.py old <folder>      # a pinned tool (the NDK of one version): its files never change

restore gives a file with the recorded content the date it had in that build (the very same: Clang's precompiled headers
hold the dates of what they include). One whose content changed, or that is new, keeps its date, so what is made from it is
made again. No record: nothing is touched, and all of it is made again. old: one date for good, 2000-01-01.
"""
import argparse
import hashlib
import json
import os
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

OLD = 946684800  # 2000-01-01


def files(folder):
    for base, dirs, names in os.walk(folder):
        dirs[:] = [d for d in dirs if d != '.git']
        for name in names:
            path = Path(base, name)
            if name != '.git' and path.is_file() and not path.is_symlink():
                yield path


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def digests(root, paths):
    with ThreadPoolExecutor(8) as pool:
        return dict(zip((p.relative_to(root).as_posix() for p in paths), pool.map(digest, paths)))


def record(args):
    paths = [p for folder in args.folders for p in files(args.root / folder)]
    found = {name: [value, (args.root / name).stat().st_mtime_ns] for name, value in digests(args.root, paths).items()}
    args.out.write_text(json.dumps(found, sort_keys=True))
    print(f'{args.out}: {len(paths)} files of {args.root}')


def restore(args):
    if not args.record.is_file():
        print(f'{args.record}: none, so nothing of {args.root} is taken as built')
        return
    before = json.loads(args.record.read_text())
    now = digests(args.root, [args.root / name for name in before if (args.root / name).is_file()])
    same = [name for name, value in now.items() if value == before[name][0]]
    for name in same:
        os.utime(args.root / name, ns=(before[name][1],) * 2)
    changed = sorted(before.keys() - set(same))
    print(f'{args.root}: {len(same)} files as in the restored build, {len(changed)} changed or gone')
    for name in changed[:20]:
        print(f'  {name}')


def old(args):
    count = 0
    for path in files(args.folder):
        os.utime(path, (OLD, OLD))
        count += 1
    print(f'{args.folder}: {count} files')


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest='command', required=True)
    p = sub.add_parser('record')
    p.add_argument('--root', type=Path, required=True)
    p.add_argument('--out', type=Path, required=True)
    p.add_argument('folders', nargs='+')
    p.set_defaults(run=record)
    p = sub.add_parser('restore')
    p.add_argument('--root', type=Path, required=True)
    p.add_argument('--from', dest='record', type=Path, required=True)
    p.set_defaults(run=restore)
    p = sub.add_parser('old')
    p.add_argument('folder', type=Path)
    p.set_defaults(run=old)
    args = parser.parse_args()
    args.run(args)


if __name__ == '__main__':
    sys.exit(main())
