package local.blackwall.sixpaws;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Records the filtered preview frames as a small, silent mp4. Curves turn camera
 * noise into bright color speckle that compresses badly, so the picture is kept
 * small and the bit rate is capped. Only the camera thread uses this, apart from
 * getMillis.
 */
final class VideoRecorder {
    private static final int SHORT_EDGE = 540;
    private static final int BITS_PER_SECOND = 1_800_000;
    private static final int FPS = 30;
    /** Whole pictures are the expensive ones; the rest only store changes. */
    private static final int SECONDS_BETWEEN_WHOLE_PICTURES = 5;
    /** Sizes that aren't a multiple of this trip up some encoders. */
    private static final int SIZE_STEP = 16;

    private final MediaCodec codec;
    private final MediaMuxer muxer;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final int width;
    private final int height;
    private final Bitmap upright;
    private final Canvas canvas;
    private final Matrix matrix = new Matrix();
    private final Paint smooth = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final int[] pixels;
    private final byte[] y, u, v;
    private byte[] rowBytes = new byte[0];
    private int track = -1;
    private long firstNanos = -1;
    private long lastMicros = -1;
    private volatile long millis = 0;
    private long bytes = 0;

    /**
     * @param rotation how far to turn frames clockwise to be upright
     * @param aspect width / height to crop the upright picture to, or 0 for all of it
     */
    VideoRecorder(FileDescriptor file, int frameWidth, int frameHeight, int rotation, float aspect)
            throws IOException {
        boolean sideways = rotation % 180 != 0;
        float uprightWidth = sideways ? frameHeight : frameWidth;
        float uprightHeight = sideways ? frameWidth : frameHeight;
        RectF picture = Banana.picture(uprightWidth, uprightHeight, aspect);
        float shrink = Math.min(1f, SHORT_EDGE / Math.min(picture.width(), picture.height()));
        width = (int) (picture.width() * shrink) / SIZE_STEP * SIZE_STEP;
        height = (int) (picture.height() * shrink) / SIZE_STEP * SIZE_STEP;

        // Rounding the size off loses a few pixels at the edges.
        float scale = Math.max(width / picture.width(), height / picture.height());
        matrix.setTranslate(-frameWidth / 2f, -frameHeight / 2f);
        matrix.postRotate(rotation);
        matrix.postScale(scale, scale);
        matrix.postTranslate(width / 2f, height / 2f);
        upright = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        canvas = new Canvas(upright);
        pixels = new int[width * height];
        y = new byte[width * height];
        u = new byte[width * height / 4];
        v = new byte[width * height / 4];

        codec = startEncoder();
        try {
            muxer = new MediaMuxer(file, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        } catch (IOException | RuntimeException e) {
            codec.release();
            throw e;
        }
    }

    /** HEVC makes the smaller files; H.264 is for phones that can't. */
    private MediaCodec startEncoder() throws IOException {
        MediaCodecList codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        for (String type : new String[]{MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC}) {
            MediaFormat format = MediaFormat.createVideoFormat(type, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            format.setInteger(MediaFormat.KEY_BIT_RATE, BITS_PER_SECOND);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, SECONDS_BETWEEN_WHOLE_PICTURES);
            String name = codecs.findEncoderForFormat(format);
            if (name == null) {
                continue;
            }
            // These match Filters.argbToYuv.
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            MediaCodec encoder = MediaCodec.createByCodecName(name);
            try {
                // Variable, so easy scenes take less than the cap.
                int variable = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR;
                if (encoder.getCodecInfo().getCapabilitiesForType(type).getEncoderCapabilities()
                        .isBitrateModeSupported(variable)) {
                    format.setInteger(MediaFormat.KEY_BITRATE_MODE, variable);
                }
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                encoder.start();
                return encoder;
            } catch (RuntimeException e) {
                android.util.Log.e("SixPaws", "Encoder " + name + " wouldn't start", e);
                encoder.release();
            }
        }
        throw new IOException("No video encoder for " + width + "x" + height);
    }

    long getMillis() {
        return millis;
    }

    /** The last frame recorded, upright. */
    Bitmap getPicture() {
        return upright;
    }

    /** The patch is the rangefinder's, or null. */
    void add(Bitmap frame, Rangefinder.Patch patch, long nanos) {
        drain(false);
        int index = codec.dequeueInputBuffer(5_000);
        if (index < 0) {
            return; // The encoder is behind. Skipping a frame beats falling further behind.
        }
        canvas.drawBitmap(frame, matrix, smooth);
        if (patch != null) {
            canvas.save();
            canvas.concat(matrix);
            patch.draw(canvas);
            canvas.restore();
        }
        upright.getPixels(pixels, 0, width, 0, 0, width, height);
        Filters.argbToYuv(pixels, width, height, y, u, v);
        Image image = codec.getInputImage(index);
        Image.Plane[] planes = image.getPlanes();
        fill(planes[0], y, width, height);
        fill(planes[1], u, width / 2, height / 2);
        fill(planes[2], v, width / 2, height / 2);

        if (firstNanos < 0) {
            firstNanos = nanos;
        }
        lastMicros = Math.max(lastMicros + 1, (nanos - firstNanos) / 1000);
        codec.queueInputBuffer(index, 0, width * height * 3 / 2, lastMicros, 0);
        millis = lastMicros / 1000;
    }

    private void fill(Image.Plane plane, byte[] from, int planeWidth, int planeHeight) {
        ByteBuffer to = plane.getBuffer();
        int start = to.position();
        int step = plane.getPixelStride();
        int length = (planeWidth - 1) * step + 1;
        if (rowBytes.length < length) {
            rowBytes = new byte[length];
        }
        for (int row = 0; row < planeHeight; row++) {
            int at = start + row * plane.getRowStride();
            int source = row * planeWidth;
            to.position(at);
            if (step == 1) {
                to.put(from, source, planeWidth);
                continue;
            }
            // U and V often share their rows, alternating, so keep what's between.
            to.get(rowBytes, 0, length);
            for (int i = 0; i < planeWidth; i++) {
                rowBytes[i * step] = from[source + i];
            }
            to.position(at);
            to.put(rowBytes, 0, length);
        }
    }

    /** Moves finished video into the file. Returns true once the end is written. */
    private boolean drain(boolean wait) {
        while (true) {
            int index = codec.dequeueOutputBuffer(info, wait ? 10_000 : 0);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.getOutputFormat());
                muxer.start();
            } else if (index >= 0) {
                boolean setup = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (!setup && info.size > 0 && track >= 0) {
                    muxer.writeSampleData(track, codec.getOutputBuffer(index), info);
                    bytes += info.size;
                }
                codec.releaseOutputBuffer(index, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return true;
                }
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return false;
            }
        }
    }

    /** Ends the video. Returns whether there's a playable file. */
    boolean finish() {
        boolean good = false;
        try {
            long giveUp = System.nanoTime() + 3_000_000_000L;
            boolean told = false;
            boolean ended = false;
            while (!ended && System.nanoTime() < giveUp) {
                if (!told) {
                    int index = codec.dequeueInputBuffer(10_000);
                    if (index >= 0) {
                        codec.queueInputBuffer(index, 0, 0, lastMicros + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        told = true;
                    }
                }
                ended = drain(true);
            }
        } catch (RuntimeException e) {
            android.util.Log.e("SixPaws", "The encoder failed; keeping what's written", e);
        }
        try {
            if (bytes > 0) {
                muxer.stop();
                good = true;
            }
        } catch (RuntimeException e) {
            android.util.Log.e("SixPaws", "Couldn't finish the video file", e);
        }
        muxer.release();
        codec.release();
        return good;
    }
}
