using System;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;

namespace PocketSpeaker
{
    static class Relay
    {
        public const int Port = 45920;

        public static void Run(byte[] secret, ManualResetEvent stop, Action<string> report)
        {
            using (var socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp))
            using (var helloMac = new HMACSHA256(Derive(secret, "hello", new byte[0])))
            using (var random = RandomNumberGenerator.Create())
            using (var source = new WasapiSource())
            using (var reliable = new ReliableServer(secret))
            {
                socket.ExclusiveAddressUse = true;
                socket.Blocking = false;
                socket.Bind(new IPEndPoint(IPAddress.Any, Port));
                var clock = Stopwatch.StartNew();
                var buffer = new byte[2048];
                var wait = new WaitHandle[] { stop, source.Ready };
                Peer peer = null;
                ReliableServer.Connection smooth = null;
                var packetizer = new Packetizer(source.SampleRate, pcm =>
                {
                    if (smooth != null) smooth.Offer(pcm);
                    else if (peer != null) peer.SendAudio(socket, pcm, random);
                });
                try
                {
                    report("Waiting for phone");
                    while (!stop.WaitOne(0))
                    {
                        ReliableServer.Connection current = reliable.Current;
                        if (current != smooth)
                        {
                            smooth = current;
                            if (peer != null) { peer.Dispose(); peer = null; }
                            packetizer.Reset();
                            report(smooth == null ? "Waiting for phone" : "Phone connected · Smooth audio · " + smooth.Address);
                        }
                        if (peer != null && clock.ElapsedMilliseconds - peer.LastHello > 4200)
                        {
                            peer.Dispose();
                            peer = null;
                            packetizer.Reset();
                            report("Waiting for phone");
                        }

                        for (int i = 0; i < 32 && socket.Poll(0, SelectMode.SelectRead); i++)
                        {
                            EndPoint sender = new IPEndPoint(IPAddress.Any, 0);
                            int count;
                            try { count = socket.ReceiveFrom(buffer, ref sender); }
                            catch (SocketException ex)
                            {
                                if (IsTransient(ex)) break;
                                if (ex.SocketErrorCode == SocketError.MessageSize) continue;
                                throw;
                            }
                            if (count != 36) continue;
                            if (ValidHello(buffer, 'D', helloMac))
                            {
                                using (var discovery = new Peer(secret, NonceFrom(buffer), random, (IPEndPoint)sender))
                                    discovery.Acknowledge(socket);
                                continue;
                            }
                            if (smooth != null || !ValidHello(buffer, 'H', helloMac)) continue;
                            if (peer == null)
                            {
                                peer = new Peer(secret, NonceFrom(buffer), random, (IPEndPoint)sender);
                                packetizer.Reset();
                                report("Phone connected · " + peer.Address.Address);
                            }
                            if (!peer.Address.Equals(sender) || !Matches(peer.Nonce, 0, buffer, 4, 16)) continue;
                            peer.LastHello = clock.ElapsedMilliseconds;
                            peer.Acknowledge(socket);
                        }

                        source.Drain((data, frames, silent, discontinuity) =>
                        {
                            if (peer == null && smooth == null) return;
                            if (discontinuity) packetizer.Reset();
                            for (int i = 0; i < frames; i++)
                            {
                                double left = silent ? 0 : source.ReadSample(data, i, 0);
                                double right = silent || source.Channels == 1 ? left : source.ReadSample(data, i, 1);
                                packetizer.Add(left, right);
                            }
                        });
                        if (WaitHandle.WaitAny(wait, 12) == 0) break;
                    }
                }
                finally { if (peer != null) peer.Dispose(); }
            }
        }

        internal static bool ValidHello(byte[] bytes, char type, HMACSHA256 mac)
        {
            return Magic(bytes, type) && Matches(mac.ComputeHash(bytes, 0, 20), 0, bytes, 20, 16);
        }

        internal static byte[] NonceFrom(byte[] hello)
        {
            byte[] nonce = new byte[16];
            Buffer.BlockCopy(hello, 4, nonce, 0, nonce.Length);
            return nonce;
        }

        internal static byte[] Derive(byte[] key, string label, byte[] nonce)
        {
            byte[] prefix = Encoding.ASCII.GetBytes("PocketSpeaker/1/" + label + "/");
            byte[] input = new byte[prefix.Length + nonce.Length];
            Buffer.BlockCopy(prefix, 0, input, 0, prefix.Length);
            Buffer.BlockCopy(nonce, 0, input, prefix.Length, nonce.Length);
            using (var mac = new HMACSHA256(key)) return mac.ComputeHash(input);
        }

        static bool Magic(byte[] bytes, char type)
        {
            return bytes[0] == 'P' && bytes[1] == 'R' && bytes[2] == type && bytes[3] == '1';
        }

