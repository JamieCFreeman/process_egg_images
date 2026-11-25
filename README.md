# Fly egg measurements

This pipeline measures one fly egg per TIFF. `run_egg_batch.py` launches Fiji headlessly and passes the settings to `egg_batch_fiji.groovy`. Fiji measures the checkerboard once to calculate µm/px, then segments the egg body in each image. It uses a morphological opening to remove thin dorsal appendages and measures the resulting outline. Length is the longest span across the body. Maximum width is the widest cross-section perpendicular to that span.

## Run a batch

Install Fiji and Python 3 on macOS or Linux, and keep the two scripts together. The Python launcher uses the standard library. Use a checkerboard photo with several visible squares, taken at the same optical magnification and camera capture settings as the egg TIFFs.

From the scripts' folder, run the example below. Replace the paths and use the verified width of a square on your target. The example uses full-frame segmentation and the 35 px radius tested on the 6E images.

```bash
python3 run_egg_batch.py \
  --fiji "$HOME/apps/Fiji/fiji" \
  --calibration "$HOME/egg_data/calibration.tif" \
  --eggs "$HOME/egg_data/6E" \
  --output "$HOME/egg_output" \
  --square-um 500 \
  --opening-radius 35
```

## Command-line arguments

| Argument | Required | Meaning |
|---|---|---|
| `--calibration PATH` | Yes | Path to the checkerboard image used to calculate the pixel scale. |
| `--eggs DIR` | Yes | Folder containing egg `.tif` or `.tiff` files. Only the top-level folder is scanned, and the specified calibration file is skipped if it is in that folder. |
| `--output DIR` | Yes | Parent folder for the results. Each run creates a new `egg-batch-*` subfolder. |
| `--square-um N` | Yes | Verified width of **one checkerboard square** in micrometers. |
| `--fiji PATH` | On Linux or for a custom install | Path to the Linux launcher executable or the macOS `Fiji.app` bundle. On Mac, the wrapper checks `/Applications/Fiji.app` and `~/Applications/Fiji.app` by default. |
| `--script PATH` | No | Path to the Groovy script. Defaults to `egg_batch_fiji.groovy` beside the Python launcher. |
| `--egg-box X:Y:W:H` | No | One shared crop for all egg TIFFs, measured in original pixels from the upper-left corner. Omit it to process the full frame. If used, leave dark margin around the entire egg. |
| `--calibration-box X:Y:W:H` | No | Crop for the checkerboard image only, in the same pixel format. Use it to exclude labels or markings. Defaults to the full calibration frame. |
| `--opening-radius PX` | No | Controls how aggressively thin projections are removed. The default `0` chooses about 5% of the region's shorter side. For these full-size TIFFs, use an explicit radius. The automatic full-frame radius was large enough to erase the eggs in the 6E batch. |
| `-h`, `--help` | No | Show the command-line help. |

## Review the results

Each run writes `egg_measurements.csv`, `checkerboard_overlay.png`, and an `overlays/` folder. The CSV records projected area in µm², perimeter, length and maximum width in µm, the calibration scale, and a status for each TIFF. Failed images have an explanation in the `message` column.

Check that the calibration line follows the checkerboard and that the egg overlays follow the body without including the appendages or nearby debris. If the CSV reports that a region touches the crop edge, widen the crop or omit `--egg-box` and use an explicit opening radius.
