package app.pocketspeaker.receiver;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class Wire {
    static final int PORT = 45920;
    static final int RATE = 48000;
    static final int FRAMES = 240;
    static final int PCM_BYTES = FRAMES * 4;
    private final SecretKeySpec audioKey;
    private final Mac integrity;
    private final Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
    final byte[] hello = new byte[36];

    Wire(byte[] secret, SecureRandom random) throws GeneralSecurityException {
        this(secret, random, 'T');
    }

    Wire(byte[] secret, SecureRandom random, char type) throws GeneralSecurityException {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        audioKey = new SecretKeySpec(derive(secret, "audio", nonce), "AES");
        integrity = newMac(derive(secret, "integrity", nonce));
        hello[0] = 'P'; hello[1] = 'R'; hello[2] = (byte) type; hello[3] = '1';
        System.arraycopy(nonce, 0, hello, 4, nonce.length);
        Mac helloMac = newMac(derive(secret, "hello", new byte[0]));
        helloMac.update(hello, 0, 20);
        System.arraycopy(helloMac.doFinal(), 0, hello, 20, 16);
    }

    static byte[] derive(byte[] key, String purpose, byte[] nonce) throws GeneralSecurityException {
        Mac mac = newMac(key);
        mac.update(("PocketSpeaker/1/" + purpose + "/").getBytes(StandardCharsets.US_ASCII));
        return mac.doFinal(nonce);
    }

    private static Mac newMac(byte[] key) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac;
    }

    boolean ack(byte[] data, int length) {
        return length == 28 && magic(data, 'K') && authenticated(data, length);
    }

    byte[] audio(byte[] data, int length) throws GeneralSecurityException {
        if (length != 1024 || !magic(data, 'A') || !authenticated(data, length)) return null;
        cipher.init(Cipher.DECRYPT_MODE, audioKey, new IvParameterSpec(data, 16, 16));
        byte[] pcm = cipher.doFinal(data, 32, 976);
        return pcm.length == PCM_BYTES ? pcm : null;
    }

    byte[] readPcm(DataInputStream input, byte[] packet, byte[] session, int next)
            throws IOException, GeneralSecurityException {
        input.readFully(packet, 0, 4);
        if (packet[2] == 'K') {
            input.readFully(packet, 4, 24);
            if (!ack(packet, 28) || !sameSession(packet, session)) throw new IOException("Invalid stream heartbeat");
            return null;
        }
        input.readFully(packet, 4, packet.length - 4);
        byte[] pcm = audio(packet, packet.length);
        if (pcm == null || !sameSession(packet, session) || sequence(packet) != next)
            throw new IOException("Invalid audio frame");
        return pcm;
    }

    private boolean authenticated(byte[] data, int length) {
        int offset = length - 16;
        integrity.update(data, 0, offset);
        byte[] actual = integrity.doFinal();
        int difference = 0;
        for (int i = 0; i < 16; i++) difference |= actual[i] ^ data[offset + i];
        return difference == 0;
    }

    static byte[] session(byte[] ack) { return Arrays.copyOfRange(ack, 4, 12); }

    static boolean sameSession(byte[] data, byte[] session) {
        for (int i = 0; i < 8; i++) if (data[4 + i] != session[i]) return false;
        return true;
    }

    static int sequence(byte[] data) {
        return ((data[12] & 255) << 24) | ((data[13] & 255) << 16) |
                ((data[14] & 255) << 8) | (data[15] & 255);
    }

    private static boolean magic(byte[] data, char type) {
        return data[0] == 'P' && data[1] == 'R' && data[2] == type && data[3] == '1';
    }
}
