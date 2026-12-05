#!/usr/bin/env python3
"""Переносит из RuVoice 1.1.4 только словарные части silero_ru.json в ruonix.

Зачем: у ruonix свой silero_ru.json (5 штатных голосов, свой bases), а в 1.1.4
обновились встроенные словари ударений: homodict, phrases, gram (аудит 12.2026).
Копировать файл целиком нельзя — потеряются speakers/bases форка.

    python patches/v1.1.4/merge_silero_ru.py            # только показать, что изменится
    python patches/v1.1.4/merge_silero_ru.py --apply    # записать файл
"""
import json
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TARGET = ROOT / "app/src/main/assets/silero/silero_ru.json"
GIT = "C:/Program Files/Git/cmd/git.exe"
UPSTREAM = "v1.1.4"
KEYS = ("homodict", "phrases", "gram")


def upstream() -> dict:
    out = subprocess.run(
        [GIT, "show", f"{UPSTREAM}:app/src/main/assets/silero/silero_ru.json"],
        cwd=ROOT, capture_output=True, check=True,
    ).stdout
    return json.loads(out.decode("utf-8"))


def main() -> int:
    if not TARGET.exists():
        print(f"нет файла {TARGET}")
        return 1
    local = json.loads(TARGET.read_text(encoding="utf-8"))
    up = upstream()
    changed = False
    for key in KEYS:
        old, new = local.get(key), up.get(key)
        if new is None:
            print(f"{key}: в {UPSTREAM} нет — пропускаю")
            continue
        added = sorted(set(new) - set(old or {}))
        removed = sorted(set(old or {}) - set(new))
        fixed = sorted(k for k in set(old or {}) & set(new) if old[k] != new[k])
        print(f"{key}: было {len(old or {})}, станет {len(new)} "
              f"(+{len(added)} / -{len(removed)} / правок {len(fixed)})")
        if old != new:
            local[key] = new
            changed = True
    # speakers/bases и прочее форка не трогаем
    if "--apply" in sys.argv:
        if changed:
            TARGET.write_text(json.dumps(local, ensure_ascii=False, separators=(",", ":")),
                              encoding="utf-8")
            print(f"записано: {TARGET}")
        else:
            print("изменений нет")
    else:
        print("dry-run; для записи добавьте --apply")
    return 0


if __name__ == "__main__":
    sys.exit(main())
