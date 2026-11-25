// Run using Fiji --headless --run. Input crops are in original image pixels.
#@ String calibration
#@ String eggs
#@ String output
#@ Double squareUm
#@ String (value="", persist=false) eggBox
#@ String (value="", persist=false) calibrationBox
#@ Double (value=0.0, persist=false) openingRadius

import groovy.transform.CompileStatic
import ij.IJ
import ij.ImagePlus
import ij.gui.Line
import ij.gui.PolygonRoi
import ij.gui.Roi
import ij.gui.Wand
import ij.plugin.filter.RankFilters
import ij.process.AutoThresholder
import ij.process.ByteProcessor
import java.awt.Color
import java.awt.Rectangle

import ij.WindowManager
import ij.macro.Interpreter
import javax.imageio.ImageIO
import java.awt.BasicStroke
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Line2D
import java.awt.image.BufferedImage
import java.nio.file.Files

@CompileStatic
class EggBodyMeasurement {
    Roi outline
    Line lengthLine
    Line widthLine
    double area
    double perimeter
    double length
    double width
    double radius
    int threshold
    String unit

    static EggBodyMeasurement measure(ImagePlus image, Rectangle box, double radius, double pixelSize) {
        if (box.width < 20 || box.height < 20)
            throw new IllegalArgumentException('Draw a larger rectangle around the whole egg and some dark agar.')
        if (radius == 0)
            radius = Math.max(2.0d, Math.round(0.05d * Math.min(box.width, box.height)) as double)

        // A camera TIFF can carry print-resolution metadata, so use the
        // checkerboard value supplied by the user for square image pixels.
        double scale = pixelSize > 0 ? pixelSize : 1d

        def working = image.getProcessor().duplicate()
        working.setRoi(box)
        ByteProcessor mask = (ByteProcessor) working.crop().convertToByte(true)
        mask.blurGaussian(1.5d)
        int threshold = new AutoThresholder().getThreshold(AutoThresholder.Method.Otsu, mask.getHistogram())
        mask.threshold(threshold)

        // Opening removes narrow projections while retaining the broader body.
        def filters = new RankFilters()
        filters.rank(mask, radius, RankFilters.MIN)
        filters.rank(mask, radius, RankFilters.MAX)
        // Close small gaps in the body edge after the appendages are removed.
        double closingRadius = Math.max(1d, 0.85d * radius)
        filters.rank(mask, closingRadius, RankFilters.MAX)
        filters.rank(mask, closingRadius, RankFilters.MIN)

        int seed = largestInteriorComponent(mask)
        def wand = new Wand(mask)
        wand.autoOutline(seed % mask.getWidth(), Math.floorDiv(seed, mask.getWidth()), 255d, 255d, Wand.FOUR_CONNECTED)
        if (wand.npoints < 3)
            throw new IllegalArgumentException('Could not trace the egg body. Check the rectangle and opening radius.')
        def localOutline = new PolygonRoi(wand.xpoints, wand.ypoints, wand.npoints, Roi.TRACED_ROI)
        def outline = localOutline.getFloatPolygon()
        mask.setRoi(localOutline)
        double area = mask.getStats().pixelCount * scale * scale
        double perimeter = localOutline.getLength() * scale

        // ImageJ returns the two endpoints of the maximum Feret diameter in pixels.
        double[] feret = localOutline.getFeretValues()
        double x0 = feret[8], y0 = feret[9], x1 = feret[10], y1 = feret[11]
        double length = Math.hypot(x1 - x0, y1 - y0)
        double ux = (x1 - x0) / length, uy = (y1 - y0) / length

        // Rotate the polygon into (along-axis, across-axis) coordinates.
        // Sweep perpendicular cross-sections every half pixel and keep the longest interior chord.
        int count = outline.npoints
        double[] along = new double[count], across = new double[count]
        for (int i = 0; i < count; i++) {
            double dx = outline.xpoints[i] - x0, dy = outline.ypoints[i] - y0
            along[i] = dx * ux + dy * uy
            across[i] = dy * ux - dx * uy
        }
        double[] crossings = new double[count]
        double width = 0, widestAt = 0, near = 0, far = 0
        for (double position = 0.25d; position < length; position += 0.5d) {
            int hits = 0
            for (int i = 0, j = count - 1; i < count; j = i++) {
                if ((along[i] > position) == (along[j] > position))
                    continue
                double fraction = (position - along[j]) / (along[i] - along[j])
                crossings[hits++] = across[j] + fraction * (across[i] - across[j])
            }
            Arrays.sort(crossings, 0, hits)
            for (int i = 1; i < hits; i += 2) {
                double chord = crossings[i] - crossings[i - 1]
                if (chord > width) {
                    width = chord
                    widestAt = position
                    near = crossings[i - 1]
                    far = crossings[i]
                }
            }
        }
        if (width == 0)
            throw new IllegalArgumentException('Could not find a width across the traced body.')

        localOutline.translate(box.x, box.y)
        double wx = box.x + x0 + widestAt * ux, wy = box.y + y0 + widestAt * uy
        return new EggBodyMeasurement(
            outline: localOutline,
            lengthLine: new Line(box.x + x0, box.y + y0, box.x + x1, box.y + y1),
            widthLine: new Line(wx - near * uy, wy + near * ux, wx - far * uy, wy + far * ux),
            area: area,
            perimeter: perimeter,
            length: length * scale,
            width: width * scale,
            radius: radius,
            threshold: threshold,
            unit: pixelSize > 0 ? 'um' : 'px'
        )
    }

