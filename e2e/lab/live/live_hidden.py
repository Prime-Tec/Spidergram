"""Live Test DC suite 1: hidden-members supergroup (mandatory 30.12.2026)."""
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.exit(subprocess.call(["node", os.path.join(HERE, "live_runner.mjs"), "--suite", "hidden"]))