        static bool Matches(byte[] a, int left, byte[] b, int right, int count)
        {
            int difference = 0;
            for (int i = 0; i < count; i++) difference |= a[left + i] ^ b[right + i];
            return difference == 0;
        }

        static bool IsTransient(SocketException error)
        {
            return error.SocketErrorCode == SocketError.WouldBlock ||
                error.SocketErrorCode == SocketError.NoBufferSpaceAvailable ||
                error.SocketErrorCode == SocketError.ConnectionReset ||
                error.SocketErrorCode == SocketError.NetworkUnreachable ||
                error.SocketErrorCode == SocketError.HostUnreachable;
        }

        internal sealed class Peer : IDisposable
        {
            readonly Aes cipher = Aes.Create();
            readonly HMACSHA256 mac;
            readonly byte[] iv = new byte[16];
            readonly byte[] audio = new byte[1024];
            readonly byte[] ack = new byte[28];
            uint sequence;
            public readonly byte[] Nonce;
            public readonly IPEndPoint Address;
            public long LastHello;

            public Peer(byte[] key, byte[] nonce, RandomNumberGenerator random, IPEndPoint address)
            {
                Nonce = nonce;
                Address = address;
                cipher.Key = Derive(key, "audio", nonce);
                mac = new HMACSHA256(Derive(key, "integrity", nonce));
                byte[] session = new byte[8];
                random.GetBytes(session);
                audio[0] = ack[0] = (byte)'P';
                audio[1] = ack[1] = (byte)'R';
                audio[2] = (byte)'A';
                ack[2] = (byte)'K';
                audio[3] = ack[3] = (byte)'1';
                Buffer.BlockCopy(session, 0, audio, 4, 8);
                Buffer.BlockCopy(session, 0, ack, 4, 8);
                Tag(ack);
            }

            void Tag(byte[] bytes)
            {
                int end = bytes.Length - 16;
                Buffer.BlockCopy(mac.ComputeHash(bytes, 0, end), 0, bytes, end, 16);
            }

            public void Acknowledge(Socket socket) { Send(socket, ack); }

            public byte[] Acknowledgement { get { return ack; } }

            public void SendAudio(Socket socket, byte[] pcm, RandomNumberGenerator random)
            {
                Send(socket, EncodeAudio(pcm, random));
            }

            public byte[] EncodeAudio(byte[] pcm, RandomNumberGenerator random)
            {
                uint number = sequence++;
                audio[12] = (byte)(number >> 24);
                audio[13] = (byte)(number >> 16);
                audio[14] = (byte)(number >> 8);
                audio[15] = (byte)number;
                random.GetBytes(iv);
                Buffer.BlockCopy(iv, 0, audio, 16, 16);
                using (var encoder = cipher.CreateEncryptor(cipher.Key, iv))
                {
                    byte[] encrypted = encoder.TransformFinalBlock(pcm, 0, pcm.Length);
                    Buffer.BlockCopy(encrypted, 0, audio, 32, encrypted.Length);
                }
                Tag(audio);
                return audio;
            }

            void Send(Socket socket, byte[] bytes)
            {
                try { socket.SendTo(bytes, Address); }
                catch (SocketException ex) { if (!IsTransient(ex)) throw; }
            }

            public void Dispose() { mac.Dispose(); cipher.Dispose(); }
        }
    }

    sealed class Packetizer
    {
        const int OutputRate = 48000;
        readonly byte[] block = new byte[960];
        readonly int inputRate;
        readonly Action<byte[]> emit;
        int offset;
        int phase;
        double lastLeft, lastRight;
        bool hasPrevious;

        public Packetizer(int inputRate, Action<byte[]> emit) { this.inputRate = inputRate; this.emit = emit; }

        public void Reset() { offset = 0; phase = 0; hasPrevious = false; }

        public void Add(double left, double right)
        {
            if (!hasPrevious)
            {
                Write(left, right);
                phase = inputRate;
                hasPrevious = true;
            }
            else
            {
                while (phase <= OutputRate)
                {
                    double fraction = (double)phase / OutputRate;
                    Write(lastLeft + (left - lastLeft) * fraction, lastRight + (right - lastRight) * fraction);
                    phase += inputRate;
                }
                phase -= OutputRate;
            }
            lastLeft = left;
            lastRight = right;
        }

        void Write(double left, double right)
        {
            WriteSample(left);
            WriteSample(right);
            if (offset != block.Length) return;
            emit(block);
            offset = 0;
        }

        void WriteSample(double sample)
        {
            int pcm = Double.IsNaN(sample) ? 0 : (int)Math.Max(-32768, Math.Min(32767, sample * 32768));
            block[offset++] = (byte)pcm;
            block[offset++] = (byte)(pcm >> 8);
        }
    }
}
