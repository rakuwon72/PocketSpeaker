package app.pocketspeaker.receiver;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

final class Receiver {
    private static final int MAX_OUTPUT_BLOCKS = 14;
    private final Context context;
    private final byte[] key;
    private final String address;
    private final Consumer<String> status;
    private final Consumer<String> failure;
    private final PlaybackBuffer queue = new PlaybackBuffer();
    private volatile boolean running = true;
    private volatile DatagramSocket discoverySocket;
    private volatile Socket streamSocket;
    private volatile float gain = 1f;
    private Thread networkThread;
    private Thread audioThread;

    Receiver(Context context, byte[] key, String address, Consumer<String> status, Consumer<String> failure) {
        this.context = context;
        this.key = key;
        this.address = address;
        this.status = status;
        this.failure = failure;
    }

    void start() {
        audioThread = new Thread(this::play, "Pocket Speaker playback");
        networkThread = new Thread(this::receive, "Pocket Speaker network");
        audioThread.start();
        networkThread.start();
    }

    void setLatencyMs(int millis) { queue.setTargetMs(millis); }

    void stop() {
        running = false;
        DatagramSocket datagram = discoverySocket;
        if (datagram != null) datagram.close();
        Socket stream = streamSocket;
        if (stream != null) try { stream.close(); } catch (IOException ignored) { }
        queue.close();
        if (audioThread != null) audioThread.interrupt();
        if (networkThread != null) networkThread.interrupt();
    }

