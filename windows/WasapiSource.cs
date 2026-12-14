using System;
using System.Runtime.InteropServices;
using System.Threading;

namespace PocketSpeaker
{
    sealed class WasapiSource : IDisposable
    {
        static readonly Guid FloatFormat = new Guid("00000003-0000-0010-8000-00aa00389b71");
        static readonly Guid PcmFormat = new Guid("00000001-0000-0010-8000-00aa00389b71");
        readonly AutoResetEvent ready = new AutoResetEvent(false);
        IMMDeviceEnumerator enumerator;
        IMMDevice endpoint;
        IAudioClient client;
        IAudioCaptureClient capture;
        bool started;
        bool isFloat;
        int sampleBytes;
        int blockAlign;
        public int SampleRate { get; private set; }
        public int Channels { get; private set; }
        public WaitHandle Ready { get { return ready; } }

        public WasapiSource()
        {
            try
            {
                enumerator = (IMMDeviceEnumerator)Activator.CreateInstance(Type.GetTypeFromCLSID(
                    new Guid("bcde0395-e52f-467c-8e3d-c4579291692e")));
                enumerator.GetDefaultAudioEndpoint(0, 1, out endpoint);
                Guid clientId = typeof(IAudioClient).GUID;
                object audioClient;
                endpoint.Activate(ref clientId, 23, IntPtr.Zero, out audioClient);
                client = (IAudioClient)audioClient;
                IntPtr format;
                client.GetMixFormat(out format);
                try
                {
                    ReadFormat(format);
                    const uint loopbackAndEvent = 0x00020000 | 0x00040000;
                    client.Initialize(0, loopbackAndEvent, 0, 0, format, IntPtr.Zero);
                }
                finally { Marshal.FreeCoTaskMem(format); }
                client.SetEventHandle(ready.SafeWaitHandle.DangerousGetHandle());
                Guid captureId = typeof(IAudioCaptureClient).GUID;
                object audioCapture;
                client.GetService(ref captureId, out audioCapture);
                capture = (IAudioCaptureClient)audioCapture;
                client.Start();
                started = true;
            }
            catch (COMException ex)
            {
                Dispose();
                throw new InvalidOperationException("Could not open Windows playback audio (0x" +
                    ex.ErrorCode.ToString("X8") + "). Check the default sound output and restart the sender.", ex);
            }
            catch { Dispose(); throw; }
        }

        void ReadFormat(IntPtr format)
        {
            int formatTag = (ushort)Marshal.ReadInt16(format);
            Channels = Marshal.ReadInt16(format, 2);
            SampleRate = Marshal.ReadInt32(format, 4);
            blockAlign = Marshal.ReadInt16(format, 12);
            int bits = Marshal.ReadInt16(format, 14);
            sampleBytes = bits / 8;
            Guid subtype = formatTag == 0xfffe && Marshal.ReadInt16(format, 16) >= 22
                ? (Guid)Marshal.PtrToStructure(IntPtr.Add(format, 24), typeof(Guid))
                : formatTag == 3 ? FloatFormat : formatTag == 1 ? PcmFormat : Guid.Empty;
            isFloat = subtype == FloatFormat;
            bool supported = isFloat ? bits == 32 : subtype == PcmFormat && (bits == 16 || bits == 24 || bits == 32);
            if (!supported || Channels < 1 || SampleRate < 1 || blockAlign < Channels * sampleBytes)
                throw new InvalidOperationException("This Windows output uses an unsupported audio format.");
        }

        public void Drain(Action<IntPtr, int, bool, bool> use)
        {
            try
            {
                uint frames;
                capture.GetNextPacketSize(out frames);
                for (int i = 0; frames > 0 && i < 32; i++)
                {
                    IntPtr data;
                    uint flags;
                    ulong position, time;
                    capture.GetBuffer(out data, out frames, out flags, out position, out time);
                    try { if (frames > 0) use(data, (int)frames, (flags & 2) != 0, (flags & 1) != 0); }
                    finally { capture.ReleaseBuffer(frames); }
                    capture.GetNextPacketSize(out frames);
                }
            }
            catch (COMException ex)
            {
                throw new InvalidOperationException("Windows playback audio changed or was interrupted. Restart the sender (0x" +
                    ex.ErrorCode.ToString("X8") + ").", ex);
            }
        }

        public unsafe double ReadSample(IntPtr data, int frame, int channel)
        {
            byte* sample = (byte*)data + frame * blockAlign + channel * sampleBytes;
            if (isFloat) return *(float*)sample;
            if (sampleBytes == 2) return *(short*)sample / 32768.0;
            if (sampleBytes == 4) return *(int*)sample / 2147483648.0;
            int value = sample[0] | sample[1] << 8 | (sbyte)sample[2] << 16;
            return value / 8388608.0;
        }

        public void Dispose()
        {
            if (started)
            {
                try { client.Stop(); } catch (COMException) { }
                started = false;
            }
            Release(ref capture);
            Release(ref client);
            Release(ref endpoint);
            Release(ref enumerator);
            ready.Dispose();
        }

        static void Release<T>(ref T value) where T : class
        {
            if (value != null) Marshal.ReleaseComObject(value);
            value = null;
        }
    }

    [ComImport, Guid("a95664d2-9614-4f35-a746-de8db63617e6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMMDeviceEnumerator
    {
        void EnumAudioEndpoints();
        void GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice endpoint);
    }

    [ComImport, Guid("d666063f-1587-4e43-81f1-b948e807363f"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMMDevice
    {
        void Activate(ref Guid iid, uint context, IntPtr parameters, [MarshalAs(UnmanagedType.IUnknown)] out object value);
    }

    [ComImport, Guid("1cb9ad4c-dbfa-4c32-b178-c2f568a703b2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioClient
    {
        void Initialize(int mode, uint flags, long duration, long period, IntPtr format, IntPtr session);
        void GetBufferSize(out uint frames);
        void GetStreamLatency(out long latency);
        void GetCurrentPadding(out uint frames);
        void IsFormatSupported();
        void GetMixFormat(out IntPtr format);
        void GetDevicePeriod(out long defaultPeriod, out long minimumPeriod);
        void Start();
        void Stop();
        void Reset();
        void SetEventHandle(IntPtr handle);
        void GetService(ref Guid iid, [MarshalAs(UnmanagedType.IUnknown)] out object value);
    }

    [ComImport, Guid("c8adbd64-e71e-48a0-a4de-185c395cd317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IAudioCaptureClient
    {
        void GetBuffer(out IntPtr data, out uint frames, out uint flags, out ulong position, out ulong time);
        void ReleaseBuffer(uint frames);
        void GetNextPacketSize(out uint frames);
    }
}
