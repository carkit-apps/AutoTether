# AutoTether

**Your phone's internet in the car, while wireless Android Auto runs.** For cars without internet of their own.

> **Experimental, and not tested in your car.** It may not work with your car or your phone.
> You use it at your own risk: read [No warranty, no liability](#no-warranty-no-liability) first.

| On the phone | In the car |
|---|---|
| ![The phone app, sharing](docs/screenshots/phone-sharing-light.png) | ![The car app](docs/screenshots/car-light.png) |

## Why

With wireless Android Auto, the phone joins the car's own Wi-Fi. It cannot offer its hotspot to the car at the same time,
so the car's own apps (browser, music, video, maps) have no internet. AutoTether sends the car's internet through the phone
over the Wi-Fi link that is already there.

It is two small apps that you pair once:

| | Runs on | File |
|---|---|---|
| **The phone app** | your phone, Android 13 or later | `autotether-phone-….apk` |
| **The car app** | the car's screen, Android 9 or later | `autotether-car-….apk` |

## Set it up

1. **Install both apps** from the [release page](https://github.com/carkit-apps/AutoTether/releases/latest). The car app can
   also be installed with [Carstick](https://github.com/carkit-apps/Carstick). On the phone, open the downloaded file and
   allow your browser to install apps.
2. **On the phone**, open AutoTether:
   - Step 1: choose your car in the list of Bluetooth devices, then tap *Pair with the car app…*. It shows 6 digits.
   - Step 2: allow the permissions it asks for.
   - Step 3: tick *Wireless Android Auto*.
3. **In the car**, open AutoTether and switch it on:
   - Step 1: type the 6 digits, with the phone and the car on the same Wi-Fi (your home Wi-Fi is fine).
   - Step 2: choose *VPN*, tap *Allow VPN…* and accept Android's question.
   - Step 3: leave *Wireless Android Auto* ticked.

From then on it should start by itself when Android Auto connects.

**Android Auto with a cable:** tick *Wired Android Auto* too. The phone then switches its normal hotspot on while it is
plugged in, and the car joins it like any Wi-Fi. This only works if your car can use Wi-Fi while Android Auto runs on the
cable. The phone app explains the permission it needs for the hotspot switch.

## Good to know

- **It uses your phone's mobile data.** Your phone plan may have a limit, or rules about sharing its internet.
- Web pages, music, video and downloads go through. UDP does not: some calls and online games will not work.
- The car needs to make the Wi-Fi network for Android Auto itself, as most cars do. If your car joins the phone's hotspot
  instead, you do not need AutoTether.
- The car app can also set the car's *system proxy* instead of a VPN. That needs one ADB command, which the app shows (Carstick
  gives this permission by itself). Only some apps follow it.
- The car app is signed with Android's public test key, which some head units expect. Anyone can sign with that key, so take
  the APK from here, or build it yourself.

**What leaves the car and the phone:** only the internet traffic of the car's own apps, through your phone. There is no
account, no server of ours and no statistics. Nobody else on the car's Wi-Fi can use the phone's connection without the key
that both apps agreed on when they were paired.

**Remove it:** switch it off in the car, then uninstall both apps.

## No warranty, no liability

> AutoTether is a free hobby project for research and testing. The makers of your car and your phone have not made it, checked it or approved it.
>
> It was **not tested in your car**. Cars and their software differ, also between versions and regions: yours may react differently.
>
> It can fail at any moment, use up your mobile data or cost money. Do not set it up while driving, never rely on it for safety, and follow the law where you drive.
>
> **You use it entirely at your own risk.** It is provided "as is", with all its faults and without any warranty. You stay responsible for the car, for your driving and for the safety of everyone in and around the car.
>
> To the fullest extent the law allows, the authors are not liable for any injury, death, damage, loss, cost or fine, direct or indirect, whatever the cause, including negligence, even if they were told it could happen. If others make a claim because of how you used AutoTether, you answer for it, not the authors.

## Build

Windows, PowerShell, a JDK 17 or later and the Android SDK (platforms 36 and 34).

```powershell
.\build.ps1        # the phone app (needs a signing key of your own in keystore\)
.\car\build.ps1    # the car app (car\local.example.json shows the folders it needs)
```

Both run their desk tests first.

## Licence

[GPL-3.0](LICENSE). Android Auto is a trademark of Google LLC. AutoTether is not made by, endorsed by or connected with
Google or any car maker.