    private void receive() {
        SecureRandom random = new SecureRandom();
        while (running) {
            try {
                Network wifi = wifiNetwork();
                InetAddress host = address.isEmpty() ? findSender(wifi, random) : ipv4(address);
                if (host != null && running) receiveStream(wifi, host, random);
            } catch (IOException ex) {
                if (!running) return;
                status.accept("Reconnecting · Check Wi-Fi, pairing code, and the updated PC sender");
                try { Thread.sleep(650); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); return; }
            } catch (Exception ex) {
                if (running) failure.accept("Connection error · " + message(ex));
                return;
            }
        }
    }

    private InetAddress findSender(Network wifi, SecureRandom random) throws Exception {
        try (DatagramSocket udp = new DatagramSocket(null)) {
            discoverySocket = udp;
            if (!running) return null;
            udp.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[4]), 0));
            if (wifi != null) wifi.bindSocket(udp);
            udp.setBroadcast(true);
            udp.setSoTimeout(250);
            Wire wire = new Wire(key, random, 'D');
            byte[] buffer = new byte[64];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            long nextHello = 0;
            long deadline = SystemClock.elapsedRealtime() + 6000;
            while (running && SystemClock.elapsedRealtime() < deadline) {
                long now = SystemClock.elapsedRealtime();
                if (now >= nextHello) {
                    nextHello = now + 750;
                    discover(udp, wire.hello);
                }
                packet.setLength(buffer.length);
                try { udp.receive(packet); }
                catch (SocketTimeoutException ignored) { continue; }
                if (packet.getPort() == Wire.PORT && wire.ack(buffer, packet.getLength())) return packet.getAddress();
            }
            if (running) status.accept("Looking for PC · Check Wi-Fi, sender and pairing code");
            return null;
        } finally { discoverySocket = null; }
    }

    private void receiveStream(Network wifi, InetAddress host, SecureRandom random) throws Exception {
        try (Socket tcp = new Socket()) {
            streamSocket = tcp;
            if (!running) return;
            if (wifi != null) wifi.bindSocket(tcp);
            tcp.setReceiveBufferSize(65536);
            tcp.connect(new InetSocketAddress(host, Wire.PORT), 1800);
            tcp.setSoTimeout(2800);
            Wire wire = new Wire(key, random);
            tcp.getOutputStream().write(wire.hello);
            DataInputStream input = new DataInputStream(new BufferedInputStream(tcp.getInputStream(), 8192));
            byte[] ack = new byte[28];
            input.readFully(ack);
            if (!wire.ack(ack, ack.length)) throw new IOException("The PC did not authenticate");
            byte[] session = Wire.session(ack);
            status.accept("Connected · Play audio on the PC");
            byte[] packet = new byte[1024];
            int next = 0;
            long lastAudio = 0;
            boolean streaming = false;
            while (running) {
                byte[] pcm = wire.readPcm(input, packet, session, next);
                if (pcm == null) {
                    if (streaming && SystemClock.elapsedRealtime() - lastAudio > 800) {
                        streaming = false;
                        status.accept("Connected · Play audio on the PC");
                    }
                    continue;
                }
                next++;
                if (!queue.offer(pcm)) {
                    if (!running) return;
                    throw new IOException("Playback buffer is full");
                }
                lastAudio = SystemClock.elapsedRealtime();
                if (!streaming) {
                    streaming = true;
                    status.accept("Playing from " + host.getHostAddress() + " · Smooth audio");
                }
            }
        } finally { streamSocket = null; }
    }

    private Network wifiNetwork() {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities caps = manager.getNetworkCapabilities(network);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return network;
        }
        return null;
    }

    private static InetAddress ipv4(String host) throws IOException {
        String[] parts = host.split("\\.");
        if (parts.length != 4) throw new IOException("Invalid PC address");
        byte[] bytes = new byte[4];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) Integer.parseInt(parts[i]);
        return InetAddress.getByAddress(bytes);
    }

    private static void discover(DatagramSocket udp, byte[] hello) throws IOException {
        Set<InetAddress> targets = new LinkedHashSet<>();
        Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
        while (interfaces != null && interfaces.hasMoreElements()) {
            NetworkInterface iface = interfaces.nextElement();
            if (!iface.isUp() || iface.isLoopback()) continue;
            for (InterfaceAddress address : iface.getInterfaceAddresses()) {
                if (address.getBroadcast() != null) targets.add(address.getBroadcast());
            }
        }
        targets.add(ipv4("255.255.255.255"));
        for (InetAddress target : targets) {
            try { udp.send(new DatagramPacket(hello, hello.length, target, Wire.PORT)); }
            catch (IOException ignored) { }
        }
    }

    private void play() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        AudioTrack track = null;
        AudioFocusRequest focus = null;
        AudioManager audio = context.getSystemService(AudioManager.class);
        AudioAttributes attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        try {
            track = createTrack(audio, attributes);
            int activeTarget = queue.targetBlocks();
            int outputBlocks = configureOutputBuffer(track, activeTarget);
            ByteBuffer samples = ByteBuffer.allocateDirect(Wire.PCM_BYTES);
            PcmTransition transition = new PcmTransition();
            byte[] silence = new byte[Wire.PCM_BYTES];
            boolean playing = false;
            boolean refilling = true;
            int quiet = 0;
            float oldGain = -1f;
            int rate = Wire.RATE;
            long nextRateUpdate = 0;
            double buffered = Math.max(1, activeTarget - outputBlocks);
            while (running) {
                byte[] first = playing ? null : queue.awaitStart();
                if (!running) break;
                boolean blend = false;
                int selected = queue.targetBlocks();
                if (selected != activeTarget) {
                    outputBlocks = configureOutputBuffer(track, selected);
                    if (playing && selected > activeTarget && !refilling) {
                        writeBlock(track, samples, transition.fadeOut(), true);
                        refilling = true;
                        quiet = 0;
                    } else if (playing && selected < activeTarget) {
                        blend = queue.discardOldestAbove(Math.max(1, selected - outputBlocks));
                        if (blend) refilling = false;
                    }
                    activeTarget = selected;
                    buffered = Math.max(1, activeTarget - outputBlocks);
                    if (track.setPlaybackRate(Wire.RATE) == AudioTrack.SUCCESS) rate = Wire.RATE;
                    nextRateUpdate = SystemClock.elapsedRealtime() + 1000;
                }
                byte[] pcm = playing ? queue.poll(refilling) : first;
                if (pcm == null && !playing) continue;
                if (pcm == null && quiet >= 200) {
                    track.pause();
                    track.flush();
                    playing = false;
                    continue;
                }
                if (focus == null) {
                    focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(attributes).setOnAudioFocusChangeListener(change -> {
                                if (change == AudioManager.AUDIOFOCUS_LOSS) failure.accept("Disconnected · Phone audio focus changed");
                                else gain = change == AudioManager.AUDIOFOCUS_GAIN ? 1f :
                                        change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ? 0.2f : 0f;
                            }).build();
                    if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                        throw new IllegalStateException("Phone audio focus is unavailable");
                }
                float volume = gain;
                if (volume != oldGain) { track.setVolume(volume); oldGain = volume; }
                byte[] output;
                if (pcm == null) {
                    output = refilling ? silence : transition.fadeOut();
                    refilling = true;
                    quiet++;
                } else {
                    output = transition.data(pcm, refilling || blend);
                    refilling = false;
                    quiet = 0;
                    long now = SystemClock.elapsedRealtime();
                    if (now >= nextRateUpdate) {
                        nextRateUpdate = now + 1000;
                        int target = Math.max(1, activeTarget - outputBlocks);
                        buffered = 0.8 * buffered + 0.2 * queue.size();
                        int correction = (int) Math.max(-96, Math.min(96, (buffered - target) * 4));
                        int rateStep = Math.max(-24, Math.min(24, Wire.RATE + correction - rate));
                        if (rateStep != 0 && track.setPlaybackRate(rate + rateStep) == AudioTrack.SUCCESS) rate += rateStep;
                    }
                }
                playing = writeBlock(track, samples, output, playing);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            if (running) failure.accept("Playback error · " + message(ex));
        } finally {
            if (track != null) track.release();
            if (focus != null) audio.abandonAudioFocusRequest(focus);
        }
    }

    private boolean writeBlock(AudioTrack track, ByteBuffer samples, byte[] pcm, boolean playing) {
        samples.clear();
        samples.put(pcm).flip();
        while (running && samples.hasRemaining()) {
            int written = track.write(samples, samples.remaining(), AudioTrack.WRITE_BLOCKING);
            if (written <= 0) throw new IllegalStateException("Android audio write failed (" + written + ")");
            if (!playing) { track.play(); playing = true; }
        }
        return playing;
    }

    private static int configureOutputBuffer(AudioTrack track, int targetBlocks) {
        int outputBlocks = Math.max(2, Math.min(MAX_OUTPUT_BLOCKS, targetBlocks / 4));
        int appliedFrames = track.setBufferSizeInFrames(outputBlocks * Wire.FRAMES);
        if (appliedFrames <= 0) appliedFrames = track.getBufferSizeInFrames();
        if (Build.VERSION.SDK_INT >= 31 && appliedFrames > 0) track.setStartThresholdInFrames(appliedFrames);
        return appliedFrames > 0 ? (appliedFrames + Wire.FRAMES - 1) / Wire.FRAMES : outputBlocks;
    }

    private static AudioTrack createTrack(AudioManager audio, AudioAttributes attributes) {
        int channel = AudioFormat.CHANNEL_OUT_STEREO;
        int encoding = AudioFormat.ENCODING_PCM_16BIT;
        int minimum = AudioTrack.getMinBufferSize(Wire.RATE, channel, encoding);
        if (minimum < 0) throw new IllegalStateException("48 kHz stereo playback is unavailable");
        AudioFormat format = new AudioFormat.Builder().setSampleRate(Wire.RATE).setChannelMask(channel)
                .setEncoding(encoding).build();
        AudioTrack track = new AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
                .setBufferSizeInBytes(Math.max(minimum, Wire.PCM_BYTES * MAX_OUTPUT_BLOCKS))
                .setTransferMode(AudioTrack.MODE_STREAM).build();
        try {
            if (track.getState() != AudioTrack.STATE_INITIALIZED) throw new IllegalStateException("Could not open the speaker");
            for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (device.getType() != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) continue;
                track.setPreferredDevice(device);
                break;
            }
            return track;
        } catch (RuntimeException ex) { track.release(); throw ex; }
    }

    private static String message(Exception ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }
}
