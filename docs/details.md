# AutoTether in detail

How to set it up, in short: the [README](../README.md#set-it-up).

## How it works

With wireless Android Auto, the phone joins the car's own Wi-Fi. It cannot offer its hotspot to the car at the same time,
so the car's own apps (browser, music, video, maps) have no internet. AutoTether sends the car's internet through the phone
over the Wi-Fi link that is already there.

With Android Auto on the cable there is no Wi-Fi link yet. The two apps then agree on one over Bluetooth, which is always
connected next to Android Auto, and set it up by themselves.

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

## More than one phone, more than one car

The car can be paired with several phones, up to eight. Each has a key of its own. With Android Auto on the cable, the car takes the
internet of the phone on the cable. With wireless Android Auto, it takes the one that comes to the car's Wi-Fi. In the car, the first step lists the phones, and
*Forget* removes one without touching the others.

A phone can be paired with several cars too: *Add another car…* in the phone app's first step. It uses the car whose Bluetooth
connects. Each car keeps its own pairing, its Wi-Fi and the way it runs Android Auto. Tap a car in the list to see or change
them; *Forget* removes one without touching the others.

## Limits and privacy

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

## Build

Windows, PowerShell, a JDK 17 or later and the Android SDK (platforms 36 and 34).

```powershell
.\build.ps1        # the phone app (needs a signing key of your own: autotether.p12 and password.txt in keystore\, or -KeyDir)
.\car\build.ps1    # the car app (car\local.example.json shows the folders it needs)
```

Both run their desk tests first.
