# FindIt

A free sat-nav for Android that plans for the real size and weight of your vehicle and works without internet.
Great Britain only, for phones, tablets and Android head units (Android 8 or later).

- Routes that respect height, width, weight and length limits, for a car, a van, a 4x4 or a trailer
- Routes for a bicycle, quiet or direct, and for walking, using cycle paths and footpaths
- The four nearest fuel stations, car parks, cafés, shops and more, with opening times
- Clean air zones, tolls and charges for your vehicle
- Spoken directions in a choice of nine British voices, which work without internet
- Green lanes in England and Wales, with the closures and restrictions that are known, and your own trails and tours (GPX). Off until you switch them on in Settings, Green lanes
- Primarily designed to work off-line.  Internet access adds: live road closures, and fuel prices if you enter your own free API keys
- No account, no advertising, no tracking

## Where it began

The original FindIt ran on a Psion 3c in the 1990s. It told drivers what lay ahead on their journey: road junctions, petrol stations,
places to eat, banks and more. This FindIt takes its name and its idea from that one, with thanks to Tony Denson and Peter Kitson who were the founders of the original project.  I worked on it as a Developer.  

I wrote a version myself which ran on a Psion Series 5.  Unfortunately I accidentally dropped my Series 5 in a canal - and lost the only copy! Doh!  I've missed it ever since - and decided to write a new, more modern implementation for Android.


| | | | |
|---|---|---|---|
| ![Driving, with the route drawn on a tilted map](screenshots/driving.png) | ![A roundabout in 90 yards: take the second exit](screenshots/roundabout.png) | ![The four nearest coffee stops under the map, those open now in green](screenshots/nearest-coffee.png) | ![Search results over large keys](screenshots/search.png) |
| Driving | A roundabout ahead | The nearest coffee: green is open now | Search |

| | |
|---|---|
| ![The four nearest fuel stations beside the map, at night](screenshots/nearest-fuel-night.png) | ![The four nearest car parks beside the map](screenshots/nearest-parking.png) |
| The nearest fuel, at night | The nearest parking |
| ![Favourites and previous destinations, with a large Search button](screenshots/new-route.png) | ![FindIt offers to download its maps](screenshots/get-maps.png) |
| New route | The first start |

The pictures are from a test device with made-up positions and prices.

## Green lanes

![The four nearest green lanes beside the map](screenshots/green-lanes.png)

FindIt knows green lanes in England and Wales, put together from council rights-of-way records and OpenStreetMap.
They are off at first: switch them on in **Settings, Green lanes**. The map then shows the lanes, and a new button lists the nearest four.

- **Finding one:** the nearest in any direction, only those ahead, or those along your route. "?" means that no council record confirms the whole lane, and a warning triangle a caution such as a ford or a farm
- **About each lane:** its length, height and width limits beside your vehicle's own, seasonal dates, and the closures and traffic orders that are known. Lanes known to be closed, or too small for your vehicle, are left out
- **Driving it:** FindIt takes you by road to the start of the lane and then along it, from either end. On the lane an arrow follows the line on the map, and the voice stays quiet except where you meet a proper road
- **More than one:** add another lane before or after the first, or skip one on the way
- **Your own trails:** record one with the red button, or import GPX and MaPi files
- **Tours:** put lanes in order, or let FindIt suggest one, and start from the first or the nearest
- **Sharing:** send lanes and tours straight to another device with FindIt over Wi-Fi, with no signal needed, or export them as MaPi files. Trails can be exported as GPX too

## Install

1. On the Android device, open the [latest release](https://github.com/SimonRafferty/FindIt/releases/latest) and download the `.apk` file.
2. Open the file. Android asks once whether your browser may install apps: allow it, then press **Install**.
   Android may warn that it doesn't know the developer, because FindIt doesn't come from the Play Store. It may take several minutes.
3. Start FindIt and allow it to use your location.
4. Press **Download**, tick what you want (all of it, for a new device) and press **Import**. Stay on Wi-Fi: everything together is about 2.3 GB, and needs more free space than that while it unpacks.
   If the connection breaks, or you close FindIt, it carries on where it was. **Stop** gives up and deletes what isn't finished.

If you have another device with FindIt on it, it can send you the maps directly over Wi-Fi instead: **Settings, Import and share**.

**Updates:** open **Settings, Import and share** with an internet connection. If there is a newer FindIt, a button **Update available** appears beside **Send**: press it, and confirm when Android asks.
FindIt looks for a new version only when you open that page. Versions before 0.27.11 don't have the button: install the newer one by hand, as above.
A new version installs over the old one and keeps your maps and settings.

## First steps

- **Vehicle:** it starts as an ordinary car. For anything bigger, open the vehicle page and enter its sizes and weight.
- **Bicycle or walking:** add it as another vehicle, and choose it when you set off. Quiet routes prefer cycle paths and small roads, direct routes the shorter way. On foot it is always the shortest way. Road closures and limits aren't checked for these, so switch back before you drive.
- **Voice:** Settings, Guidance has the nine voices. Press **Hear it** to compare them.
- **Go somewhere:** press **New**, then **Search**, and type a place, a postcode or a name such as "Tesco Taunton".
- **Settings, Online:** closures and fuel prices. National Highways and the government's Fuel Finder each want a free key of your own.
- **Settings, Import and share:** newer maps, your own GPX files, and sending maps, lanes and favourites from one device to another.

## The data

The maps come from [SNData](https://github.com/SimonRafferty/SNData), whose own page lists the sources and their licences:
mainly © OpenStreetMap contributors, and public sector information under the Open Government Licence v3.0.

## Build it yourself

JDK 21 and the Android SDK (platform 36) are needed. Put `sdk.dir=<path of the SDK>` in a file called `local.properties`, then:

```sh
./gradlew :app:assembleDebug      # app/build/outputs/apk/debug/app-debug.apk
```

`core`, `guidance`, `nearby` and `zones` are plain Kotlin; `online` and `trails` are Android libraries; `app` is the app itself.
An APK that you build has another signature than the released one: uninstall one before you install the other.


## Licence

GPL-3.0-or-later, see [LICENSE](LICENSE). Parts by others: [NOTICES.md](NOTICES.md). There is no warranty.

## Thanks

To Ed Poore for the MaPi file format, which FindIt reads and writes for sharing lanes and tours.
