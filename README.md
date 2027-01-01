# zlpRTL

## Legal Notice

**Read this section before using, building, or redistributing this project. This notice is written in English, and the English text prevails over any translation.**

### License

Copyright (C) 2026 the zlpRTL authors.

zlpRTL is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version. The full license text is in [LICENSE](LICENSE).

SPDX-License-Identifier: `GPL-3.0-or-later`

Third-party components keep their own licenses, listed under [Third-party components](#third-party-components).

### Why version 3 of the GPL

The choice of licence follows from the libraries the app is built from; it is not a matter of preference.

1. The app links librtlsdr (rtl-sdr-blog), which is licensed under the GPL, version 2 or any later version. A program that includes it must be released under the GPL as a whole.
2. The 3D globe is drawn with WorldWind Kotlin, which is licensed under the Apache License 2.0. The Free Software Foundation considers the Apache License 2.0 incompatible with version 2 of the GPL, because of its patent termination and indemnification terms, and compatible with version 3.
3. Version 3 is therefore the only version of the GPL under which both libraries can be combined and distributed in one app. librtlsdr allows this through its "or any later version" wording.

Versions of this project published before the 3D globe was added were released under `GPL-2.0-or-later`. That grant is not withdrawn for those versions; from this version on, the project is `GPL-3.0-or-later`.

### No warranty and no liability

This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. To the maximum extent permitted by applicable law, the authors and contributors accept no liability for any claim, damage, loss, penalty, or legal consequence arising from the use, misuse, or inability to use this software, or from the use of any data it receives or displays. See sections 15, 16 and 17 of the [LICENSE](LICENSE).

### Lawful use only

This project must be used only within the legal framework of the country or region where it is used.

- The rules on receiving, decoding, recording, displaying, and sharing radio signals such as ADS-B (aircraft), AIS (ships), APRS (amateur radio), and aeronautical voice communications differ between countries and regions. In some places these activities are restricted, require a licence, or are prohibited.
- This software only receives. Transmitting on these frequencies requires a licence in most countries, and this project provides no means to transmit.
- Before using this software, you must find out which laws and regulations apply to you and comply with them. This includes radio and telecommunications law, aviation law, privacy and data protection law, and import or export rules for radio equipment.
- You alone are responsible for how you use this software. If such use is not lawful where you are, do not use it.
- The authors and contributors do not encourage or support any unlawful use and accept no responsibility for it.

### Airband voice and recordings

Air traffic control voice is communication between specific parties, not a broadcast. Whether you may listen to it depends on where you are: in some countries listening is permitted, in others it is an offence. Where listening is permitted, the law commonly still forbids disclosing what you heard to anyone else or making use of it; in Japan this is Article 59 of the Radio Act. Recordings made with this app contain such communications: keep them private, and do not publish, share or stream them unless the law that applies to you clearly allows it. The channel list shipped with the app is a convenience only; it may be out of date and is not an official source.

### Space station pictures and orbit data

The "空间站图片" (ISS pictures) mode receives slow-scan television pictures that the amateur radio station on the International Space Station transmits during ARISS events. These are amateur radio transmissions; the rules on receiving them still depend on where you are. Pictures are saved to `Pictures/zlpRTL`, and if automatic recording is on, the received audio is saved to `Recordings/zlpRTL`. The "空间站信息" (ISS information) screen downloads the station's orbital elements from [CelesTrak](https://celestrak.org) and computes positions and passes on the device with a simplified orbit model; the receiver location is not sent. Predicted pass times can be off by several seconds or more, especially when the elements are old or after the station has changed its orbit. Event dates, frequencies and modes are set by ARISS and can change; check their announcements.

### Online aircraft lookup

The optional "联网查询" (online lookup) switch in ADS-B mode is off by default. When it is on and the device is on Wi-Fi, the app asks the [adsbdb](https://www.adsbdb.com) API about each aircraft the antenna has heard, sending that aircraft's ICAO address and callsign, and shows the answer: aircraft type, operator, the route usually flown under that callsign, and a photo. The receiver location is not sent. The route comes from a table of scheduled routes, not from the aircraft, and can be wrong or out of date. The flight route data is the work of David Taylor, Edinburgh and Jim Mason, Glasgow, and may not be copied, published, or incorporated into other databases without their permission; the app only displays it and does not store it. Photos are provided by [airport-data.com](https://www.airport-data.com) and remain the property of their photographers. You are responsible for complying with the terms of these services. This project is not affiliated with them.

### Not for navigation or safety

The displayed data may be incomplete, delayed, or wrong. It must not be used for air or marine navigation, air traffic control, vessel traffic services, collision avoidance, or any other safety-related purpose.

### No affiliation

This project is an independent hobby and educational project. It is not affiliated with or endorsed by any aviation or maritime authority, air navigation service provider, airline, shipping company, amateur radio organisation, space agency, ARISS, or hardware manufacturer.

---

[English](#english) | [日本語](#日本語) | [中文](#中文)

---

## English

zlpRTL is an Android app that turns an RTL-SDR dongle plugged into a phone or tablet over USB OTG into a receiver for aircraft, ships, and amateur radio stations, and shows them on a live map. It needs no root and no separate driver app.

The dongle does one thing at a time; pick the receive mode in the list on the left:

| Mode | Frequency | Shows |
| --- | --- | --- |
| ADS-B | 1090 MHz | Aircraft |
| AIS | 161.975 and 162.025 MHz | Ships, base stations, aids to navigation |
| APRS | 144.640 MHz (Japan, China) by default; presets for other regions, or type any frequency | Amateur radio stations, 1200 baud AFSK or 9600 baud FSK |
| Airband | Any frequency you type, or one of 64 preset channels (Tokyo Haneda and Narita) | Air traffic control voice (AM), with recording |
| ISS pictures | 437.550 MHz or 145.800 MHz FM, or any frequency you type | Slow-scan television pictures from the International Space Station (Robot 36) |

A sixth entry, ISS information, is not a receive mode and needs no dongle: it shows where the station is and when it will next pass over you.

### Features

- Drives the RTL-SDR directly through USB Host (bundled libusb and librtlsdr, with RTL-SDR Blog V4 support)
- Native C++ ADS-B decoding: callsign, position, altitude, speed, heading, vertical rate, squawk, emergency state
- Native C++ AIS decoding on both channels: name, callsign, position, speed, course, heading, navigational status, ship type, size, destination
- Native C++ APRS decoding: plain, compressed and Mic-E positions, objects and items, status text, course, speed, altitude, digipeater path
- Airband voice: native C++ AM demodulation with a squelch that needs no adjustment, channel list, manual frequency entry, recording to WAV files in `Recordings/zlpRTL`
- ISS pictures: native C++ FM reception that follows the Doppler shift by itself, Robot 36 SSTV decoding shown line by line as it arrives, finished pictures saved as PNG to `Pictures/zlpRTL`, optional automatic audio recording while a signal is present, and decoding such a recording again later ("从录音解码")
- ISS information: current position and ground track on the map, passes over your location for the next three days with start time, highest elevation and directions, a countdown to the next pass, and Doppler-corrected receive frequencies
- Positions and trails on a map (MapLibre + OpenFreeMap)
- 3D globe in ADS-B mode (WorldWind Kotlin): each aircraft is drawn at its reported altitude with a line down to the ground, the altitude can be exaggerated ×1, ×5, ×10 or ×20 so that height differences are visible, and the globe can be turned, tilted and zoomed with two fingers
- Bundled offline aircraft database: registration, type, operator, year built, military flag
- Automatic or manual tuner gain
- Receiver location from the system location service, or set by long-pressing the map, used for distance and bearing
- Optional online lookup in ADS-B mode: on Wi-Fi, the type, operator, flight number, origin and destination, and a photo of each received aircraft are looked up from the adsbdb API
- Reception and decoding work fully offline; only the map tiles, the optional online lookup and the ISS orbit data (refreshed about twice a day) need a network connection. Without a network the 3D globe shows the Earth image bundled with the app instead of the street map

### Requirements

- An arm64-v8a device with USB Host (OTG) running Android 13 (API 33) or later
- An RTL2832U receiver (USB ID `0bda:2838` or `0bda:2832`), such as the RTL-SDR Blog V3 / V4
- An OTG adapter and an antenna for the band: 1090 MHz for ADS-B, marine VHF (162 MHz) for AIS, 2 m amateur band (144 MHz) for APRS. For ISS pictures use an antenna for the frequency in use: 70 cm band for 437.550 MHz (a dipole with arms of about 16 cm), 2 m band for 145.800 MHz (about 49 cm per arm). A 1090 MHz antenna does not work for AIS, APRS or ISS pictures.

### Build

1. Open the project in Android Studio (the NDK and CMake must be installed).
2. After Gradle sync finishes, run `app`, or build from the command line:

   ```bash
   ./gradlew assembleDebug
   ```

`local.properties` is not in the repository. Android Studio generates it automatically; for command-line builds, create it yourself and set `sdk.dir`.

WorldWind Kotlin is compiled with Kotlin 2.5, so the root `build.gradle.kts` puts the Kotlin Gradle plugin 2.5.0 on the build classpath, and the app module enables core library desugaring. Both are already set up; nothing needs to be installed by hand.

### Usage

1. Connect the RTL-SDR with an OTG adapter and allow USB access.
2. Pick ADS-B, AIS, APRS or "航空无线" (airband) in the list on the left. For APRS, tap the frequency button to choose the frequency of your region or type one in, and tap the speed button to switch between 1200 and 9600 bps. For airband, tap a channel in the list on the right or "输入频率" to type a frequency; "录音" starts recording at once and a second tap stops and saves it. For ISS pictures, open "空间站信息" first to find the next pass, then switch to "空间站图片", choose the frequency announced for the event and connect a few minutes before the pass starts; the picture appears line by line and is saved when it is complete. Turn on "有信号时自动录音" to keep the audio as well.
3. Tap "连接" (Connect) to start receiving. The UI is currently in Chinese only.
4. The antenna needs a clear view of the sky; a window sill or outdoors works best. AIS only works within sight of the water, and APRS stations transmit only every few minutes. The space station sends pictures only during announced events and is in view for at most about ten minutes per pass; passes that rise higher than 30° give the best pictures.
5. Tap the locate button or long-press the map to set the receiver location.
6. In ADS-B mode, tap "3D" to switch from the flat map to the globe and "2D" to switch back. "高度 ×5" changes how much the altitude is exaggerated; at ×1 aircraft are at their true height, which is barely visible at the scale of a map. Tap an aircraft to select it, and long-press the ground to set the receiver location.

### Project layout

| Path | Contents |
| --- | --- |
| `app/src/main/java/.../sdr/` | USB handling, receiver control, aircraft model and offline database |
| `app/src/main/java/.../iss/` | Orbit calculation and orbital element download for the ISS |
| `app/src/main/java/.../ui/aircraft/` | Map and list UI shared by ADS-B, AIS and APRS; `AircraftGlobe.kt` is the 3D globe |
| `app/src/main/java/.../ui/airband/`, `ui/sstv/`, `ui/iss/` | Airband, ISS pictures and ISS information screens |
| `app/src/main/cpp/` | ADS-B, AIS and APRS decoders, airband AM receiver, SSTV receiver and Robot 36 decoder, JNI bridge |
| `app/src/main/cpp/tests/` | Host test that feeds synthetic AIS, APRS, airband and SSTV signals to the decoders; `sstv_wav_tool.cpp` decodes a recording on a computer |
| `app/src/main/cpp/third_party/` | libusb and rtl-sdr-blog sources |
| `app/src/main/assets/` | Offline aircraft database |
| `tools/build_aircraft_db.py` | Script that builds the offline database from tar1090-db |

### Third-party components

| Component | License / terms |
| --- | --- |
| [libusb](https://github.com/libusb/libusb) | LGPL-2.1-or-later, see `app/src/main/cpp/third_party/libusb/COPYING` |
| [rtl-sdr-blog](https://github.com/rtlsdrblog/rtl-sdr-blog) (librtlsdr fork) | GPL-2.0-or-later, see `app/src/main/cpp/third_party/rtl-sdr-blog/COPYING` |
| [WorldWind Kotlin](https://github.com/WorldWindEarth/WorldWindKotlin) (3D globe), with the Earth imagery, star catalogue and EGM96 geoid data it bundles, and the libraries it brings in (Kotlin, kotlinx, Ktor and others) | Apache-2.0; see the upstream repository for the notices of its dependencies |
| [MapLibre Native Android](https://github.com/maplibre/maplibre-native) | See the upstream repository |
| Map style and tiles: [OpenFreeMap](https://openfreemap.org/) | Map data © OpenStreetMap contributors |
| Online aircraft lookup (optional): [adsbdb](https://www.adsbdb.com), photos from [airport-data.com](https://www.airport-data.com) | Route data may be displayed but not copied into other databases |
| ISS orbital elements: [CelesTrak](https://celestrak.org) | See the CelesTrak site for its terms of use |
| Aircraft database: [tar1090-db](https://github.com/wiedehopf/tar1090-db) (Mictronics data) | See the upstream repository |

The app statically links librtlsdr, which is why the project as a whole is released under the GPL, and it includes WorldWind Kotlin, which is why that is version 3 or later; see [Why version 3 of the GPL](#why-version-3-of-the-gpl).

---

## 日本語

> ライセンス、免責、適法な利用に関する事項は、冒頭の [Legal Notice](#legal-notice)(英語)をご確認ください。英語の記載が正文です。

zlpRTL は、USB OTG でスマートフォンやタブレットに接続した RTL-SDR ドングルで航空機、船舶、アマチュア無線局の信号を受信・デコードし、地図上にリアルタイム表示する Android アプリです。root 化も別途のドライバーアプリも不要です。

ドングルが同時に受信できるのは 1 つのモードだけです。画面左のリストで受信モードを選びます。

| モード | 周波数 | 表示対象 |
| --- | --- | --- |
| ADS-B | 1090 MHz | 航空機 |
| AIS | 161.975 / 162.025 MHz | 船舶、海岸局、航路標識 |
| APRS | 既定は 144.640 MHz(日本・中国)。他地域のプリセット、または任意の周波数を入力可 | アマチュア無線局(1200 bps AFSK / 9600 bps FSK) |
| エアバンド | 任意の周波数を入力、または 64 のプリセットチャンネル(羽田・成田)から選択 | 航空管制の音声(AM)、録音機能付き |
| ISS 画像 | 437.550 MHz または 145.800 MHz の FM、任意の周波数も入力可 | 国際宇宙ステーションから送信される SSTV 画像(Robot 36) |

6 番目の項目「ISS 情報」は受信モードではなく、ドングルなしで使えます。ステーションの現在位置と、次に上空を通過する時刻を表示します。

### 機能

- USB Host 経由で RTL-SDR を直接制御(libusb と librtlsdr を同梱、RTL-SDR Blog V4 に対応)
- ネイティブ C++ による ADS-B デコード:コールサイン、位置、高度、速度、針路、昇降率、スコーク、緊急状態
- ネイティブ C++ による AIS デコード(2 チャンネル同時):船名、コールサイン、位置、速力、針路、船首方位、航海状態、船種、大きさ、目的地
- ネイティブ C++ による APRS デコード:通常・圧縮・Mic-E 形式の位置、オブジェクトとアイテム、ステータス文、針路、速度、高度、デジピータ経路
- エアバンド音声:ネイティブ C++ による AM 復調、調整不要のスケルチ、チャンネルリスト、周波数の直接入力、`Recordings/zlpRTL` への WAV 録音
- ISS 画像:ドップラーシフトを自動で追従するネイティブ C++ の FM 受信、Robot 36 方式の SSTV デコード(受信しながら 1 行ずつ表示)、完成した画像を PNG として `Pictures/zlpRTL` に保存、信号がある間だけ音声を自動録音する機能(任意)、録音からの再デコード(「从录音解码」)
- ISS 情報:現在位置と地上軌跡の地図表示、今後 3 日間の受信地点上空の通過予報(開始時刻、最大仰角、方位)、次の通過までのカウントダウン、ドップラー補正後の受信周波数
- 位置と航跡を地図に表示(MapLibre + OpenFreeMap)
- ADS-B モードの 3D 地球儀表示(WorldWind Kotlin):各航空機を通報された高度の位置に表示し、地表まで線を引きます。高度差が分かるよう、高度を 1 倍・5 倍・10 倍・20 倍に強調できます。地球儀は 2 本指で回転、傾き、拡大縮小ができます。ネットワークがないときは、街路地図の代わりに同梱の地球画像を表示します
- オフライン航空機データベースを同梱:登録記号、機種、運航者、製造年、軍用機フラグ
- チューナーゲインの自動/手動設定
- 受信地点は端末の位置情報、または地図の長押しで設定でき、距離と方位の計算に使用
- ADS-B モードのオンライン照会(任意、既定はオフ):Wi-Fi 接続時に、受信した航空機の機種、運航者、便名、出発地と目的地、写真を [adsbdb](https://www.adsbdb.com) の API で照会して表示。送信されるのは受信した航空機の ICAO アドレスとコールサインのみで、受信地点の位置は送信されません。経路は便名から引いた通常の経路であり、誤っていることがあります
- 受信とデコードは完全オフラインで動作し、ネットワークが必要なのは地図タイル、任意のオンライン照会、ISS の軌道データ(1 日に 2 回ほど更新)のみ

### 必要なもの

- USB Host(OTG)対応、Android 13(API 33)以降の arm64-v8a 端末
- RTL2832U 受信機(USB ID `0bda:2838` または `0bda:2832`)。例:RTL-SDR Blog V3 / V4
- OTG アダプターと、受信する周波数帯に合ったアンテナ:ADS-B は 1090 MHz 用、AIS は国際 VHF(162 MHz)用、APRS は 144 MHz 帯用。ISS 画像は使用する周波数に合ったアンテナが必要です:437.550 MHz は 430 MHz 帯用(ダイポールなら片側約 16 cm)、145.800 MHz は 144 MHz 帯用(片側約 49 cm)。1090 MHz 用アンテナでは AIS、APRS、ISS 画像は受信できません。

### ビルド

1. Android Studio でプロジェクトを開きます(NDK と CMake のインストールが必要です)。
2. Gradle の同期完了後に `app` を実行するか、コマンドラインでビルドします。

   ```bash
   ./gradlew assembleDebug
   ```

`local.properties` はリポジトリに含まれていません。Android Studio が自動生成します。コマンドラインでビルドする場合は自分で作成し、`sdk.dir` を設定してください。

WorldWind Kotlin は Kotlin 2.5 でビルドされているため、ルートの `build.gradle.kts` で Kotlin Gradle プラグイン 2.5.0 をビルドのクラスパスに加え、app モジュールでコアライブラリのデシュガーを有効にしています。どちらも設定済みで、手作業は不要です。

### 使い方

1. OTG アダプターで RTL-SDR を接続し、USB アクセスを許可します。
2. 画面左のリストで ADS-B、AIS、APRS、「航空无线」(エアバンド)のいずれかを選びます。APRS では周波数ボタンをタップして地域の周波数を選ぶか直接入力し、速度ボタンで 1200 bps と 9600 bps を切り替えます。エアバンドでは右側のリストのチャンネルをタップするか、「输入频率」で周波数を入力します。「录音」をタップするとすぐに録音が始まり、もう一度タップすると停止して保存されます。受信した通信の内容を他人に漏らしたり利用したりすることは電波法第 59 条で禁じられています。ISS 画像を受信するときは、まず「空间站信息」(ISS 情報)で次の通過を確認し、「空间站图片」(ISS 画像)に切り替えて、イベントで告知された周波数を選び、通過開始の数分前に接続します。画像は 1 行ずつ表示され、完成すると保存されます。「有信号时自动录音」をオンにすると音声も保存されます。
3. 「连接」(接続)をタップして受信を開始します。UI は現在中国語のみです。
4. アンテナは空が見える場所に置いてください。窓際や屋外が最適です。AIS は海や港が見通せる場所でないと受信できず、APRS 局の送信は数分おきです。ISS が画像を送信するのは告知されたイベントの期間だけで、1 回の通過で見えるのは長くても 10 分ほどです。最大仰角が 30° を超える通過が最もきれいに受信できます。
5. 位置ボタンをタップするか地図を長押しして、受信地点を設定します。
6. ADS-B モードで「3D」をタップすると平面地図から地球儀に切り替わり、「2D」で戻ります。「高度 ×5」で高度の強調倍率を変えられます。1 倍は実際の高さで、地図の縮尺ではほとんど見分けられません。航空機をタップすると選択でき、地表を長押しすると受信地点を設定できます。

### プロジェクト構成

| パス | 内容 |
| --- | --- |
| `app/src/main/java/.../sdr/` | USB 処理、受信機制御、航空機モデル、オフラインデータベース |
| `app/src/main/java/.../iss/` | ISS の軌道計算と軌道要素の取得 |
| `app/src/main/java/.../ui/aircraft/` | ADS-B・AIS・APRS 共通の地図とリストの UI。`AircraftGlobe.kt` が 3D 地球儀 |
| `app/src/main/java/.../ui/airband/`、`ui/sstv/`、`ui/iss/` | エアバンド、ISS 画像、ISS 情報の画面 |
| `app/src/main/cpp/` | ADS-B・AIS・APRS デコーダー、エアバンド AM 受信部、SSTV 受信部と Robot 36 デコーダー、JNI ブリッジ |
| `app/src/main/cpp/tests/` | 合成した AIS・APRS・エアバンド・SSTV 信号でデコーダーを検証するホストテスト |
| `app/src/main/cpp/third_party/` | libusb と rtl-sdr-blog のソース |
| `app/src/main/assets/` | オフライン航空機データベース |
| `tools/build_aircraft_db.py` | tar1090-db からオフラインデータベースを生成するスクリプト |

サードパーティコンポーネントとそのライセンスは [Third-party components](#third-party-components) を参照してください。

ライセンスが GPL バージョン 3 以降である理由:同梱の librtlsdr は GPL(バージョン 2 以降)で、アプリ全体を GPL で公開する必要があります。3D 地球儀に使う WorldWind Kotlin は Apache License 2.0 で、これは GPL バージョン 2 とは両立せず、バージョン 3 とは両立します。そのため、両方を 1 つのアプリに含めて配布できるのは GPL バージョン 3 以降だけです。正文は冒頭の [Why version 3 of the GPL](#why-version-3-of-the-gpl) です。

---

## 中文

> 许可证、免责和合法使用方面的内容,请阅读开头的 [Legal Notice](#legal-notice)(英文)。以英文原文为准。

zlpRTL 是一个 Android 应用:把 RTL-SDR 接收器通过 USB OTG 插到手机或平板上,直接接收并解码飞机、船舶和业余电台的信号,在地图上实时显示。无需 root,也不需要另装驱动应用。

接收器同一时间只能工作在一种模式,在界面左侧的列表里选择:

| 模式 | 频率 | 显示内容 |
| --- | --- | --- |
| ADS-B | 1090 MHz | 飞机 |
| AIS | 161.975 和 162.025 MHz | 船舶、岸基台站、航标 |
| APRS | 默认 144.640 MHz(日本、中国),可选其他地区的预设频率,也可手动输入 | 业余电台(1200 bps AFSK 或 9600 bps FSK) |
| 航空无线 | 手动输入任意频率,或从 64 个预设频道(羽田、成田)中选择 | 空管语音(AM),可录音 |
| 空间站图片 | 437.550 MHz 或 145.800 MHz FM,也可手动输入 | 国际空间站发送的 SSTV 图片(Robot 36) |

第六项"空间站信息"不是接收模式,不需要接收器:显示空间站现在在哪里、下次什么时候飞过你的上空。

### 功能

- 通过 USB Host 直接驱动 RTL-SDR(内置 libusb 与 librtlsdr,支持 RTL-SDR Blog V4)
- 原生 C++ 解码 ADS-B 报文:呼号、位置、高度、速度、航向、升降率、应答机编码、紧急状态
- 原生 C++ 解码 AIS(两个信道同时接收):船名、呼号、位置、航速、航向、船首向、航行状态、船舶类型、尺寸、目的地
- 原生 C++ 解码 APRS:普通、压缩和 Mic-E 格式的位置,对象与物品,状态文本,航向、速度、高度,转发路径
- 航空无线语音:原生 C++ AM 解调,无需调节的静噪,频道列表,手动输入频率,录音保存为 `Recordings/zlpRTL` 下的 WAV 文件
- 空间站图片:原生 C++ FM 接收,自动跟踪多普勒频移,Robot 36 制式 SSTV 解码,边收边逐行显示,收完的图片以 PNG 保存到 `Pictures/zlpRTL`,可选在有信号时自动录音,之后可以用"从录音解码"把录音重新解成图片
- 空间站信息:在地图上显示当前位置和星下点轨迹,未来三天飞过接收点上空的预报(开始时间、最高仰角、方向),距下次过境的倒计时,多普勒修正后的接收频率
- 在地图上显示位置与航迹(MapLibre + OpenFreeMap)
- ADS-B 模式的 3D 地球视图(WorldWind Kotlin):每架飞机画在它报告的高度上,并有一条线连到地面;高度可以放大 1、5、10、20 倍,方便看出高低差别;地球可以用两根手指旋转、倾斜和缩放。没有网络时显示应用自带的地球图像,不显示街道地图
- 内置离线飞机数据库:注册号、机型、运营人、出厂年份、是否军用
- 自动或手动增益调节
- 接收点可用系统定位,也可长按地图手动设置,用于计算距离与方位
- ADS-B 模式的联网查询(可选,默认关闭):连接 Wi-Fi 时,通过 [adsbdb](https://www.adsbdb.com) 接口查询收到的飞机的机型、运营者、航班号、出发地和目的地以及照片。只发送收到的飞机的 ICAO 地址和呼号,不发送接收点位置。航线是按航班号查到的常用航线,可能有误
- 信号接收与解码完全离线,只有地图瓦片、可选的联网查询和空间站轨道数据(大约每天更新两次)需要联网

### 硬件要求

- 支持 USB Host(OTG)的 Android 13(API 33)及以上设备,arm64-v8a
- RTL2832U 接收器(USB ID `0bda:2838` 或 `0bda:2832`),例如 RTL-SDR Blog V3 / V4
- OTG 转接线,以及与频段匹配的天线:ADS-B 用 1090 MHz 天线,AIS 用海事 VHF(162 MHz)天线,APRS 用 144 MHz 业余频段天线。空间站图片要用与所用频率匹配的天线:437.550 MHz 用 430 MHz 频段天线(偶极天线每边约 16 cm),145.800 MHz 用 144 MHz 频段天线(每边约 49 cm)。1090 MHz 天线收不到 AIS、APRS 和空间站图片。

### 构建

1. 用 Android Studio 打开项目(需要安装 NDK 和 CMake)。
2. 等待 Gradle 同步完成后运行 `app`,或在命令行执行:

   ```bash
   ./gradlew assembleDebug
   ```

`local.properties` 不在仓库中,Android Studio 会自动生成;命令行构建时请自行创建并写入 `sdk.dir`。

WorldWind Kotlin 是用 Kotlin 2.5 编译的,所以根目录的 `build.gradle.kts` 把 Kotlin Gradle 插件 2.5.0 加入了构建类路径,app 模块开启了核心库脱糖。两项都已配置好,不需要手动安装任何东西。

### 使用

1. 用 OTG 线把 RTL-SDR 接到设备上,并允许 USB 访问。
2. 在左侧列表选择 ADS-B、AIS、APRS 或航空无线。APRS 模式下点击频率按钮选择所在地区的频率或手动输入,点击速率按钮在 1200 和 9600 bps 之间切换。航空无线模式下点击右侧列表中的频道即可跳转,或点击"输入频率"手动输入;点击"录音"立即开始录音,再点一次停止并保存。收听到的通信内容不得向他人泄露或加以利用(日本《电波法》第 59 条)。接收空间站图片时,先在"空间站信息"里查好下次过境时间,再切到"空间站图片",选择活动公告的频率,在过境开始前几分钟连接;图片会逐行显示,收完后自动保存。勾选"有信号时自动录音"可以同时保存音频。
3. 点击"连接"开始接收。
4. 天线要能看到天空,放在窗边或室外效果最好。AIS 要在能看到海面或港口的地方才收得到,APRS 电台每隔几分钟才发一次。空间站只在公告的活动期间发送图片,每次过境最多能看到十分钟左右,最高仰角超过 30° 的过境效果最好。
5. 点击定位按钮或长按地图来设置接收点。
6. ADS-B 模式下点击"3D"从平面地图切换到地球,点击"2D"切回。"高度 ×5"用来改变高度的放大倍数;1 倍是真实高度,在地图的比例下几乎看不出来。点击飞机可以选中它,长按地面可以设置接收点。

### 项目结构

| 路径 | 说明 |
| --- | --- |
| `app/src/main/java/.../sdr/` | USB 管理、接收器控制、飞机数据模型与离线数据库 |
| `app/src/main/java/.../iss/` | 空间站轨道计算与轨道根数下载 |
| `app/src/main/java/.../ui/aircraft/` | ADS-B、AIS、APRS 共用的地图与列表界面;`AircraftGlobe.kt` 是 3D 地球 |
| `app/src/main/java/.../ui/airband/`、`ui/sstv/`、`ui/iss/` | 航空无线、空间站图片、空间站信息界面 |
| `app/src/main/cpp/` | ADS-B、AIS、APRS 解码器,航空无线 AM 接收,SSTV 接收与 Robot 36 解码,JNI 桥接 |
| `app/src/main/cpp/tests/` | 用模拟的 AIS、APRS、航空无线、SSTV 信号验证解码器的主机测试 |
| `app/src/main/cpp/third_party/` | libusb、rtl-sdr-blog 源码 |
| `app/src/main/assets/` | 离线飞机数据库 |
| `tools/build_aircraft_db.py` | 从 tar1090-db 生成离线数据库的脚本 |

第三方组件及其许可证见 [Third-party components](#third-party-components)。

为什么用 GPL 第 3 版或更高版本:应用里的 librtlsdr 采用 GPL(第 2 版或更高版本),所以整个应用必须以 GPL 发布。3D 地球用的 WorldWind Kotlin 采用 Apache License 2.0,它与 GPL 第 2 版不兼容,与第 3 版兼容。因此能把这两个库放进同一个应用并分发的,只有 GPL 第 3 版或更高版本。以开头的英文 [Why version 3 of the GPL](#why-version-3-of-the-gpl) 为准。
