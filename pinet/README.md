# PiNet

An Android app that sets up a Raspberry Pi's networking from a phone, over a USB cable.

Plug the Pi into the phone. PiNet turns on the phone's Ethernet tethering so the Pi gets an
address (and internet) from the phone, finds the Pi on that link, signs in over SSH with the
user name and password you give, and then shows and changes the Pi's network setup:

- **Overview** – model, system, NetworkManager version, every network device with its state,
  addresses, gateway and DNS.
- **Wi-Fi** – scan, join (including hidden networks), disconnect, saved networks.
- **Hotspot** – run a Wi-Fi access point on the Pi: name, password, band, channel, address;
  see who is connected.
- **Addresses** – per connection: DHCP client, static address, shared (the Pi is gateway and
  DHCP server) or disabled, for one connection or several at once. DHCP server range, lease
  time, DNS and domain, for all shared networks or per device. Current leases.
- **Portal** – a captive portal on any network the Pi serves: everyone who joins is sent to
  your own web app on the Pi.
- **Quick setup** – hotspot, DHCP server settings and portal in one form.

PiNet is a separate app that happens to live in the ZepDriver repository. Its code is in
`pinet/` (the Android app) and `pinet-core/` (SSH and the NetworkManager logic, plain Kotlin).

## What you need

**Phone**