    private static int largestInteriorComponent(ByteProcessor mask) {
        int width = mask.getWidth(), height = mask.getHeight()
        byte[] pixels = (byte[]) mask.getPixels()
        boolean[] visited = new boolean[pixels.length]
        int[] queue = new int[pixels.length]
        int bestSeed = -1, bestSize = 0
        boolean bestTouchesBorder = false
        for (int seed = 0; seed < pixels.length; seed++) {
            if (pixels[seed] == 0 || visited[seed])
                continue
            queue[0] = seed
            visited[seed] = true
            int tail = 1
            boolean touchesBorder = false
            for (int head = 0; head < tail; head++) {
                int p = queue[head]
                int x = p % width, y = Math.floorDiv(p, width)
                if (x == 0 || y == 0 || x == width - 1 || y == height - 1)
                    touchesBorder = true
                if (x > 0) tail = enqueue(p - 1, pixels, visited, queue, tail)
                if (x < width - 1) tail = enqueue(p + 1, pixels, visited, queue, tail)
                if (y > 0) tail = enqueue(p - width, pixels, visited, queue, tail)
                if (y < height - 1) tail = enqueue(p + width, pixels, visited, queue, tail)
            }
            if (tail > bestSize) {
                bestSize = tail
                bestSeed = seed
                bestTouchesBorder = touchesBorder
            }
        }
        if (bestSize < 20 || bestTouchesBorder)
            throw new IllegalArgumentException('The largest bright region is missing or touches the rectangle edge. Include the whole egg with a dark margin and exclude bright debris.')
        return bestSeed
    }

    private static int enqueue(int p, byte[] pixels, boolean[] visited, int[] queue, int tail) {
        if (pixels[p] == 0 || visited[p]) return tail
        visited[p] = true
        queue[tail] = p
        return tail + 1
    }

}

