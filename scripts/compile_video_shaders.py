#!/usr/bin/env python3
"""Extract and compile the exact Kotlin raw-string fragment shaders."""
from pathlib import Path
import re
import subprocess
import textwrap

SOURCE = Path("app/src/main/java/com/example/snaphq/video/VideoOptimizer.kt")
PHOTO_SOURCE = Path("app/src/main/java/com/example/snaphq/PhotoOptimizer.kt")
PHOTO_NAMES = ("FINAL_GRADE_SHADER",)
NAMES = (
    "PYR_RECON_BAND_SHADER",
    "CLARITY_GRADE_SHADER",
    "GUIDED_BF_INIT_SHADER",
    "GUIDED_BF_BOX_SHADER",
    "GUIDED_BF_COMBINE_SHADER",
    "TEMPORAL_SSIM_SHADER",
    "CLARITY_GRADE_LEGACY_SHADER",
    "TEMPORAL_SSIM_LEGACY_SHADER",
    "FINAL_ACUTANCE_SHADER",
)

failed = False

for source_path, names in ((SOURCE, NAMES), (PHOTO_SOURCE, PHOTO_NAMES)):
    source = source_path.read_text(encoding="utf-8")
    for name in names:
        pattern = (
            r"private\s+val\s+" + re.escape(name)
            + r'\s*=\s*"""(.*?)""".trimIndent\(\)'
        )
        match = re.search(pattern, source, re.DOTALL)
        if not match:
            print(f"ERROR: could not extract {name}", flush=True)
            failed = True
            continue

        raw = match.group(1)
        if re.search(r"\$(?:[A-Za-z_]|\{)", raw):
            print(f"ERROR: {name} contains Kotlin interpolation; refusing non-runtime-equivalent extraction", flush=True)
            failed = True
            continue

        # Kotlin trimIndent removes the common indentation and surrounding blank lines.
        shader = textwrap.dedent(raw).strip("\n") + "\n"
        path = Path(f"/tmp/{name}.frag")
        path.write_text(shader, encoding="utf-8")
        print(f"===== {name}: glslangValidator -S frag {path} =====", flush=True)
        result = subprocess.run(
            ["glslangValidator", "-S", "frag", str(path)],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
        )
        print("----- stdout -----", flush=True)
        print(result.stdout, end="", flush=True)
        print("----- stderr -----", flush=True)
        print(result.stderr, end="", flush=True)
        print(f"----- exit code: {result.returncode} -----", flush=True)
        if result.returncode != 0:
            failed = True

raise SystemExit(1 if failed else 0)
