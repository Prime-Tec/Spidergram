"""Live Test DC suite 2: DM v2, groups/migration/kick/forum, ghost mode, offline relay + return + forward, backup."""
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.exit(subprocess.call(["node", os.path.join(HERE, "live_runner.mjs"), "--suite", "core"]))
