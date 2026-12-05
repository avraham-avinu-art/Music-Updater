"""Compatibility entry point: share exactly the same measurement and acceptance rules."""
import runpy,sys
sys.argv.append("--upgrade")
runpy.run_path("scripts/native-runtime/measure.py",run_name="__main__")
