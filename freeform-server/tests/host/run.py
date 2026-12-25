#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 AlphaDroid
# SPDX-License-Identifier: Apache-2.0
"""Compiles the window's pure motion model with its host tests, outside the ROM tree.

Usage: python3 freeform-server/tests/host/run.py /path/to/android /path/to/scratch
"""
from pathlib import Path
import os, subprocess, sys, tempfile

root, scratch = (Path(a).resolve() for a in sys.argv[1:3])
if scratch == root or root in scratch.parents:
    raise SystemExit("Host output must be outside the ROM tree")
scratch.mkdir(parents=True, exist_ok=True)
here = Path(__file__).resolve().parent
ui = here.parents[1] / "src/main/java/com/libremobileos/freeform/server/ui"
jdk = root / "prebuilts/jdk/jdk21/linux-x86"
with tempfile.TemporaryDirectory(prefix="freeform-host-", dir=scratch) as out:
    jar = Path(out) / "test.jar"
    subprocess.run([str(root / "external/kotlinc/bin/kotlinc"), str(ui / "CardModel.kt"),
                    str(here / "CardModelTest.kt"), "-jvm-target", "17", "-include-runtime",
                    "-d", str(jar)], cwd=out, env={**os.environ, "JAVA_HOME": str(jdk)}, check=True)
    subprocess.run([str(jdk / "bin/java"), "-jar", str(jar)], cwd=out, check=True)
