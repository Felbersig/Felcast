FELCAST
=======

Casts an Android phone's screen and audio to a cheap Android TV projector
over Wi-Fi. Two apps: a sender for the phone and a receiver for the projector.

Why not just use Miracast? It runs over Wi-Fi Direct, caps out around
10-15 Mbps and has almost no buffering, so it stutters a lot. I don't care
about latency here (watching videos), so Felcast goes through the normal
Wi-Fi network and buffers a bit to stay smooth.

Why not USB? I tried first. It can't work on this hardware: the projector's
only USB port is wired as a device (otg_role = usb_device, not switchable
without root), and the phone is also a device on a USB-A to USB-C cable.
Two devices, no host.


HOW IT WORKS
------------
- Sender: MediaProjection -> MediaCodec (HEVC, AVC fallback) at up to
  1280x720, 30 fps. Audio is captured with AudioPlaybackCapture and sent as
  raw PCM 48 kHz stereo (no re-encoding).
- Bitrate starts around 8 Mbps and adapts every 3 s between 1.5 and 45 Mbps
  depending on how full the send queue gets.
- Receiver: TCP server on port 47346, hardware decoding to a Surface,
  AudioTrack for sound, 120 ms jitter buffer.
- Discovery: the sender broadcasts a UDP probe on port 47345 and the
  receiver answers, so no IP to type with the remote. You can still enter
  the IP manually if your router blocks broadcast.
- Rotating the phone rebuilds the encoding session (after 400 ms so the
  rotation animation is done).

Frame format, 20-byte big-endian header + payload:
   0  u32  magic "FELC"
   4  u8   type
   5  u8   flags (bit 0 = key frame)
   6  u16  reserved
   8  u32  payload size
  12  i64  pts in microseconds (sender's monotonic clock)

Modules: common (protocol, discovery, Transport interface), sender, receiver.
The transport is behind an interface so a USB link could be plugged in
later; the old AOA host code is kept in docs/usb-aoa/.


BUILD / INSTALL
---------------
Needs JDK 21 and the Android SDK.

  .\build.ps1                 build both APKs
  .\build.ps1 -Receiver       build + install on the projector (adb)
  .\build.ps1 -Sender         build + install on the phone (adb)
  .\build.ps1 -JavaHome <jdk> if JAVA_HOME points to the wrong JDK

Wireless adb works fine for both: adb connect <device-ip>:5555


USAGE
-----
Same Wi-Fi network for both. Open "Felcast Receveur" on the projector,
open Felcast on the phone, tap "Demarrer la diffusion" and accept the
screen capture prompt. (UI is in French.)


LIMITATIONS
-----------
- Apps using FLAG_SECURE (Netflix, Disney+, banking apps...) show a black
  screen. That's Android, can't be bypassed.
- Apps that opt out of audio capture (Spotify, most DRM apps) play without
  sound.
- If the phone connects on 2.4 GHz while the projector is on 5 GHz, quality
  drops. Splitting the SSIDs on the router fixes it.
