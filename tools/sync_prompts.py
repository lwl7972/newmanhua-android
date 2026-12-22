"""从原 web 项目只读同步生图模板与违禁词表，保证 Android 端逐字一致。

用法：python tools/sync_prompts.py [原 web 项目路径]
"""
import json
import re
import shutil
import sys
from pathlib import Path

WEB = Path(sys.argv[1] if len(sys.argv) > 1 else r"D:/work/gitee/newmanhua")
OUT = Path(__file__).resolve().parent.parent / "app/src/main/assets"

src = (WEB / "server/src/desktopTemplates.ts").read_text(encoding="utf-8")
targets = {
    "DESKTOP_CHARACTER_SHEET_PROMPT": "prompts/character_sheet.txt",
    "DESKTOP_SCENE_PROMPT": "prompts/scene.txt",
    "DESKTOP_SHOT_IMAGE_PROMPT": "prompts/shot.txt",
}
for name, rel in targets.items():
    m = re.search(rf'export const {name}\s*=\s*"((?:[^"\\]|\\.)*)"', src)
    if not m:
        raise SystemExit(f"未找到模板常量 {name}")
    text = json.loads('"' + m.group(1) + '"')
    dst = OUT / rel
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_text(text, encoding="utf-8")
    print(f"{name} -> {rel} ({len(text)} 字)")

banned = WEB / "data/banned-words.txt"
if banned.exists():
    shutil.copyfile(banned, OUT / "banned-words.txt")
    print(f"banned-words.txt -> banned-words.txt")
