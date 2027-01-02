<p align="center">
  <img src="docs/icon.png" width="104" height="104" alt="AutoTether icon">
</p>

<h1 align="center">AutoTether</h1>

<p align="center">
  <strong>Your phone's internet on the car's screen, while Android Auto runs.</strong><br>
  Wireless or with the cable. For cars without internet of their own.
</p>

<p align="center"><a href="#set-it-up"><strong>Get started</strong></a></p>

<p align="center">Apps for the EX5: <a href="https://github.com/carkit-apps/Carstick">Carstick</a> · <a href="https://github.com/carkit-apps/Carkit">Carkit</a> · <a href="https://github.com/carkit-apps/AutoCam">AutoCam</a> · <strong>AutoTether</strong></p>

<p align="center">
  <img src="docs/screenshots/car-light.png" width="80%" alt="AutoTether in the car: waiting for the phone, and the three steps to set it up">
</p>

> **Experimental, and not tested in your car.** It may not work in yours, and you use it at your own risk: read [No warranty, no liability](#no-warranty-no-liability) first.

## Set it up

AutoTether is two small apps: one in the car and one on your phone (Android 13 or later; [iPhone: see below](#iphone)). You pair them once.

> **Before you start:** your car has to accept apps from a computer. That setting is called *wireless ADB*, and you open it in the car yourself. How to do that is not part of this project: owners' groups for the EX5 are the place to ask.

1. **The car app:** on a Windows computer, download [Carstick.exe](https://github.com/carkit-apps/Carstick/releases/latest) and start it. Put the car on the same Wi-Fi, click **Connect to the car** (tap *Allow* if the car asks), then **Install** next to AutoTether.
2. **The phone app:** open the [release page](https://github.com/carkit-apps/AutoTether/releases/latest) on your phone, download `autotether-phone-….apk`, open it, and allow your browser to install apps.
3. **On the phone**, open AutoTether. Choose your car in the list, tap *Pair with the car app…*, and allow what it asks for. It shows 6 digits.
4. **In the car**, open AutoTether, switch it on and type the 6 digits. Then choose *VPN*, tap *Allow VPN…* and accept Android's question.

From then on it starts by itself when Android Auto connects.

**Two phones in the family?** Repeat steps 2 to 4 with each one. They all stay paired, and the car uses the phone that Android Auto runs on.

**Two cars?** In the phone app, step 1, tap *Add another car…* and pair it the same way. Both stay paired, and your phone uses the car it is connected to.

| On the phone | In the car |
|---|---|
| ![The phone app, sharing](docs/screenshots/phone-sharing-light.png) | ![Pairing: the car asks for the 6 digits](docs/screenshots/car-pairing-light.png) |

## Good to know

- **It uses your phone's mobile data.** Your phone plan may have a limit, or rules about sharing its internet.
- Web pages, music, video and downloads go through. Some calls and online games will not work.
- With Android Auto **on the cable**, nothing else to set: leave *Automatic* on. This way is new and may not work with every car or phone. [The other choices](docs/details.md#android-auto-with-the-cable-whose-hotspot)
- If your car joins your phone's hotspot by itself, you don't need AutoTether.

**What leaves the car and the phone:** only the internet traffic of the car's own apps, through your phone. There is no account, no server of ours and no statistics.

## iPhone

There is an iPhone version of the phone app, [AutoTether for iOS](https://github.com/mintgadget/autotether-ios-), for wireless CarPlay. It is made to work
with the same car app: install that one from here with Carstick as in step 1, and follow the iPhone project's own README for the rest.

- It is **a separate community project**, not made or tested by us. Questions about it belong there.
- **It doesn't install with a tap.** It is not in the App Store and the download there is not signed: you sign it yourself, for
  example with Xcode on a Mac.
- The car needs to run wireless CarPlay over its own Wi-Fi.

## More for your EX5

Free apps that go well together. Take one, or all of them.

| | | |
|---|---|---|
| <a href="https://github.com/carkit-apps/Carstick"><img src="https://raw.githubusercontent.com/carkit-apps/Carstick/main/branding/png/logo-128.png" width="56" alt=""></a> | **[Carstick](https://github.com/carkit-apps/Carstick)** | The app store for your EX5, on a Windows computer. **Start here:** it installs all the others with one click. |
| <a href="https://github.com/carkit-apps/Carkit"><img src="https://raw.githubusercontent.com/carkit-apps/Carkit/main/docs/icon.png" width="56" alt=""></a> | **[Carkit](https://github.com/carkit-apps/Carkit)** | Everyday extras: charge limit, Android Auto that reconnects by itself, cooling, lights, loudspeaker, Home Assistant. |
| <a href="https://github.com/carkit-apps/AutoCam"><img src="https://raw.githubusercontent.com/carkit-apps/Carstick/main/apps/icons/public/autocam.png" width="56" alt=""></a> | **[AutoCam](https://github.com/carkit-apps/AutoCam)** | A dashcam with the four cameras your car already has. It records by itself when you drive. |

## Help

**They don't pair.** The phone and the car need Bluetooth to each other, or the same Wi-Fi. Your home Wi-Fi is fine.

**No internet with the cable.** Look at both screens: they say whose turn it is, for example when Data Saver blocks the phone's hotspot.

**No Windows computer?** Take `autotether-car-….apk` from the [release page](https://github.com/carkit-apps/AutoTether/releases/latest) and install it any way that works in your car.

**Update:** update both apps the same way. Your pairings stay.

**Remove:** switch it off in the car, then uninstall both apps.

**More:** [how it works, choices for the cable, privacy, building it yourself](docs/details.md).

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

## Licence

[GPL-3.0](LICENSE). Android Auto is a trademark of Google LLC. AutoTether is not made by, endorsed by or connected with
Google or any car maker.