- Android 8 or later to run the app. **Ethernet tethering exists from Android 11**; on older
  phones use one of the alternatives under [Other ways to link up](#other-ways-to-link-up).
- A USB port that can act as host (USB OTG). Practically every phone with USB-C can.
- No root, and no USB permission prompt to accept: the phone's own network driver runs the
  adapter, the app never opens the USB device.

**Pi**

- Raspberry Pi OS Bookworm or later (anything where NetworkManager manages the network).
- SSH enabled with password sign-in, and a user that may use `sudo`. Raspberry Pi Imager's
  OS customisation can enable SSH and set the user name and password when writing the card.
  On a running Pi: `sudo raspi-config` › *Interface Options* › *SSH*.
- Recent Raspberry Pi OS has no default `pi` user; use the name you chose.

## Wiring

### A. USB Ethernet adapter (any Pi with an Ethernet port)

Phone ⇄ USB Ethernet adapter ⇄ Ethernet cable ⇄ Pi's Ethernet port. Nothing to prepare on
the Pi: its Ethernet port is a DHCP client out of the box. The Pi needs its own power supply.

Adapters with ASIX (AX88179, AX88772) or Realtek (RTL8152/8153) chips work on most phones.
This is the most dependable option, because the phone sees a plain Ethernet adapter named
`eth0`.

### B. USB gadget mode (Pi Zero, Zero 2 W, 4, 5, 500, Compute Modules)

One USB cable from the phone to the Pi's gadget-capable port: the USB-C power port on a
Pi 4 / 5 / 500, the micro-USB port marked **USB** (not PWR) on a Zero. The Pi then looks
like a USB Ethernet adapter to the phone. The phone also powers the Pi through this cable,
which is fine for a Zero and marginal for a Pi 4 or 5 (they can draw more than a phone
supplies; expect undervoltage warnings or brown-outs under load).

Two ways to switch gadget mode on:

**Raspberry Pi OS Trixie: the `rpi-usb-gadget` package** (in images from late 2025; also
selectable in Raspberry Pi Imager 2 as *USB Gadget mode*):

```sh
sudo apt update && sudo apt install rpi-usb-gadget
sudo rpi-usb-gadget on
sudo reboot
```

It loads the kernel's `g_ether` driver and creates two NetworkManager profiles on `usb0`:
*USB Gadget (client)*, where the Pi takes an address from the host, and *USB Gadget
(shared)*, where the Pi itself hands out addresses (it is `10.12.194.1`). A watcher service
picks one. Both work with PiNet: with the client profile the phone's Ethernet tethering
serves the Pi; with the shared profile the phone becomes a client of the Pi and PiNet skips
the tethering step ("Not needed: the Pi gave this phone the address …"). Its documentation
describes the watcher as looking for a Windows/macOS/Linux connection-sharing gateway; how
it reacts to Android's tethering has not been tested here. If the link does not come up
with tethering on, turn Ethernet tethering off and wait a few seconds for the shared
profile to give the phone an address.

**By hand (Bookworm):**

1. In `/boot/firmware/config.txt`, under `[all]`, add
   `dtoverlay=dwc2` (on a Pi 4, 5 or Compute Module: `dtoverlay=dwc2,dr_mode=peripheral`).
2. In `/boot/firmware/cmdline.txt`, which is a single line, add
   `modules-load=dwc2,g_ether` after `rootwait`.
3. Tell NetworkManager to run the new `usb0` interface as a DHCP client. NetworkManager
   ignores USB gadget interfaces by default (its `85-nm-unmanaged.rules` udev rule), so
   override that as well:

   ```sh
   sudo cp /usr/lib/udev/rules.d/85-nm-unmanaged.rules /etc/udev/rules.d/
   sudo sed -i 's/^\(.*gadget.*NM_UNMANAGED.*\)$/# \1/' /etc/udev/rules.d/85-nm-unmanaged.rules
   sudo nmcli connection add type ethernet ifname usb0 con-name usb-gadget ipv4.method auto
   sudo reboot
   ```

   Step 3 was written from NetworkManager's documentation and not tested on hardware; check
   with `nmcli device` that `usb0` is no longer "unmanaged".

**Give the gadget a fixed MAC address (needed before Android 15).** `g_ether` invents random
MAC addresses, which are marked "locally administered". The phone's Linux kernel names such a
point-to-point USB link `usb0` instead of `eth0`, and before Android 15 Android's Ethernet
service only looks at interfaces named `eth…`, so the tethering switch stays greyed out.
(From Android 15 `usb…` names count too, unless the phone maker changed it.) Fix it on the Pi
by setting the address the *phone* side gets to one whose first byte has its two lowest bits
clear:

```sh
echo 'options g_ether host_addr=00:22:82:ff:ff:20 dev_addr=00:22:82:ff:ff:22' | sudo tee /etc/modprobe.d/g_ether.conf
sudo reboot
```

**ECM, NCM and RNDIS.** `g_ether` offers two USB configurations: RNDIS (for Windows) and
CDC-ECM. Android phones ship the Linux CDC-ECM and NCM host drivers but usually not the RNDIS
one, and then choose the ECM configuration by themselves, which is what you want. If you
build your own gadget with configfs, use ECM or NCM, not RNDIS only.

### Other ways to link up

- **Phone as the USB device.** Plug the phone into one of the Pi's ordinary USB host ports
  and turn on the phone's *USB tethering*. The Pi sees a USB network adapter and takes an
  address from the phone. Works on any Android version; PiNet finds the Pi the same way.
- **Wi-Fi or any other network.** If the phone can already reach the Pi, type the Pi's
  address under *Sign in over SSH* and skip the cable steps.

## No-tap connecting on Android 16

On Android 16 no app may switch tethering on, and Ethernet tethering ends whenever the cable
is unplugged. The one route that comes back by itself on every connection is the phone's own
**USB tethering**, with the phone as the USB *device* and the Pi as the *host*:

1. On the phone, turn on Developer options (Settings › About phone › tap *Build number* seven
   times), then set Settings › System › Developer options › **Default USB configuration** to
   **USB tethering**.
2. Plug the phone into a USB data port of the Pi (a USB-A port on a Pi 3, 4 or 5; the data port
   through an OTG adapter on a Pi Zero). The Pi needs no gadget setup for this, and it charges
   the phone.
3. Unlock the phone. Android brings USB tethering up on every connection while the phone is
   unlocked (UsbDeviceManager reapplies the default "screen unlocked" USB functions on each
   connect, and Tethering.java serves the port as soon as it is in tethering mode). The Pi's
   NetworkManager takes an address on its new `usb0` interface by DHCP, and PiNet finds it.

Limits: it only applies while the phone is unlocked, and while the setting is on the phone
offers tethering to every computer it is plugged into, not only the Pi. The Pi needs the
`rndis_host` and `cdc_ncm` drivers, which Raspberry Pi OS includes. This route does not fit a
Pi in USB gadget mode or a USB-Ethernet adapter on the phone: there the phone is the USB host,
and only Ethernet tethering applies.

## Connecting

Open PiNet (or accept Android's offer to open it when the cable goes in). The first screen
is a checklist:

1. **USB link** – the adapter or the Pi is seen.
2. **Ethernet tethering** – switched on. How depends on the Android version:
   - **Android 11 to 15:** PiNet asks once for the *Modify system settings* special access.
     With it, PiNet switches Ethernet tethering on by itself each time. This uses an
     Android interface that is not part of the public SDK; if a phone refuses (some carriers
     require a tethering plan check that only system apps may run, and manufacturers change
     things), PiNet falls back to the next method.
   - **Android 16 and later:** Android no longer lets ordinary apps switch tethering on.
     PiNet opens the tethering settings; turn on **Ethernet tethering** (Settings › Network
     & internet › Hotspot & tethering), come back, and PiNet carries on by itself.
   - The switch only works while the adapter is plugged in, and Android switches Ethernet
     tethering off by itself whenever the adapter goes away (Tethering.java,
     `EthernetCallback.onUnavailable`), so it has to be switched on again after every replug.
     See *No-tap connecting on Android 16* below for a way round that.
3. **Find the Pi** – PiNet looks for an SSH server on the link for up to half a minute (the
   Pi needs a moment to take its address). If several machines answer, pick one.
4. **Sign in** – user name and password. *Remember password* is off by default; when on,
   the password is stored encrypted with a key held in the Android Keystore.
   - **Saved credentials** – when a Pi is found, PiNet first tries a library of logins
     automatically, so a Pi with a known login connects with no typing. The library ships
     with the well-known factory defaults of common images (Raspberry Pi OS, DietPi, …),
     each of which can be turned off, and you can add your own from the sign-in screen
     (*Add to saved credentials*) or from *Saved credentials*. Added passwords are
     encrypted the same way as a remembered password. Turn the whole sweep off, or manage
     the entries, under *Saved credentials* on the connect screen.

The first time PiNet meets an address it remembers the SSH host key shown. If a later
connection to the same address shows a different key, PiNet shows both fingerprints and
asks. On the cable that usually just means a different Pi: the phone hands the same
addresses out again.

## What PiNet changes on the Pi

PiNet installs no program of its own for everyday use. It runs `nmcli` and friends over SSH
and leaves these behind, all of which are safe to delete by hand:

| What | Where | Undo |
|---|---|---|
| Wi-Fi networks you join | Ordinary NetworkManager profiles | "Forget" in the app, or `nmcli connection delete <name>` |
| Access point | NetworkManager profile `pinet-ap-<device>` | "Forget" in the app, or `nmcli connection delete pinet-ap-wlan0` |
| Address settings | The `ipv4.*` properties of the profile you edited | Set it back to "DHCP client" |
| DHCP server defaults | `/etc/NetworkManager/dnsmasq-shared.d/pinet-dhcp.conf` | "Remove" in the app, or delete the file and restart the shared connection |
| DHCP server, one device | `/etc/NetworkManager/dnsmasq-shared.d/pinet-dhcp-<device>.conf` (on NetworkManager 1.52+ also the profile's `ipv4.shared-dhcp-range`) | As above |
| Captive portal | `/etc/pinet/portal/` (one `<device>.conf` each, and `pinet-portal.nft`), `/usr/local/lib/pinet/portal-redirect.py`, the service `pinet-portal.service`, and the nftables table `ip pinet_portal` | "Remove" in the app removes all of it when the last portal goes |

The captive portal is the one place a small program runs on the Pi: a Python script
(standard library only) that answers plain-HTTP requests from joining devices with a
redirect to your app, and, with "answer all DNS names" on, answers their DNS queries too.
It listens on ports from 47080 (HTTP) and 47053 (DNS); nftables steers port 80 and 53
traffic arriving on that network to it. HTTPS is refused at once so phones show the
sign-in page quickly. The portal needs `nft` and `python3`, both part of Raspberry Pi OS.

Things to know:

- On NetworkManager 1.42 (Bookworm) a custom DHCP range is preferred for new devices, but
  NetworkManager's own range (.10 to .254) stays as overflow and cannot be switched off.
  On 1.52 (Trixie) your range is the only one.
- Saving DHCP or address settings restarts that connection, so devices on the access
  point drop off for a moment and rejoin.
- Starting an access point on the Pi's only Wi-Fi radio takes that radio off the network
  it had joined.

## Limitations

- IPv4 only for addressing, DHCP and the portal.
- Password sign-in only; no SSH keys.
- Changing the connection PiNet itself is using (marked "This app's link") can cut the app
  off. PiNet asks before doing it, but cannot undo it from outside.
- A VPN on the phone can swallow the traffic to the Pi. Pause it, or exclude local networks.
- The session lives as long as the app's screen does; closing the app closes it. Nothing
  runs in the background.
- The automatic tethering switch on Android 11 to 15 depends on non-SDK interfaces and has
  not been tried on every manufacturer's build; the settings route always remains.
- Powering a Pi 4 or 5 from a phone is unreliable. Use a powered arrangement or wiring A.

## Building

```sh
./gradlew :pinet:assembleDebug        # APK in pinet/build/outputs/apk/debug/
./gradlew :pinet:testDebugUnitTest :pinet-core:test
```

Debug builds have a **Demo mode** button on the first screen: an imaginary Pi for trying
the screens without hardware.
