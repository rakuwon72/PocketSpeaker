# Pocket Speaker

Turn your Android phone into a speaker for your Windows PC over Wi-Fi.

[Pocket Speaker website](https://rakuwon72.github.io/PocketSpeaker/) · [Download the apps](https://github.com/rakuwon72/PocketSpeaker/releases/latest)

## Why I built it

My laptop speakers had blown, and the dialogue was so distorted that it was hard to follow. I wanted to watch a movie with my family, and I didn’t have a Bluetooth speaker. My phone’s speaker worked fine, so I wondered if I could use the laptop as the screen and the phone as the speaker.

I searched for a way to do that and found AudioRelay. It did what I was looking for, but the audio kept stuttering on my setup. Its Premium tier was paid, and I wanted to see if I could build something myself.

That’s how Pocket Speaker started. I wanted to be able to choose how quickly the audio arrives and how much time it has to recover when the Wi-Fi hiccups.

## Connect

You’ll need **Windows 10 version 1703 or later**, **Android 8 or later**, and a Wi-Fi network both devices can join.

1. Download **PocketSpeaker.exe** and **PocketSpeaker.apk** from the [latest release](https://github.com/rakuwon72/PocketSpeaker/releases/latest). You can also [build both apps from source](#build-from-source).
2. On Windows, open **PocketSpeaker.exe** and click **Start sender**. The window shows your pairing code and PC address.
3. Install **PocketSpeaker.apk** on your phone. Open it, enter the pairing code, and tap **Connect**. If your PC doesn’t show up, enter the IPv4 address from the Windows window.
4. Play something on your PC and use your phone’s media volume to adjust the sound. Tap **Disconnect** when you’re done.

If Windows asks for firewall access, allow Pocket Speaker on your trusted **Private** network. The apps communicate locally and work without an internet connection once both devices are on the same network.

## Choose your playback buffer

Open the **Playback buffer** slider on Android. It runs from **50 to 600 ms** in **25 ms** steps, starts at **300 ms**, and remembers your choice. You can change it while audio is playing.

| Buffer | When to use it |
| --- | --- |
| **50–100 ms** | Start here for games or video on stable Wi-Fi when timing matters. |
| **150–300 ms** | Try this range for everyday listening or if a lower setting stutters. |
| **350–600 ms** | Turn it up for music or patchy Wi-Fi when a longer delay is acceptable. |

Higher settings give late audio more time to arrive, which can mean fewer dropouts. Every setting uses the same **uncompressed 48 kHz, 16-bit stereo PCM**. The number on the slider is the buffer target. Actual delay also includes Windows capture, network transit, and Android playback. For movies, use the lowest setting that plays smoothly enough to keep dialogue in sync.

## How it works

The Windows sender uses **WASAPI loopback** to capture the audio going to the default playback device. The phone finds the PC over **UDP** or connects to the address you enter. The apps verify the pairing code and stream encrypted audio over **TCP**. On the phone, a buffer lets Android play audio at a steady pace during brief Wi-Fi stalls.

## Troubleshooting

- **Can’t connect?** Check that the sender says **Waiting for phone**, both devices are on the same network, and the pairing code matches. Try the PC’s IPv4 address if discovery fails. Discovery uses UDP port **45920**, and audio uses TCP port **45920**.
- **Sound keeps cutting out?** Raise the buffer and try the same clip again. Longer network stalls can still require rebuffering.
- **Hearing an echo?** The laptop can keep playing audio while the phone plays a delayed copy. Try lowering the laptop volume while checking that the stream remains audible.
- **Changed the Windows output device?** Restart the sender so it captures the new default output.

## Build from source

On Windows, install **Android SDK Platform 36**, **Android Build Tools 36.0.0**, and a **JDK**. The JDK bundled with Android Studio works. Open PowerShell in the source directory and run the build script.

```powershell
.\build.ps1
```

The build writes **PocketSpeaker.exe** and a development-signed **PocketSpeaker.apk** to `dist/`. The script accepts `-AndroidSdk`, `-Java`, `-Output`, and `-SigningKey` if your setup uses different paths. Keep the same signing key for subsequent Android updates.
