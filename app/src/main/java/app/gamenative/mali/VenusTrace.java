package app.gamenative.mali;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;

/**
 * Diagnostic trace for the Mali/Venus route only (Mali GPU + bionic container + Venus active).
 * Every method is a no-op unless {@link #start} was called, so other GPUs and the Gamescope path
 * do no work and log nothing. Lines go to the session's wine_debug.log, so "Save Wine Log"
 * includes them, and are prefixed with VOXDECK-X.
 */
public final class VenusTrace {
    private static final Object LOCK = new Object();
    private static File logFile;
    private static final HashMap<String, Integer> counters = new HashMap<>();
    private static int lastDrawableId = -1;
    private static int putImageFrame = 0;
    private static boolean putImageFrameLogged = false;
    private static int putImageChunks = 0;
    private static String lastScene;

    private VenusTrace() {}

    public static void start(File file, String header) {
        synchronized (LOCK) {
            logFile = file;
            counters.clear();
            lastDrawableId = -1;
            putImageFrame = 0;
            putImageFrameLogged = false;
            putImageChunks = 0;
            lastScene = null;
        }
        log(header);
        log("trace on");
    }

    public static void stop() {
        synchronized (LOCK) {
            logFile = null;
            counters.clear();
            lastDrawableId = -1;
            putImageFrame = 0;
            putImageFrameLogged = false;
            putImageChunks = 0;
            lastScene = null;
        }
    }

    public static boolean isEnabled() {
        return logFile != null;
    }

    /** Appends one line to the trace file. Does nothing while the trace is off. */
    public static void log(String message) {
        File file = logFile;
        if (file == null || message == null) return;
        byte[] bytes = ("VOXDECK-X: " + message + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (LOCK) {
            if (logFile == null) return;
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write(bytes);
            } catch (Exception ignored) {
            }
        }
    }

    /** True for the first [first] calls of [key] and then every [every] calls. */
    public static boolean shouldLog(String key, int first, int every) {
        if (logFile == null) return false;
        synchronized (LOCK) {
            Integer value = counters.get(key);
            int count = value == null ? 1 : value + 1;
            counters.put(key, count);
            return count <= first || (every > 0 && count % every == 0);
        }
    }

    /** Logs a renderer scene summary only when the window list changes. */
    public static void scene(String summary) {
        if (summary == null || logFile == null) return;
        synchronized (LOCK) {
            if (summary.equals(lastScene)) return;
            lastScene = summary;
        }
        log("scene " + summary);
    }

    /**
     * Traces one core PutImage chunk. Logs the first frames and then every 300th frame, with a
     * sample of the color bytes that arrived, so a frame lost after Mesa can be told apart from
     * one Mesa never wrote.
     */
    public static void putImage(int drawableId, int width, int height, int dstY, int depth,
                                int drawableWidth, int drawableHeight, boolean mapped,
                                ByteBuffer data, int length, int stride) {
        if (logFile == null) return;
        String line = null;
        synchronized (LOCK) {
            if (logFile == null) return;
            if (drawableId != lastDrawableId) {
                lastDrawableId = drawableId;
                lastScene = null;
                line = String.format(Locale.US,
                        "PutImage drawable=0x%x drawableSize=%dx%d depth=%d stride=%d",
                        drawableId, drawableWidth, drawableHeight, depth, stride);
            }
            if (dstY == 0) {
                putImageFrame++;
                putImageChunks = 0;
                putImageFrameLogged = putImageFrame <= 3 || putImageFrame % 300 == 0;
            }
            putImageChunks++;
            if (putImageFrameLogged) {
                if (dstY == 0) {
                    line = (line != null ? line + "; " : "") + String.format(Locale.US,
                            "frame=%d start win=%dx%d mapped=%b chunk=%dx%d depth=%d data=%b colorInk=%s",
                            putImageFrame, drawableWidth, drawableHeight, mapped, width, height,
                            depth, data != null, ink(data, length));
                }
                if (dstY + height >= drawableHeight) {
                    line = (line != null ? line + "; " : "") + String.format(Locale.US,
                            "frame=%d end chunks=%d lastY=%d", putImageFrame, putImageChunks, dstY);
                }
            }
        }
        if (line != null) log(line);
    }

    private static String ink(ByteBuffer data, int length) {
        if (data == null || length <= 0) return "n/a";
        int limit = Math.min(length, data.limit());
        if (limit < 4) return "n/a";
        int step = Math.max(4, (limit / 2048) & ~3);
        int colorBytes = 0;
        int nonzero = 0;
        for (int i = 0; i + 3 < limit; i += step) {
            for (int k = 0; k < 3; k++) {
                colorBytes++;
                if (data.get(i + k) != 0) nonzero++;
            }
        }
        if (colorBytes == 0) return "n/a";
        return nonzero + "/" + colorBytes;
    }
}
