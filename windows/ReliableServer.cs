using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Threading;

namespace PocketSpeaker
{
    sealed class ReliableServer : IDisposable
    {
        readonly byte[] key;
        readonly TcpListener listener = new TcpListener(IPAddress.Any, Relay.Port);
        readonly object gate = new object();
        readonly Thread worker;
        volatile Connection current;
        TcpClient pending;
        volatile bool closing;

        public Connection Current { get { return current; } }

        public ReliableServer(byte[] key)
        {
            this.key = key;
            listener.Server.ExclusiveAddressUse = true;
            listener.Start(4);
            worker = new Thread(Accept) { IsBackground = true, Name = "Pocket Speaker TCP" };
            worker.Start();
        }

        void Accept()
        {
            using (var mac = new HMACSHA256(Relay.Derive(key, "hello", new byte[0])))
            using (var random = RandomNumberGenerator.Create())
            {
                while (!closing)
                {
                    TcpClient client;
                    try { client = listener.AcceptTcpClient(); }
                    catch (SocketException) { if (closing) return; Thread.Sleep(100); continue; }
                    catch (InvalidOperationException) { return; }
                    using (client)
                    {
                        lock (gate)
                        {
                            if (closing) return;
                            pending = client;
                        }
                        try { Serve(client, mac, random); }
                        catch (IOException) { }
                        catch (SocketException) { }
                        catch (ObjectDisposedException) { }
                        catch (InvalidOperationException) { }
                        finally
                        {
                            current = null;
                            lock (gate) pending = null;
                        }
                    }
                }
            }
        }

        void Serve(TcpClient client, HMACSHA256 mac, RandomNumberGenerator random)
        {
            client.NoDelay = true;
            client.SendBufferSize = 32768;
            var address = (IPEndPoint)client.Client.RemoteEndPoint;
            using (NetworkStream stream = client.GetStream())
            {
                stream.WriteTimeout = 1500;
                byte[] hello = new byte[36];
                if (!ReadHello(stream, hello) || !Relay.ValidHello(hello, 'T', mac)) return;
                using (var peer = new Relay.Peer(key, Relay.NonceFrom(hello), random, address))
                {
                    var connection = new Connection(client, address.Address);
                    lock (gate)
                    {
                        if (closing) return;
                        current = connection;
                    }
                    try { connection.Send(stream, peer, random); }
                    finally { connection.Close(); }
                }
            }
        }

        static bool ReadHello(NetworkStream stream, byte[] hello)
        {
            var timer = Stopwatch.StartNew();
            int offset = 0;
            while (offset < hello.Length)
            {
                int remaining = 1200 - (int)timer.ElapsedMilliseconds;
                if (remaining <= 0) return false;
                stream.ReadTimeout = remaining;
                int count = stream.Read(hello, offset, hello.Length - offset);
                if (count == 0) return false;
                offset += count;
            }
            return true;
        }

        public void Dispose()
        {
            lock (gate)
            {
                closing = true;
                if (current != null) current.Close();
                if (pending != null) pending.Close();
                listener.Stop();
            }
            worker.Join(2000);
        }

        internal sealed class Connection
        {
            const int BacklogBlocks = 200;
            readonly TcpClient client;
            readonly Queue<byte[]> blocks = new Queue<byte[]>();
            bool closed;
            public IPAddress Address { get; private set; }

            public Connection(TcpClient client, IPAddress address) { this.client = client; Address = address; }

            public void Offer(byte[] pcm)
            {
                lock (blocks)
                {
                    if (closed) return;
                    if (blocks.Count < BacklogBlocks)
                    {
                        blocks.Enqueue((byte[])pcm.Clone());
                        Monitor.Pulse(blocks);
                        return;
                    }
                }
                Close();
            }

            public void Send(Stream stream, Relay.Peer peer, RandomNumberGenerator random)
            {
                byte[] ack = peer.Acknowledgement;
                stream.Write(ack, 0, ack.Length);
                byte[] batch = new byte[4096];
                var pcm = new byte[4][];
                while (true)
                {
                    int count = 0;
                    lock (blocks)
                    {
                        if (blocks.Count == 0 && !closed) Monitor.Wait(blocks, 350);
                        if (closed) return;
                        while (count < pcm.Length && blocks.Count > 0) pcm[count++] = blocks.Dequeue();
                    }
                    int length = 0;
                    for (int i = 0; i < count; i++)
                    {
                        byte[] packet = peer.EncodeAudio(pcm[i], random);
                        Buffer.BlockCopy(packet, 0, batch, length, packet.Length);
                        length += packet.Length;
                    }
                    if (length == 0) stream.Write(ack, 0, ack.Length);
                    else stream.Write(batch, 0, length);
                }
            }

            public void Close()
            {
                lock (blocks)
                {
                    if (closed) return;
                    closed = true;
                    blocks.Clear();
                    Monitor.PulseAll(blocks);
                }
                client.Close();
            }
        }
    }
}
