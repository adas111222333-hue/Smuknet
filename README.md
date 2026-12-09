# SmukNet

Share your phone's mobile data with your laptop over Wi-Fi Direct, like PdaNet,
but with **UDP support**, so games (CS2 and others), voice chat and QUIC work.
Traffic leaves from the app's own connections on mobile data, the same way PdaNet does.

## Phone
1. Build with `./build.sh` (or grab the APK from the GitHub Actions run) and install it.
2. Open SmukNet → tap the big button. Allow "Nearby devices" + notifications.
3. Tap "Allow running in background" once.

- Live mobile ping graph with jitter/loss + 5G/LTE label, live speed, devices
- **Black screen**: screen goes black (stays on so Wi-Fi stays in low-latency mode);
  tap to show "slide to unlock"
- Game boost: low-latency mode, game packets on Wi-Fi's priority queue, urgent-priority UDP relay
- Settings: Wi-Fi name, password, band
- QR code pairing (standard Wi-Fi QR — any phone camera can read it too)
- Data usage per day / month with a monthly limit (warns at 80% and 100%, can auto-stop)
- Devices list with data per device, names, and Kick / Unblock
- Alerts when devices connect/disconnect; auto-stop when idle or at low battery
- Quick Settings tiles ("Share data", "Get internet") and a home screen widget
- Ping is only measured while the app is open (low-latency mode is a separate gaming switch)

## Another Android phone
Install SmukNet on it too → **Get internet from another phone** → tap the phone in the
list of nearby SmukNet phones → type its password (saved per phone). Android asks once to connect to the other phone and
once to allow SmukNet's VPN. Everything on that phone (games and UDP included) then goes
through the sharing phone. If the link drops you get a notification and it reconnects by
itself (the VPN stays up meanwhile, so apps don't leak onto the phone's own data).
Uses hev-socks5-tunnel (MIT, `app/libs/`).

## Laptop (CachyOS / KDE)
Wi-Fi AP Picker → **Connect phone**. It joins SmukNet, then starts a virtual
network adapter (hev-socks5-tunnel) so everything, TCP and UDP, goes
through the phone.

Other devices: join the Wi-Fi and use SOCKS5 proxy `192.168.49.1:1080`.

## Build
```
./build.sh            # → SmukNet.apk
./build.sh install    # build + install over USB (USB debugging on)
```
The first run downloads the Android SDK and Gradle (one time).
