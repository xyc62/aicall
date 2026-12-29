package com.aicall;

import com.aicall.common.BizException;
import com.aicall.module.dial.service.CallRecordService;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TurnAudioSliceTests {
    private static final int SAMPLE_RATE = 8000;
    private static final int TOTAL_MS = 1000;
    private static final short CUSTOMER_SAMPLE = 1000;
    private static final short AI_SAMPLE = -2000;

    /** 8 kHz, 16-bit, stereo WAV: the left channel is all +1000, the right one all -2000. */
    private static byte[] buildStereoWav() {
        int frames = SAMPLE_RATE * TOTAL_MS / 1000;
        byte[] data = new byte[frames * 4];
        for (int i = 0; i < frames; i++) {
            putSample(data, i * 4, CUSTOMER_SAMPLE);
            putSample(data, i * 4 + 2, AI_SAMPLE);
        }
        return wav(data, 2);
    }

    /** Same signal with an extra chunk between fmt and data, so the audio does not start at byte 44. */
    private static byte[] withExtraChunk(byte[] wav) {
        byte[] chunk = new byte[12];
        copy("LIST", chunk, 0);
        putLe32(chunk, 4, 4);
        copy("INFO", chunk, 8);
        byte[] out = new byte[wav.length + chunk.length];
        System.arraycopy(wav, 0, out, 0, 36);
        System.arraycopy(chunk, 0, out, 36, chunk.length);
        System.arraycopy(wav, 36, out, 36 + chunk.length, wav.length - 36);
        putLe32(out, 4, out.length - 8);
        return out;
    }

    private static byte[] wav(byte[] data, int channels) {
        byte[] out = new byte[44 + data.length];
        copy("RIFF", out, 0);
        putLe32(out, 4, 36 + data.length);
        copy("WAVE", out, 8);
        copy("fmt ", out, 12);
        putLe32(out, 16, 16);
        putLe16(out, 20, 1);
        putLe16(out, 22, channels);
        putLe32(out, 24, SAMPLE_RATE);
        putLe32(out, 28, SAMPLE_RATE * channels * 2);
        putLe16(out, 32, channels * 2);
        putLe16(out, 34, 16);
        copy("data", out, 36);
        putLe32(out, 40, data.length);
        System.arraycopy(data, 0, out, 44, data.length);
        return out;
    }

    private static void copy(String s, byte[] b, int offset) {
        System.arraycopy(s.getBytes(StandardCharsets.US_ASCII), 0, b, offset, 4);
    }

    private static void putSample(byte[] b, int offset, short value) {
        b[offset] = (byte) value;
        b[offset + 1] = (byte) (value >>> 8);
    }

    private static void putLe16(byte[] b, int offset, int value) {
        b[offset] = (byte) value;
        b[offset + 1] = (byte) (value >>> 8);
    }

    private static void putLe32(byte[] b, int offset, int value) {
        b[offset] = (byte) value;
        b[offset + 1] = (byte) (value >>> 8);
        b[offset + 2] = (byte) (value >>> 16);
        b[offset + 3] = (byte) (value >>> 24);
    }

    private static int le16(byte[] b, int offset) {
        return (b[offset] & 0xFF) | ((b[offset + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] b, int offset) {
        return (b[offset] & 0xFF) | ((b[offset + 1] & 0xFF) << 8) | ((b[offset + 2] & 0xFF) << 16)
                | ((b[offset + 3] & 0xFF) << 24);
    }

    /** Asserts {@code wav} is a mono 16-bit PCM WAV at 8 kHz and returns its samples. */
    private static short[] assertMonoWav(byte[] wav) {
        assertEquals("RIFF", new String(wav, 0, 4, StandardCharsets.US_ASCII));
        assertEquals("WAVE", new String(wav, 8, 4, StandardCharsets.US_ASCII));
        assertEquals("fmt ", new String(wav, 12, 4, StandardCharsets.US_ASCII));
        assertEquals(16, le32(wav, 16));
        assertEquals(1, le16(wav, 20), "PCM");
        assertEquals(1, le16(wav, 22), "channels");
        assertEquals(SAMPLE_RATE, le32(wav, 24), "sample rate");
        assertEquals(SAMPLE_RATE * 2, le32(wav, 28), "byte rate");
        assertEquals(2, le16(wav, 32), "block align");
        assertEquals(16, le16(wav, 34), "bits per sample");
        assertEquals("data", new String(wav, 36, 4, StandardCharsets.US_ASCII));
        int dataLength = le32(wav, 40);
        assertEquals(wav.length - 44, dataLength, "data chunk size");
        assertEquals(0, dataLength % 2);
        assertEquals(wav.length - 8, le32(wav, 4), "RIFF size");
        short[] samples = new short[dataLength / 2];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) le16(wav, 44 + i * 2);
        }
        return samples;
    }

    private static byte[] all(short sample, int count) {
        byte[] out = new byte[count * 2];
        for (int i = 0; i < count; i++) {
            putSample(out, i * 2, sample);
        }
        return out;
    }

    @Test
    void customerSliceKeepsOnlyTheLeftChannel() {
        byte[] wav = buildStereoWav();

        byte[] out = CallRecordService.sliceWavChannel(wav, 100, 300, "customer");

        short[] samples = assertMonoWav(out);
        assertEquals(1600, samples.length, "200ms at 8kHz is 1600 samples");
        for (short s : samples) {
            assertEquals(CUSTOMER_SAMPLE, s, "no AI crosstalk in the customer channel");
        }
    }

    @Test
    void aiSliceKeepsOnlyTheRightChannel() {
        byte[] wav = buildStereoWav();

        byte[] out = CallRecordService.sliceWavChannel(wav, 100, 300, "ai");

        short[] samples = assertMonoWav(out);
        assertEquals(1600, samples.length, "200ms at 8kHz is 1600 samples");
        for (short s : samples) {
            assertEquals(AI_SAMPLE, s, "no customer crosstalk in the AI channel");
        }
    }

    @Test
    void agentRoleUsesTheRightChannelLikeAi() {
        byte[] out = CallRecordService.sliceWavChannel(buildStereoWav(), 100, 300, "agent");

        short[] samples = assertMonoWav(out);
        assertEquals(1600, samples.length);
        assertArrayEquals(all(AI_SAMPLE, 1600), bytesOf(out));
    }

    @Test
    void endBeyondTheRecordingIsClampedToItsLength() {
        byte[] wav = buildStereoWav();

        byte[] out = CallRecordService.sliceWavChannel(wav, 900, 5000, "customer");

        short[] samples = assertMonoWav(out);
        assertEquals(800, samples.length, "only the last 100ms exist in the recording");
        assertArrayEquals(all(CUSTOMER_SAMPLE, 800), bytesOf(out));
    }

    @Test
    void startBeyondTheRecordingIsRejected() {
        BizException ex = assertThrows(BizException.class,
                () -> CallRecordService.sliceWavChannel(buildStereoWav(), 2000, 3000, "customer"));
        assertEquals(422, ex.getHttpStatus());
    }

    @Test
    void extraChunksBeforeDataAreSkipped() {
        byte[] wav = withExtraChunk(buildStereoWav());

        byte[] out = CallRecordService.sliceWavChannel(wav, 0, 50, "customer");

        short[] samples = assertMonoWav(out);
        assertEquals(400, samples.length);
        assertArrayEquals(all(CUSTOMER_SAMPLE, 400), bytesOf(out));
    }

    @Test
    void monoRecordingIsCutWithoutChannelSelection() {
        int frames = SAMPLE_RATE * TOTAL_MS / 1000;
        byte[] data = new byte[frames * 2];
        for (int i = 0; i < frames; i++) {
            putSample(data, i * 2, CUSTOMER_SAMPLE);
        }

        byte[] out = CallRecordService.sliceWavChannel(wav(data, 1), 250, 500, "ai");

        short[] samples = assertMonoWav(out);
        assertEquals(2000, samples.length);
        assertArrayEquals(all(CUSTOMER_SAMPLE, 2000), bytesOf(out));
    }

    @Test
    void nonPcmOrBrokenInputIsRejected() {
        BizException notWav = assertThrows(BizException.class,
                () -> CallRecordService.sliceWavChannel("not a wav".getBytes(StandardCharsets.US_ASCII), 0, 10, "customer"));
        assertEquals(422, notWav.getHttpStatus());

        byte[] eightBit = buildStereoWav();
        putLe16(eightBit, 34, 8);
        BizException wrongWidth = assertThrows(BizException.class,
                () -> CallRecordService.sliceWavChannel(eightBit, 0, 10, "customer"));
        assertEquals(422, wrongWidth.getHttpStatus());
    }

    @Test
    void longCallOverFiveMinutesDoesNotOverflowInt() {
        // 10ms of customer audio
        byte[] wav = wav(all(CUSTOMER_SAMPLE, SAMPLE_RATE * 10 / 1000), 1);

        // 300_000ms * 8000Hz overflows a 32-bit int and would wrap to a negative frame count
        byte[] out = CallRecordService.sliceWavChannel(wav, 0, 300_000, "customer");

        short[] samples = assertMonoWav(out);
        assertEquals(80, samples.length, "the whole 10ms recording is returned, clamped to the file length");
        assertArrayEquals(all(CUSTOMER_SAMPLE, 80), bytesOf(out));

        // A span past the int-overflow threshold and past the recording is rejected in a controlled way
        BizException ex = assertThrows(BizException.class,
                () -> CallRecordService.sliceWavChannel(wav, 270_000, 271_000, "customer"));
        assertEquals(422, ex.getHttpStatus());
    }

    @Test
    void malformedHugeChunkSizeDoesNotThrowArrayIndexOutOfBounds() {
        byte[] wav = buildStereoWav();
        byte[] chunk = new byte[8];
        copy("LIST", chunk, 0);
        putLe32(chunk, 4, 0x7FFFFFFF);
        byte[] out = new byte[wav.length + chunk.length];
        System.arraycopy(wav, 0, out, 0, 36);
        System.arraycopy(chunk, 0, out, 36, chunk.length);
        System.arraycopy(wav, 36, out, 36 + chunk.length, wav.length - 36);

        BizException ex = assertThrows(BizException.class,
                () -> CallRecordService.sliceWavChannel(out, 100, 300, "customer"));
        assertEquals(422, ex.getHttpStatus());
    }

    private static byte[] bytesOf(byte[] wav) {
        return Arrays.copyOfRange(wav, 44, wav.length);
    }
}
