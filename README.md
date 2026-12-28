# AutoTether

**Your phone's internet in the car, while Android Auto runs, wireless or with the cable.** For cars without internet of their own.

> **Experimental, and not tested in your car.** It may not work with your car or your phone.
> You use it at your own risk: read [No warranty, no liability](#no-warranty-no-liability) first.

| On the phone | In the car |
|---|---|
| ![The phone app, sharing](docs/screenshots/phone-sharing-light.png) | ![The car app](docs/screenshots/car-light.png) |

## Why

With wireless Android Auto, the phone joins the car's own Wi-Fi. It cannot offer its hotspot to the car at the same time,
so the car's own apps (browser, music, video, maps) have no internet. AutoTether sends the car's internet through the phone
over the Wi-Fi link that is already there.

With Android Auto on the cable there is no Wi-Fi link yet. The two apps then agree on one over Bluetooth, which is always
connected next to Android Auto, and set it up by themselves.

It is two small apps that you pair once:

| | Runs on | File |
|---|---|---|
| **The phone app** | your phone, Android 13 or later ([iPhone: see below](#iphone)) | `autotether-phone-….apk` |
| **The car app** | the car's screen, Android 9 or later | `autotether-car-….apk` |

## Set it up

1. **Install both apps** from the [release page](https://github.com/carkit-apps/AutoTether/releases/latest). The car app can
   also be installed with [Carstick](https://github.com/carkit-apps/Carstick). On the phone, open the downloaded file and
   allow your browser to install apps.
2. **On the phone**, open AutoTether:
   - Step 1: choose your car in the list of Bluetooth devices, then tap *Pair with the car app…*. It shows 6 digits.
   - Step 2: allow the permissions it asks for.
   - Step 3: leave *Wireless Android Auto* and *Wired Android Auto* ticked, or only the one you use.
3. **In the car**, open AutoTether and switch it on:
   - Step 1: type the 6 digits. The phone and the car need Bluetooth to each other, or the same Wi-Fi (your home Wi-Fi is fine).
   - Step 2: choose *VPN*, tap *Allow VPN…* and accept Android's question.
   - Step 3: the same two boxes.

From then on it should start by itself when Android Auto connects.

## Android Auto with the cable: whose hotspot?

Under *Wired Android Auto* you choose, on the phone or in the car (the other one follows):

| Choice | What happens | What you do |
|---|---|---|
| **Automatic** (recommended) | The two apps try the ways below, best one first, and change over by themselves if one fails | Nothing |
| **A hotspot just for the car** | The phone opens one with a new name and password each time and tells the car | Nothing |
| **My phone's hotspot** | Your normal hotspot, which your other devices can use too. The car gets its name and password from the phone | Type its name and password in the phone app once. Android lets no ordinary app switch this hotspot on, so switch it on yourself, or allow the optional *hotspot switch*, which taps it for you |
| **The car's hotspot** | The car opens one and the phone joins it. The phone stays cooler | In the car, allow AutoTether location *all the time* (Android asks this for hotspots). On the phone, tap *Connect* when Android asks: each time, unless the car's hotspot keeps one name and has a password |

Both screens say what the phone does, what the car does, and whose turn it is when something is in the way, for example
when Data Saver blocks the phone's hotspot.

The car must be able to use Wi-Fi while Android Auto runs on the cable. This way is new and may not work with every car or phone.

## iPhone

There is an iPhone version of the phone app, [AutoTether for iOS](https://github.com/mintgadget/autotether-ios-), for wireless CarPlay. It is made to work
with the same car app: install that one from here as in step 1, and follow the iPhone project's own README for the rest.

- It is **a separate community project**, not made or tested by us. Questions about it belong there.
- **It doesn't install with a tap.** It is not in the App Store and the download there is not signed: you sign it yourself, for
  example with Xcode on a Mac.
- The car needs to run wireless CarPlay over its own Wi-Fi.

## Good to know

- **It uses your phone's mobile data.** Your phone plan may have a limit, or rules about sharing its internet.
- Web pages, music, video and downloads go through. UDP does not: some calls and online games will not work.
- For wireless Android Auto, the car needs to make the Wi-Fi network itself, as most cars do. If your car joins the phone's hotspot
  instead, you do not need AutoTether.
- The car app can also set the car's *system proxy* instead of a VPN. That needs one ADB command, which the app shows (Carstick
  gives this permission by itself). Only some apps follow it.
- The car app is signed with Android's public test key, which some head units expect. Anyone can sign with that key, so take
  the APK from here, or build it yourself.

**What leaves the car and the phone:** only the internet traffic of the car's own apps, through your phone. There is no
account, no server of ours and no statistics. A hotspot's password goes from one app to the other only over Bluetooth, encrypted
with the key both apps agreed on when they were paired. Nobody else on the car's Wi-Fi can use the phone's connection without that key.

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
.\build.ps1        # the phone app (needs a signing key of your own: autotether.p12 and password.txt in keystore\, or -KeyDir)
.\car\build.ps1    # the car app (car\local.example.json shows the folders it needs)
```

Both run their desk tests first.

## Licence

[GPL-3.0](LICENSE). Android Auto is a trademark of Google LLC. AutoTether is not made by, endorsed by or connected with
Google or any car maker.