String calibrationMacro = '''
// Open a single checkerboard image, then run this macro.
// Optionally draw a rectangle inside the board to exclude labels and borders.
requires("1.53");
getSelectionBounds(left, top, width, height);
if (selectionType() != 0) {
    left = 0;
    top = 0;
    width = getWidth();
    height = getHeight();
}
pitch = VERIFIED_PITCH;
if (pitch <= 0)
    return "ERROR: Enter the square width in micrometers from the target documentation.";

stride = maxOf(1, floor(maxOf(width, height) / 400) + 1);
columns = floor((width - 1) / stride) + 1;
rows = floor((height - 1) / stride) + 1;
radius = maxOf(2, round(0.012 * minOf(columns, rows)));
if (minOf(columns, rows) < 30)
    return "ERROR: Use a larger region containing several full squares.";

size = columns * rows;
samples = newArray(size);
for (y = 0; y < rows; y++) {
    showProgress(y, rows);
    for (x = 0; x < columns; x++)
        samples[y*columns + x] = getValue(left+x*stride, top+y*stride);
}
Array.getStatistics(samples, low, high, average, deviation);
if (high == low)
    return "ERROR: No intensity contrast found in the selected region.";

gate = 0.30 * (high - low);
saddles = newArray(size);
// At a checkerboard intersection, diagonally opposite quadrants agree.
for (y = radius; y < rows-radius; y++) {
    for (x = radius; x < columns-radius; x++) {
        tl = samples[(y-radius)*columns + x-radius];
        tr = samples[(y-radius)*columns + x+radius];
        bl = samples[(y+radius)*columns + x-radius];
        br = samples[(y+radius)*columns + x+radius];
        index = y*columns + x;
        if (minOf(tl, br) - maxOf(tr, bl) > gate)
            saddles[index] = 1;
        if (minOf(tr, bl) - maxOf(tl, br) > gate)
            saddles[index] = 2;
    }
}

// Use each connected saddle region's centroid as an intersection.
queue = newArray(size);
cornerX = newArray(250);
cornerY = newArray(250);
cornerCount = 0;
neighbors = newArray(-1, 1, -columns, columns);
for (index = 0; index < size; index++) {
    sign = saddles[index];
    if (sign == 0)
        continue;
    queue[0] = index;
    saddles[index] = 0;
    tail = 1;
    sumX = 0;
    sumY = 0;
    for (head = 0; head < tail; head++) {
        point = queue[head];
        sumX += point % columns;
        sumY += floor(point / columns);
        for (k = 0; k < 4; k++) {
            neighbor = point + neighbors[k];
            if (saddles[neighbor] == sign) {
                saddles[neighbor] = 0;
                queue[tail++] = neighbor;
            }
        }
    }
    if (tail < maxOf(3, 0.30*radius*radius) || tail > 12*radius*radius)
        continue;
    if (cornerCount == cornerX.length)
        return "ERROR: Too many candidates. Select a rectangle inside the checkerboard and rerun.";
    cornerX[cornerCount] = left + stride*sumX/tail;
    cornerY[cornerCount] = top + stride*sumY/tail;
    cornerCount++;
}
if (cornerCount < 4)
    return "ERROR: Found fewer than four intersections. Use a sharp image with more of the grid visible.";

// Estimate the side length from nearest neighbors so diagonals are rejected.
nearest = newArray(cornerCount);
for (a = 0; a < cornerCount; a++) {
    nearest[a] = 1e20;
    for (b = 0; b < cornerCount; b++) {
        dx = cornerX[b] - cornerX[a];
        dy = cornerY[b] - cornerY[a];
        distance = sqrt(dx*dx + dy*dy);
        if (a != b && distance < nearest[a])
            nearest[a] = distance;
    }
}
Array.sort(nearest);
neighborPitch = nearest[floor(cornerCount/2)];

// Find a nearly horizontal row with regular spacing, favoring the image center.
tolerance = maxOf(2, 1.5*stride);
positions = newArray(cornerCount);
bestCount = 0;
bestCenter = 1e20;
for (a = 0; a < cornerCount; a++) {
    for (b = 0; b < cornerCount; b++) {
        dx = cornerX[b] - cornerX[a];
        dy = cornerY[b] - cornerY[a];
        if (dx < 8*stride || abs(dy) > 0.58*dx)
            continue;
        length = sqrt(dx*dx + dy*dy);
        ux = dx / length;
        uy = dy / length;
        count = 0;
        for (k = 0; k < cornerCount; k++) {
            px = cornerX[k] - cornerX[a];
            py = cornerY[k] - cornerY[a];
            along = px*ux + py*uy;
            if (along >= -tolerance && along <= length+tolerance &&
                abs(py*ux - px*uy) <= tolerance)
                positions[count++] = along;
        }
        if (count < maxOf(4, bestCount))
            continue;
        ordered = Array.slice(positions, 0, count);
        Array.sort(ordered);
        spacing = (ordered[count-1] - ordered[0]) / (count-1);
        if (spacing < 4*radius*stride || abs(spacing-neighborPitch) > 0.20*neighborPitch)
            continue;
        regular = 1;
        for (k = 1; k < count; k++) {
            gap = ordered[k] - ordered[k-1];
            if (abs(gap-spacing) > 0.12*spacing)
                regular = 0;
        }
        if (!regular)
            continue;
        centerDistance = abs((cornerY[a]+cornerY[b])/2 - (top+height/2));
        if (count > bestCount || centerDistance < bestCenter) {
            bestCount = count;
            bestCenter = centerDistance;
            rowX = cornerX[a] + ordered[0]*ux;
            rowY = cornerY[a] + ordered[0]*uy;
            rowLength = ordered[count-1] - ordered[0];
            rowUX = ux;
            rowUY = uy;
        }
    }
}
if (bestCount < 4)
    return "ERROR: No regular row found. Try a sharper image with the grid rows closer to horizontal.";

squarePixels = rowLength / (bestCount-1);
// The selected line shows the intersections. Measure the intensity profile
// on a parallel line inside an adjacent row, away from the shared seam.
profileSpan = -1;
for (attempt = 0; attempt < 4 && profileSpan < 0; attempt++) {
    // If the image clips a row end, omit the outermost intersection there.
    trimLeft = attempt % 2;
    trimRight = floor(attempt/2);
    usedCount = bestCount - trimLeft - trimRight;
    if (usedCount < 4)
        continue;
    usedX = rowX + trimLeft*squarePixels*rowUX;
    usedY = rowY + trimLeft*squarePixels*rowUY;
    usedLength = (usedCount-1)*squarePixels;
    for (side = 1; side >= -1 && profileSpan < 0; side -= 2) {
        x1 = usedX - 0.35*squarePixels*rowUX - side*0.35*squarePixels*rowUY;
        y1 = usedY - 0.35*squarePixels*rowUY + side*0.35*squarePixels*rowUX;
        x2 = x1 + (usedLength+0.70*squarePixels)*rowUX;
        y2 = y1 + (usedLength+0.70*squarePixels)*rowUY;
        profileSpan = measureProfile(x1, y1, x2, y2, usedCount, squarePixels);
    }
}
showProgress(1);
if (profileSpan < 0) {
    makeLine(rowX, rowY, rowX+rowLength*rowUX, rowY+rowLength*rowUY);
    return "ERROR: Found the intersection row, but neither adjacent line gave matching edge spacing. Try a row with more clear space at its ends.";
}
makeLine(usedX, usedY, usedX+usedLength*rowUX, usedY+usedLength*rowUY);

knownSpan = (usedCount-1)*pitch;
return d2s(knownSpan/profileSpan, 12);









function measureProfile(x1, y1, x2, y2, expected, cornerPitch) {
    if (minOf(x1,x2) < 0 || maxOf(x1,x2) > getWidth()-1 ||
        minOf(y1,y2) < 0 || maxOf(y1,y2) > getHeight()-1)
        return -1;
    length = sqrt(pow(x2-x1, 2) + pow(y2-y1, 2));
    steps = floor(length) + 1;
    values = newArray(steps+1);
    for (i = 0; i <= steps; i++) {
        t = i / steps;
        values[i] = getValue(x1+t*(x2-x1), y1+t*(y2-y1));
    }
    Array.getStatistics(values, low, high, average, deviation);
    threshold = (low+high)/2;
    count = 0;
    first = 0;
    last = 0;
    for (i = 1; i <= steps; i++) {
        a = values[i-1];
        b = values[i];
        if ((a < threshold && b >= threshold) ||
            (a >= threshold && b < threshold)) {
            edge = (i-1 + (threshold-a)/(b-a))*length/steps;
            if (count == 0)
                first = edge;
            if (count > 0 && abs(edge-last-cornerPitch) > 0.12*cornerPitch)
                return -1;
            last = edge;
            count++;
        }
    }
    if (count != expected || abs((last-first)/(expected-1)-cornerPitch) > 0.03*cornerPitch)
        return -1;
    return last-first;
}
'''

