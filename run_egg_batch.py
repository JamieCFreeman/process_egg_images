#!/usr/bin/env python3
"""Run the Fiji egg-measurement batch script on macOS using standard Python."""
import argparse
import csv
import math
import os
from pathlib import Path
import plistlib
import selectors
import signal
import subprocess
import sys


def executable(path):
    return path.is_file() and os.access(path, os.X_OK)


def find_fiji(location):
    candidates = (
        [location.expanduser()]
        if location
        else [Path("/Applications/Fiji.app"), Path.home() / "Applications/Fiji.app"]
    )
    for candidate in candidates:
        if executable(candidate):
            return candidate.absolute()
        macos = candidate / "Contents" / "MacOS"
        info = candidate / "Contents" / "Info.plist"
        if info.is_file():
            with info.open("rb") as handle:
                name = plistlib.load(handle).get("CFBundleExecutable")
            if name and executable(macos / name):
                return (macos / name).absolute()
        for folder in (macos, candidate):
            for name in ("fiji-macos", "fiji-macos-arm64", "fiji-macos-x64", "ImageJ-macosx"):
                if executable(folder / name):
                    return (folder / name).absolute()
    raise FileNotFoundError("Fiji launcher not found. Pass --fiji with the path to Fiji.app or its executable.")


def crop(value):
    try:
        x, y, width, height = map(int, value.split(":"))
        if min(x, y) < 0 or min(width, height) < 1:
            raise ValueError
    except ValueError:
        raise argparse.ArgumentTypeError("Use x:y:width:height in original image pixels.") from None
    return f"{x}:{y}:{width}:{height}"


def fiji_string(value):
    # SciJava parses quoted values inside one comma-delimited argument.
    value = str(value)
    if '"' in value or "\n" in value or "\r" in value:
        raise ValueError("Fiji parameter paths cannot contain double quotes or line breaks.")
    return f'"{value}"'


def stop_fiji(process):
    for sig in (signal.SIGTERM, signal.SIGKILL):
        try:
            os.killpg(process.pid, sig)
        except ProcessLookupError:
            break
        try:
            process.wait(timeout=2)
            return
        except subprocess.TimeoutExpired:
            pass
    process.wait(timeout=2)


def run_fiji(command, output, previous):
    # Fiji prints this line after closing the CSV and writing the overlays.
    # Wait for that signal because the CSV already exists during processing.
    with subprocess.Popen(
        command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True
    ) as process:
        pending = b""
        results = None
        try:
            with selectors.DefaultSelector() as selector:
                selector.register(process.stdout, selectors.EVENT_READ)
                while results is None:
                    if not selector.select(timeout=0.25):
                        if process.poll() is not None:
                            break
                        continue
                    chunk = os.read(process.stdout.fileno(), 65536)
                    if not chunk:
                        break
                    *lines, pending = (pending + chunk).split(b"\n")
                    for raw in lines:
                        line = raw.decode("utf-8", errors="replace")
                        print(line, flush=True)
                        _, marker, name = line.partition("Results: ")
                        if marker:
                            path = Path(name.rstrip("\r")).resolve()
                            if (
                                path.name == "egg_measurements.csv"
                                and path.parent.name.startswith("egg-batch-")
                                and path.parent.parent == output
                                and path not in previous
                                and path.is_file()
                            ):
                                results = path
                if pending:
                    print(pending.decode("utf-8", errors="replace"), flush=True)

            if results is None:
                return_code = process.wait()
            else:
                try:
                    return_code = process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    stop_fiji(process)
                    return results
            if return_code:
                raise subprocess.CalledProcessError(return_code, command)
            return results
        except BaseException:
            if process.poll() is None:
                stop_fiji(process)
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fiji", type=Path, help="Fiji.app or launcher executable")
    parser.add_argument("--script", type=Path, default=Path(__file__).with_name("egg_batch_fiji.groovy"))
    parser.add_argument("--calibration", type=Path, required=True, help="checkerboard image")
    parser.add_argument("--eggs", type=Path, required=True, help="folder of egg TIFFs")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--square-um", type=float, required=True, help="verified width of one checkerboard square")
    parser.add_argument("--egg-box", type=crop, help="shared crop in x:y:width:height format")
    parser.add_argument("--calibration-box", type=crop, help="optional checkerboard crop in x:y:width:height format")
    parser.add_argument("--opening-radius", type=float, default=0, help="pixels (0 chooses automatically)")
    args = parser.parse_args()

    if not math.isfinite(args.square_um) or args.square_um <= 0:
        parser.error("--square-um must be positive and finite")
    if not math.isfinite(args.opening_radius) or args.opening_radius < 0:
        parser.error("--opening-radius must be finite and nonnegative")

    try:
        fiji = find_fiji(args.fiji)
        script = args.script.expanduser().resolve()
        calibration = args.calibration.expanduser().resolve()
        eggs = args.eggs.expanduser().resolve()
        output = args.output.expanduser().resolve()
        if not script.is_file():
            raise FileNotFoundError(f"Groovy script not found: {script}. Put it next to this file or pass --script.")
        if not calibration.is_file():
            raise FileNotFoundError(f"Checkerboard image not found: {calibration}")
        if not eggs.is_dir():
            raise FileNotFoundError(f"Egg image folder not found: {eggs}")

        parameters = [
            f"calibration={fiji_string(calibration)}",
            f"eggs={fiji_string(eggs)}",
            f"output={fiji_string(output)}",
            f"squareUm={args.square_um}",
            f"openingRadius={args.opening_radius}",
        ]
        if args.egg_box:
            parameters.append(f"eggBox={fiji_string(args.egg_box)}")
        if args.calibration_box:
            parameters.append(f"calibrationBox={fiji_string(args.calibration_box)}")

        pattern = "egg-batch-*/egg_measurements.csv"
        previous = set(output.glob(pattern))
        results = run_fiji([str(fiji), "--headless", "--run", str(script), ",".join(parameters)], output, previous)
        if results is None:
            created = set(output.glob(pattern)) - previous
            if len(created) != 1:
                raise RuntimeError(f"Expected one new measurement CSV, found {len(created)}. Check Fiji's output above.")
            results = created.pop()

        with results.open(encoding="utf-8", newline="") as handle:
            measured = any(row.get("status") == "ok" for row in csv.DictReader(handle))
        if not measured:
            raise RuntimeError(f"No eggs were measured. See the per-image errors in {results}")
        print(f"Measurement CSV: {results}")
    except KeyboardInterrupt:
        print("Egg batch interrupted.", file=sys.stderr)
        return 130
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError, plistlib.InvalidFileException) as error:
        print(f"Egg batch failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
