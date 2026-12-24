package com.comind.calls;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Environment;

import org.telegram.messenger.FileLog;

import java.io.File;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Records calls from the client's own audio streams (no system-level capture needed):
 * the microphone signal before it is sent and the other side's signal after decoding.
 * Output is a stereo AAC .m4a: left channel = you, right channel = the other side.
 * Hooks: {@link #onMic} in WebRtcAudioRecord, {@link #onSpeaker} in WebRtcAudioTrack.
 */
public final class CallRecorder {

    private static final int RATE = 48000;
    private static final int FRAME = 1024; // AAC frame, samples per channel
    private static final long MAX_SKEW = RATE / 5; // 200 ms

    private static volatile CallRecorder active;

    private final File file;
    private final ArrayDeque<short[]> mic = new ArrayDeque<>();
    private final ArrayDeque<short[]> speaker = new ArrayDeque<>();
    private long micSamples;
    private long speakerSamples;
    private final Object lock = new Object();
    private volatile boolean running = true;
    private final Thread thread;
    private final long startedAt = System.currentTimeMillis();

    private CallRecorder(File file) {
        this.file = file;
        thread = new Thread(this::encodeLoop, "comindCallRec");
        thread.start();
    }

    public static boolean isRecording() {
        return active != null;
    }

    /** Starts recording; returns the output file or null on failure. */
    public static synchronized File start(String peerName) {
        if (active != null) {
            return active.file;
        }
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CoMind/Calls");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            String safe = peerName == null ? "call" : peerName.replaceAll("[^\\p{L}\\p{N} _-]", "").trim();
            if (safe.isEmpty()) {
                safe = "call";
            }
            File f = new File(dir, new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date()) + "_" + safe + ".m4a");
            active = new CallRecorder(f);
            return f;
        } catch (Throwable t) {
            FileLog.e(t);
            return null;
        }
    }

    /** Stops recording; returns the finished file, or null if nothing was recorded. */
    public static synchronized File stop() {
        CallRecorder r = active;
        active = null;
        if (r == null) {
            return null;
        }
        r.running = false;
        synchronized (r.lock) {
            r.lock.notifyAll();
        }
        try {
            r.thread.join(5000);
        } catch (InterruptedException ignore) {
        }
        return r.file.exists() && r.file.length() > 0 ? r.file : null;
    }

    public static long elapsedMs() {
        CallRecorder r = active;
        return r == null ? 0 : System.currentTimeMillis() - r.startedAt;
    }

    // ---- audio taps (called on the audio threads; must be cheap) ----

    /** PCM 16-bit little-endian from the microphone, before sending. */
    public static void onMic(ByteBuffer buf, int bytes, int sampleRate, int channels) {
        CallRecorder r = active;
        if (r != null && bytes > 0) {
            r.push(true, toMono48k(buf, bytes, sampleRate, channels));
        }
    }

    /** PCM 16-bit little-endian of the other side, right before playback. */
    public static void onSpeaker(ByteBuffer buf, int bytes, int sampleRate, int channels) {
        CallRecorder r = active;
        if (r != null && bytes > 0) {
            r.push(false, toMono48k(buf, bytes, sampleRate, channels));
        }
    }

    private void push(boolean isMic, short[] pcm) {
        synchronized (lock) {
            if (isMic) {
                mic.add(pcm);
                micSamples += pcm.length;
            } else {
                speaker.add(pcm);
                speakerSamples += pcm.length;
            }
            lock.notifyAll();
        }
    }

    private static short[] toMono48k(ByteBuffer buf, int bytes, int sampleRate, int channels) {
        ByteBuffer d = buf.duplicate();
        d.position(0);
        int frames = bytes / 2 / Math.max(1, channels);
        short[] mono = new short[frames];
        for (int i = 0; i < frames; i++) {
            int sum = 0;
            for (int c = 0; c < channels; c++) {
                int idx = (i * channels + c) * 2;
                sum += (short) ((d.get(idx) & 0xFF) | (d.get(idx + 1) << 8));
            }
            mono[i] = (short) (sum / Math.max(1, channels));
        }
        if (sampleRate == RATE || sampleRate <= 0) {
            return mono;
        }
        // Linear resampling to 48 kHz.
        int outLen = (int) ((long) frames * RATE / sampleRate);
        short[] out = new short[outLen];
        for (int i = 0; i < outLen; i++) {
            double pos = (double) i * sampleRate / RATE;
            int p = (int) pos;
            double f = pos - p;
            short a = mono[Math.min(p, frames - 1)];
            short b = mono[Math.min(p + 1, frames - 1)];
            out[i] = (short) (a + (b - a) * f);
        }
        return out;
    }

    // ---- encoding ----

    /** Takes n samples from a queue, padding with silence if it runs short. */
    private static void take(ArrayDeque<short[]> q, short[] dst, int n, int[] headPos) {
        int filled = 0;
        while (filled < n && !q.isEmpty()) {
            short[] head = q.peek();
            int avail = head.length - headPos[0];
            int c = Math.min(avail, n - filled);
            System.arraycopy(head, headPos[0], dst, filled, c);
            filled += c;
            headPos[0] += c;
            if (headPos[0] >= head.length) {
                q.poll();
                headPos[0] = 0;
            }
        }
        for (int i = filled; i < n; i++) {
            dst[i] = 0;
        }
    }

    private void encodeLoop() {
        MediaCodec codec = null;
        MediaMuxer muxer = null;
        int track = -1;
        boolean muxerStarted = false;
        long samplesWritten = 0;
        int[] micPos = {0};
        int[] spkPos = {0};
        short[] l = new short[FRAME];
        short[] r = new short[FRAME];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2);
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 96000);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME * 4 * 2);
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            muxer = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            boolean eosSent = false;
            while (true) {
                boolean haveFrame = false;
                synchronized (lock) {
                    long micAvail = micSamples - samplesWritten;
                    long spkAvail = speakerSamples - samplesWritten;
                    boolean micReady = micAvail >= FRAME;
                    boolean spkReady = spkAvail >= FRAME;
                    // Normally wait for both sides; if one side is silent/absent for too long, pad it.
                    if ((micReady && spkReady) || (micReady && micAvail > MAX_SKEW) || (spkReady && spkAvail > MAX_SKEW)
                            || (!running && (micAvail > 0 || spkAvail > 0))) {
                        take(mic, l, FRAME, micPos);
                        take(speaker, r, FRAME, spkPos);
                        if (micSamples < samplesWritten + FRAME) micSamples = samplesWritten + FRAME;
                        if (speakerSamples < samplesWritten + FRAME) speakerSamples = samplesWritten + FRAME;
                        haveFrame = true;
                    } else if (running) {
                        try {
                            lock.wait(50);
                        } catch (InterruptedException ignore) {
                        }
                    }
                }
                if (haveFrame) {
                    int in = codec.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        ByteBuffer ib = codec.getInputBuffer(in);
                        ib.clear();
                        for (int i = 0; i < FRAME; i++) {
                            ib.put((byte) l[i]).put((byte) (l[i] >> 8)).put((byte) r[i]).put((byte) (r[i] >> 8));
                        }
                        codec.queueInputBuffer(in, 0, FRAME * 4, samplesWritten * 1_000_000L / RATE, 0);
                        samplesWritten += FRAME;
                    }
                } else if (!running && !eosSent) {
                    int in = codec.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        codec.queueInputBuffer(in, 0, 0, samplesWritten * 1_000_000L / RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eosSent = true;
                    }
                }
                // Drain encoded output.
                while (true) {
                    int out = codec.dequeueOutputBuffer(info, eosSent ? 10_000 : 0);
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(codec.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    } else if (out >= 0) {
                        ByteBuffer ob = codec.getOutputBuffer(out);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            info.size = 0;
                        }
                        if (info.size > 0 && muxerStarted && ob != null) {
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            muxer.writeSampleData(track, ob, info);
                        }
                        codec.releaseOutputBuffer(out, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            return;
                        }
                    } else {
                        if (eosSent && out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                            continue;
                        }
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        } finally {
            try {
                if (codec != null) {
                    codec.stop();
                    codec.release();
                }
            } catch (Throwable ignore) {
            }
            try {
                if (muxer != null) {
                    if (muxerStarted) {
                        muxer.stop();
                    }
                    muxer.release();
                }
            } catch (Throwable ignore) {
            }
            if (!muxerStarted) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }
}
