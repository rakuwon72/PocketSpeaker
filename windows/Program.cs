using System;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Threading;
using System.Windows.Forms;

namespace PocketSpeaker
{
    static class Program
    {
        [STAThread]
        static void Main()
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            try { Application.Run(new SenderWindow()); }
            catch (Exception ex) { MessageBox.Show(ex.Message, "Pocket Speaker"); }
        }
    }

    sealed class SenderWindow : Form
    {
        readonly string keyPath = Path.Combine(Environment.GetFolderPath(
            Environment.SpecialFolder.LocalApplicationData), "PocketSpeaker", "pairing.key");
        readonly TextBox pairingCode = new TextBox();
        readonly Label status = new Label();
        readonly Label address = new Label();
        readonly Button start = new Button();
        readonly Button rotate = new Button();
        byte[] key;
        Thread worker;
        ManualResetEvent stop;

        public SenderWindow()
        {
            Text = "Pocket Speaker 0.3";
            Font = new Font("Segoe UI", 10F);
            BackColor = Color.FromArgb(247, 249, 247);
            ForeColor = Color.FromArgb(26, 49, 40);
            AutoScaleMode = AutoScaleMode.Font;
            ClientSize = new Size(520, 270);
            MinimumSize = new Size(520, 300);
            StartPosition = FormStartPosition.CenterScreen;
            var layout = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown,
                WrapContents = false, Padding = new Padding(22, 14, 12, 10), AutoScroll = true };
            Controls.Add(layout);
            layout.Controls.Add(new Label { Text = "Pocket Speaker", AutoSize = true,
                Font = new Font(Font, FontStyle.Bold), Margin = new Padding(3, 3, 3, 7) });
            layout.Controls.Add(new Label { Text = "Play this PC’s audio on your Android phone.", AutoSize = true });
            layout.Controls.Add(address);
            address.AutoSize = true;
            address.Margin = new Padding(3, 12, 3, 5);
            layout.Controls.Add(new Label { Text = "Pairing code", AutoSize = true });
            var row = new FlowLayoutPanel { AutoSize = true, Margin = new Padding(0), WrapContents = false };
            pairingCode.ReadOnly = true;
            pairingCode.Font = new Font("Consolas", 11F);
            pairingCode.Width = 232;
            row.Controls.Add(pairingCode);
            var copy = new Button { Text = "Copy", AutoSize = true };
            copy.Click += delegate { try { Clipboard.SetText(pairingCode.Text); } catch (System.Runtime.InteropServices.ExternalException) { pairingCode.SelectAll(); } };
            row.Controls.Add(copy);
            rotate.Text = "New code";
            rotate.AutoSize = true;
            rotate.Click += delegate
            {
                if (MessageBox.Show(this, "Generate a new code and forget the previous pairing?", Text,
                    MessageBoxButtons.OKCancel) == DialogResult.OK)
                {
                    try { SetKey(CreateKey()); }
                    catch (Exception ex) { status.Text = ex.Message; }
                }
            };
            row.Controls.Add(rotate);
            layout.Controls.Add(row);
            start.Text = "Start sender";
            start.AutoSize = true;
            start.Margin = new Padding(3, 14, 3, 4);
            start.Click += delegate { if (worker == null) StartSender(); else StopSender(); };
            layout.Controls.Add(start);
            status.AutoSize = true;
            status.MaximumSize = new Size(460, 0);
            status.Text = "Sender stopped";
            layout.Controls.Add(status);
            RefreshAddress();
            var timer = new System.Windows.Forms.Timer { Interval = 5000 };
            timer.Tick += delegate { RefreshAddress(); };
            timer.Start();
            FormClosed += delegate { timer.Dispose(); if (stop != null) stop.Set(); };

            byte[] stored = File.Exists(keyPath) ? File.ReadAllBytes(keyPath) : new byte[0];
            if (stored.Length == 16) DisplayKey(stored); else SetKey(CreateKey());
        }

        void RefreshAddress()
        {
            try
            {
                var ips = NetworkInterface.GetAllNetworkInterfaces()
                    .Where(n => n.OperationalStatus == OperationalStatus.Up &&
                        (n.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 ||
                         n.NetworkInterfaceType == NetworkInterfaceType.Ethernet))
                    .SelectMany(n => n.GetIPProperties().UnicastAddresses)
                    .Select(n => n.Address).Where(a => a.AddressFamily == AddressFamily.InterNetwork)
                    .Select(a => a.ToString()).Distinct().Take(3).ToArray();
                address.Text = ips.Length == 0 ? "PC address unavailable" : "PC address  " + String.Join("   ", ips);
            }
            catch (NetworkInformationException) { address.Text = "PC address unavailable"; }
        }

        static byte[] CreateKey()
        {
            byte[] value = new byte[16];
            using (var random = RandomNumberGenerator.Create()) random.GetBytes(value);
            return value;
        }

        void SetKey(byte[] value)
        {
            Directory.CreateDirectory(Path.GetDirectoryName(keyPath));
            File.WriteAllBytes(keyPath, value);
            DisplayKey(value);
        }

        void DisplayKey(byte[] value)
        {
            key = value;
            pairingCode.Text = Convert.ToBase64String(key).TrimEnd('=').Replace('+', '-').Replace('/', '_');
        }

        void StartSender()
        {
            stop = new ManualResetEvent(false);
            var signal = stop;
            var secret = key;
            worker = new Thread(delegate()
            {
                string result = "Sender stopped";
                try { Relay.Run(secret, signal, message => OnUi(() => status.Text = message)); }
                catch (Exception ex) { result = ex.Message; }
                OnUi(delegate
                {
                    signal.Dispose();
                    stop = null;
                    worker = null;
                    rotate.Enabled = true;
                    start.Enabled = true;
                    start.Text = "Start sender";
                    status.Text = result;
                });
            });
            worker.IsBackground = true;
            worker.SetApartmentState(ApartmentState.MTA);
            rotate.Enabled = false;
            start.Text = "Stop sender";
            status.Text = "Starting sender…";
            worker.Start();
        }

        void StopSender()
        {
            start.Enabled = false;
            stop.Set();
        }

        void OnUi(Action action)
        {
            try { BeginInvoke(action); }
            catch (InvalidOperationException) { }
        }
    }
}