@CompileStatic
class BatchTools {
    static Rectangle box(String value, ImagePlus image) {
        if (!value?.trim())
            return new Rectangle(0, 0, image.getWidth(), image.getHeight())
        String[] parts = value.trim().split(':', -1)
        if (parts.length != 4)
            throw new IllegalArgumentException('Use x:y:width:height for a crop, in original image pixels.')
        int x = Integer.parseInt(parts[0])
        int y = Integer.parseInt(parts[1])
        int w = Integer.parseInt(parts[2])
        int h = Integer.parseInt(parts[3])
        if (x < 0 || y < 0 || w < 1 || h < 1 ||
            x + (long) w > image.getWidth() || y + (long) h > image.getHeight())
            throw new IllegalArgumentException('The crop is outside this image.')
        return new Rectangle(x, y, w, h)
    }

    static ImagePlus open(File file) {
        ImagePlus image = IJ.openImage(file.getAbsolutePath())
        if (image == null)
            throw new IllegalArgumentException('Could not open ' + file.getName())
        if (image.getStackSize() != 1) {
            image.close()
            throw new IllegalArgumentException('Expected a single image plane: ' + file.getName())
        }
        return image
    }

    static void preview(ImagePlus image, Rectangle box, List<Roi> marks, List<Color> colors, File file) {
        BufferedImage canvas = new BufferedImage(box.@width, box.@height, BufferedImage.TYPE_INT_RGB)
        Graphics2D g = canvas.createGraphics()
        try {
            g.drawImage(image.getProcessor().getBufferedImage(), -box.@x, -box.@y, null)
            g.translate(-box.x, -box.y)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setStroke(new BasicStroke(3.0f))
            for (int i = 0; i < marks.size(); i++) {
                Roi mark = marks.get(i)
                g.setColor(colors.get(i))
                if (mark instanceof Line) {
                    Line line = (Line) mark
                    g.draw(new Line2D.Double(line.x1d, line.y1d, line.x2d, line.y2d))
                } else {
                    g.drawPolygon(mark.getPolygon())
                }
            }
        } finally {
            g.dispose()
        }
        if (!ImageIO.write(canvas, 'png', file))
            throw new IOException('No PNG writer available.')
    }

