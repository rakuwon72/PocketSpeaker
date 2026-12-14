package app.pocketspeaker.receiver;

final class PcmTransition {
    private final byte[] transition = new byte[Wire.PCM_BYTES];
    private int left;
    private int right;

    byte[] fadeOut() {
        for (int frame = 0; frame < Wire.FRAMES; frame++) {
            int remaining = Wire.FRAMES - 1 - frame;
            put(frame * 4, left * remaining / (Wire.FRAMES - 1));
            put(frame * 4 + 2, right * remaining / (Wire.FRAMES - 1));
        }
        left = right = 0;
        return transition;
    }

    byte[] data(byte[] pcm, boolean blend) {
        int previousLeft = left;
        int previousRight = right;
        left = sample(pcm, pcm.length - 4);
        right = sample(pcm, pcm.length - 2);
        if (!blend) return pcm;
        for (int frame = 0; frame < Wire.FRAMES; frame++) {
            int offset = frame * 4;
            int remaining = Wire.FRAMES - 1 - frame;
            put(offset, (previousLeft * remaining + sample(pcm, offset) * frame) / (Wire.FRAMES - 1));
            put(offset + 2, (previousRight * remaining + sample(pcm, offset + 2) * frame) / (Wire.FRAMES - 1));
        }
        return transition;
    }

    private static int sample(byte[] pcm, int i) { return (pcm[i] & 255) | (pcm[i + 1] << 8); }

    private void put(int i, int value) {
        transition[i] = (byte) value;
        transition[i + 1] = (byte) (value >> 8);
    }
}
