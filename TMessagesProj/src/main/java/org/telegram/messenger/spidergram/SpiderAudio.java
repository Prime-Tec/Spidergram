package org.telegram.messenger.spidergram;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import org.telegram.messenger.FileLog;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * The sound of a round video as 16 kHz mono, for the speech recognition on the phone (Telegram's own
 * decoder there reads only the .ogg files of voice messages).
 */
public final class SpiderAudio {

    private static final int RATE = 16000;
    private static final int MAX_SAMPLES = RATE * 60 * 30;
    private static final long TIMEOUT_US = 10_000;
    /** The decoder gives nothing for this many rounds in a row: it is stuck. */
    private static final int MAX_IDLE = 500;

    private SpiderAudio() {
    }

    /** Null if the file has no sound or can't be read. Call on a background thread. */
    public static float[] decode(String path) {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(path);
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    extractor.selectTrack(i);
                    format = f;
                    break;
                }
            }
            if (format == null) {
                return null;
            }
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            codec.configure(format, null, null, 0);
            codec.start();

            Resampler out = new Resampler();
            setFormat(out, format);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            int idle = 0;
            while (idle < MAX_IDLE) {
                idle++;
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(TIMEOUT_US);
                    if (in >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(in);
                        int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, size, Math.max(0, extractor.getSampleTime()), 0);
                            extractor.advance();
                        }
                        idle = 0;
                    }
                }
                int index = codec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    setFormat(out, codec.getOutputFormat());
                } else if (index >= 0) {
                    ByteBuffer buffer = codec.getOutputBuffer(index);
                    if (buffer != null && info.size > 0) {
                        buffer.position(info.offset);
                        buffer.limit(info.offset + info.size);
                        out.add(buffer.slice().order(ByteOrder.nativeOrder()));
                    }
                    codec.releaseOutputBuffer(index, false);
                    idle = 0;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || out.full()) {
                        break;
                    }
                }
            }
            return out.result();
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignore) {
                }
                codec.release();
            }
            extractor.release();
        }
    }

    private static void setFormat(Resampler out, MediaFormat format) {
        int encoding = AudioFormat.ENCODING_PCM_16BIT;
        if (format.containsKey("pcm-encoding")) { // MediaFormat.KEY_PCM_ENCODING, a constant since Android 7
            encoding = format.getInteger("pcm-encoding");
        }
        out.setFormat(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                encoding == AudioFormat.ENCODING_PCM_FLOAT);
    }

    /** Any rate and channel count to 16 kHz mono: each output sample is the mean of the input it covers. */
    static final class Resampler {

        private int rate = 48000;
        private int channels = 1;
        private boolean floats;

        private float[] data = new float[RATE * 10];
        private int size;

        private int phase;
        private double sum;
        private int count;

        void setFormat(int rate, int channels, boolean floats) {
            this.rate = Math.max(1, rate);
            this.channels = Math.max(1, channels);
            this.floats = floats;
        }

        boolean full() {
            return size >= MAX_SAMPLES;
        }

        void add(ByteBuffer pcm) {
            int frame = channels * (floats ? 4 : 2);
            while (pcm.remaining() >= frame) {
                float value = 0;
                for (int c = 0; c < channels; c++) {
                    value += floats ? pcm.getFloat() : pcm.getShort() / 32768f;
                }
                push(value / channels);
            }
        }

        private void push(float value) {
            sum += value;
            count++;
            phase += RATE;
            while (phase >= rate) {
                phase -= rate;
                if (size < MAX_SAMPLES) {
                    if (size == data.length) {
                        data = Arrays.copyOf(data, Math.min(MAX_SAMPLES, data.length * 2));
                    }
                    data[size++] = count > 0 ? (float) (sum / count) : value; // a rate below 16 kHz: the sample again
                }
                sum = 0;
                count = 0;
            }
        }

        float[] result() {
            return size == 0 ? null : Arrays.copyOf(data, size);
        }
    }
}