    static void csv(Writer writer, List<?> fields) {
        writer.write(fields.collect { Object field ->
            String value = field == null ? '' : field.toString()
            '"' + value.replace('"', '""') + '"'
        }.join(',') + '\n')
    }
}

if (!Double.isFinite(squareUm) || squareUm <= 0)
    throw new IllegalArgumentException('Enter the verified width of a single checkerboard square in micrometers.')
if (!Double.isFinite(openingRadius) || openingRadius < 0)
    throw new IllegalArgumentException('Opening radius must be 0 (automatic) or positive.')

File source = new File(eggs).getCanonicalFile()
File target = new File(calibration).getCanonicalFile()
if (!source.isDirectory())
    throw new IllegalArgumentException('Egg image directory does not exist: ' + source)
if (!target.isFile())
    throw new IllegalArgumentException('Calibration image does not exist: ' + target)
File[] entries = source.listFiles()
if (entries == null)
    throw new IOException('Could not list egg images in ' + source)
List<File> images = entries.findAll { File entry ->
    entry.isFile() && entry.name.toLowerCase(Locale.ROOT) ==~ /.*\.tiff?/ && entry.canonicalFile != target
}.sort { File entry -> entry.name }
if (images.isEmpty())
    throw new IllegalArgumentException('No egg TIFFs found in ' + source)

ImagePlus calImage = BatchTools.open(target)
double pixelSize
Rectangle calCrop
Roi calibrationLine
try {
    calCrop = BatchTools.box(calibrationBox, calImage)
    calImage.setRoi(calCrop.@x, calCrop.@y, calCrop.@width, calCrop.@height)
    String result
    ImagePlus previous = WindowManager.getTempCurrentImage()
    WindowManager.setTempCurrentImage(calImage)
    try {
        result = new Interpreter().run(calibrationMacro.replace('VERIFIED_PITCH', Double.toString(squareUm)), null)
    } finally {
        WindowManager.setTempCurrentImage(previous)
    }
    if (result == null || result.startsWith('ERROR:'))
        throw new IllegalArgumentException(result ?: 'Checkerboard calibration returned no scale.')
    pixelSize = Double.parseDouble(result)
    calibrationLine = calImage.getRoi()
    if (!Double.isFinite(pixelSize) || pixelSize <= 0 || !(calibrationLine instanceof Line))
        throw new IllegalArgumentException('Could not determine a usable checkerboard scale.')

    String region = eggBox?.trim() ?: 'full frame'
    String radiusSetting = openingRadius == 0 ? 'automatic' : "${openingRadius} px"
    println "Egg settings: crop ${region}, opening radius ${radiusSetting}"

    File parent = new File(output).getCanonicalFile()
    Files.createDirectories(parent.toPath())
    File run = Files.createTempDirectory(parent.toPath(), 'egg-batch-').toFile()
    File previews = new File(run, 'overlays')
    Files.createDirectory(previews.toPath())
    BatchTools.preview(calImage, calCrop, [calibrationLine], [Color.CYAN], new File(run, 'checkerboard_overlay.png'))

    int passed = 0
    int failed = 0
    File results = new File(run, 'egg_measurements.csv')
    results.withWriter('UTF-8') { Writer writer ->
        BatchTools.csv(writer, ['file', 'status', 'message', 'calibration_file', 'square_width_um',
            'pixel_size_um_per_px', 'area_um2', 'perimeter_um', 'length_um', 'max_width_um',
            'opening_radius_px', 'threshold_8_bit', 'overlay'])
        for (File file : images) {
            ImagePlus egg = null
            try {
                egg = BatchTools.open(file)
                Rectangle crop = BatchTools.box(eggBox, egg)
                EggBodyMeasurement m = EggBodyMeasurement.measure(egg, crop, openingRadius, pixelSize)
                String name = file.name + '.png'
                BatchTools.preview(egg, crop, [m.outline, m.lengthLine, m.widthLine],
                    [new Color(73, 255, 138), Color.CYAN, Color.YELLOW], new File(previews, name))
                BatchTools.csv(writer, [file.name, 'ok', '', target.name, squareUm, pixelSize,
                    m.area, m.perimeter, m.length, m.width, m.radius, m.threshold, 'overlays/' + name])
                passed++
            } catch (Exception error) {
                BatchTools.csv(writer, [file.name, 'error', error.message ?: error.class.simpleName,
                    target.name, squareUm, pixelSize, null, null, null, null, null, null, null])
                failed++
            } finally {
                egg?.close()
            }
        }
    }
    println "Calibration: ${pixelSize} um/px. Processed ${passed} egg image(s); ${failed} error(s)."
    println "Results: ${results.absolutePath}"
    if (passed == 0)
        throw new IllegalStateException('No eggs were measured. See error messages in the CSV.')
} finally {
    calImage.close()
}
