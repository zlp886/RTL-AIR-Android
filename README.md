# zlpRTL

## Legal Notice

**Read this section before using, building, or redistributing this project. This notice is written in English, and the English text prevails over any translation.**

### License

Copyright (C) 2026 the zlpRTL authors.

zlpRTL is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 2 of the License, or (at your option) any later version. The full license text is in [LICENSE](LICENSE).

SPDX-License-Identifier: `GPL-2.0-or-later`

Third-party components keep their own licenses, listed under [Third-party components](#third-party-components).

### No warranty and no liability

This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. To the maximum extent permitted by applicable law, the authors and contributors accept no liability for any claim, damage, loss, penalty, or legal consequence arising from the use, misuse, or inability to use this software, or from the use of any data it receives or displays. See sections 11 and 12 of the [LICENSE](LICENSE).

### Lawful use only

This project must be used only within the legal framework of the country or region where it is used.

- The rules on receiving, decoding, recording, displaying, and sharing aeronautical radio signals such as ADS-B differ between countries and regions. In some places these activities are restricted, require a licence, or are prohibited.
- Before using this software, you must find out which laws and regulations apply to you and comply with them. This includes radio and telecommunications law, aviation law, privacy and data protection law, and import or export rules for radio equipment.
- You alone are responsible for how you use this software. If such use is not lawful where you are, do not use it.
- The authors and contributors do not encourage or support any unlawful use and accept no responsibility for it.

### Not for navigation or safety

The displayed data may be incomplete, delayed, or wrong. It must not be used for air navigation, air traffic control, collision avoidance, or any other safety-related purpose.

### No affiliation

This project is an independent hobby and educational project. It is not affiliated with or endorsed by any aviation authority, air navigation service provider, airline, or hardware manufacturer.

---

[English](#english) | [日本語](#日本語) | [中文](#中文)

---

## English

zlpRTL is an Android app that receives and decodes 1090 MHz ADS-B signals from an RTL-SDR dongle plugged into a phone or tablet over USB OTG, and shows nearby aircraft on a live map. It needs no root and no separate driver app.

### Features

- Drives the RTL-SDR directly through USB Host (bundled libusb and librtlsdr, with RTL-SDR Blog V4 support)
- Native C++ ADS-B decoding: callsign, position, altitude, speed, heading, vertical rate, squawk, emergency state
- Aircraft positions and trails on a map (MapLibre + OpenFreeMap)
- Bundled offline aircraft database: registration, type, operator, year built, military flag
- Automatic or manual tuner gain
- Receiver location from the system location service, or set by long-pressing the map, used for distance and bearing
- Reception and decoding work fully offline; only the map tiles need a network connection

### Requirements

- An arm64-v8a device with USB Host (OTG) running Android 13 (API 33) or later
- An RTL2832U receiver (USB ID `0bda:2838` or `0bda:2832`), such as the RTL-SDR Blog V3 / V4
- A 1090 MHz antenna and an OTG adapter

### Build

1. Open the project in Android Studio (the NDK and CMake must be installed).
2. After Gradle sync finishes, run `app`, or build from the command line:

   ```bash
   ./gradlew assembleDebug
   ```

`local.properties` is not in the repository. Android Studio generates it automatically; for command-line builds, create it yourself and set `sdk.dir`.

### Usage

1. Connect the RTL-SDR with an OTG adapter and allow USB access.
2. Tap "连接" (Connect) to start receiving. The UI is currently in Chinese only.
3. The antenna needs a clear view of the sky; a window sill or outdoors works best.
4. Tap the locate button or long-press the map to set the receiver location.

### Project layout

| Path | Contents |
| --- | --- |
| `app/src/main/java/.../sdr/` | USB handling, receiver control, aircraft model and offline database |
| `app/src/main/java/.../ui/aircraft/` | Map and aircraft list UI |
| `app/src/main/cpp/` | ADS-B decoder and JNI bridge |
| `app/src/main/cpp/third_party/` | libusb and rtl-sdr-blog sources |
| `app/src/main/assets/` | Offline aircraft database |
| `tools/build_aircraft_db.py` | Script that builds the offline database from tar1090-db |

### Third-party components

| Component | License / terms |
| --- | --- |
| [libusb](https://github.com/libusb/libusb) | LGPL-2.1-or-later, see `app/src/main/cpp/third_party/libusb/COPYING` |
| [rtl-sdr-blog](https://github.com/rtlsdrblog/rtl-sdr-blog) (librtlsdr fork) | GPL-2.0-or-later, see `app/src/main/cpp/third_party/rtl-sdr-blog/COPYING` |
| [MapLibre Native Android](https://github.com/maplibre/maplibre-native) | See the upstream repository |
| Map style and tiles: [OpenFreeMap](https://openfreemap.org/) | Map data © OpenStreetMap contributors |
| Aircraft database: [tar1090-db](https://github.com/wiedehopf/tar1090-db) (Mictronics data) | See the upstream repository |

The app statically links librtlsdr, which is why the project as a whole is released under the GPL.

---

## 日本語

> ライセンス、免責、適法な利用に関する事項は、冒頭の [Legal Notice](#legal-notice)(英語)をご確認ください。英語の記載が正文です。

zlpRTL は、USB OTG でスマートフォンやタブレットに接続した RTL-SDR ドングルから 1090 MHz の ADS-B 信号を受信・デコードし、周囲の航空機を地図上にリアルタイム表示する Android アプリです。root 化も別途のドライバーアプリも不要です。

### 機能

- USB Host 経由で RTL-SDR を直接制御(libusb と librtlsdr を同梱、RTL-SDR Blog V4 に対応)
- ネイティブ C++ による ADS-B デコード:コールサイン、位置、高度、速度、針路、昇降率、スコーク、緊急状態
- 航空機の位置と航跡を地図に表示(MapLibre + OpenFreeMap)
- オフライン航空機データベースを同梱:登録記号、機種、運航者、製造年、軍用機フラグ
- チューナーゲインの自動/手動設定
- 受信地点は端末の位置情報、または地図の長押しで設定でき、距離と方位の計算に使用
- 受信とデコードは完全オフラインで動作し、ネットワークが必要なのは地図タイルのみ

### 必要なもの

- USB Host(OTG)対応、Android 13(API 33)以降の arm64-v8a 端末
- RTL2832U 受信機(USB ID `0bda:2838` または `0bda:2832`)。例:RTL-SDR Blog V3 / V4
- 1090 MHz 用アンテナと OTG アダプター

### ビルド

1. Android Studio でプロジェクトを開きます(NDK と CMake のインストールが必要です)。
2. Gradle の同期完了後に `app` を実行するか、コマンドラインでビルドします。

   ```bash
   ./gradlew assembleDebug
   ```

`local.properties` はリポジトリに含まれていません。Android Studio が自動生成します。コマンドラインでビルドする場合は自分で作成し、`sdk.dir` を設定してください。

### 使い方

1. OTG アダプターで RTL-SDR を接続し、USB アクセスを許可します。
2. 「连接」(接続)をタップして受信を開始します。UI は現在中国語のみです。
3. アンテナは空が見える場所に置いてください。窓際や屋外が最適です。
4. 位置ボタンをタップするか地図を長押しして、受信地点を設定します。

### プロジェクト構成

| パス | 内容 |
| --- | --- |
| `app/src/main/java/.../sdr/` | USB 処理、受信機制御、航空機モデル、オフラインデータベース |
| `app/src/main/java/.../ui/aircraft/` | 地図と航空機リストの UI |
| `app/src/main/cpp/` | ADS-B デコーダーと JNI ブリッジ |
| `app/src/main/cpp/third_party/` | libusb と rtl-sdr-blog のソース |
| `app/src/main/assets/` | オフライン航空機データベース |
| `tools/build_aircraft_db.py` | tar1090-db からオフラインデータベースを生成するスクリプト |

サードパーティコンポーネントとそのライセンスは [Third-party components](#third-party-components) を参照してください。

---

## 中文

> 许可证、免责和合法使用方面的内容,请阅读开头的 [Legal Notice](#legal-notice)(英文)。以英文原文为准。

zlpRTL 是一个 Android 应用:把 RTL-SDR 接收器通过 USB OTG 插到手机或平板上,直接接收并解码 1090 MHz 的 ADS-B 信号,在地图上实时显示周围的飞机。无需 root,也不需要另装驱动应用。

### 功能

- 通过 USB Host 直接驱动 RTL-SDR(内置 libusb 与 librtlsdr,支持 RTL-SDR Blog V4)
- 原生 C++ 解码 ADS-B 报文:呼号、位置、高度、速度、航向、升降率、应答机编码、紧急状态
- 在地图上显示飞机位置与航迹(MapLibre + OpenFreeMap)
- 内置离线飞机数据库:注册号、机型、运营人、出厂年份、是否军用
- 自动或手动增益调节
- 接收点可用系统定位,也可长按地图手动设置,用于计算距离与方位
- 信号接收与解码完全离线,只有地图瓦片需要联网

### 硬件要求

- 支持 USB Host(OTG)的 Android 13(API 33)及以上设备,arm64-v8a
- RTL2832U 接收器(USB ID `0bda:2838` 或 `0bda:2832`),例如 RTL-SDR Blog V3 / V4
- 1090 MHz 天线和 OTG 转接线

### 构建

1. 用 Android Studio 打开项目(需要安装 NDK 和 CMake)。
2. 等待 Gradle 同步完成后运行 `app`,或在命令行执行:

   ```bash
   ./gradlew assembleDebug
   ```

`local.properties` 不在仓库中,Android Studio 会自动生成;命令行构建时请自行创建并写入 `sdk.dir`。

### 使用

1. 用 OTG 线把 RTL-SDR 接到设备上,并允许 USB 访问。
2. 点击"连接"开始接收。
3. 天线要能看到天空,放在窗边或室外效果最好。
4. 点击定位按钮或长按地图来设置接收点。

### 项目结构

| 路径 | 说明 |
| --- | --- |
| `app/src/main/java/.../sdr/` | USB 管理、接收器控制、飞机数据模型与离线数据库 |
| `app/src/main/java/.../ui/aircraft/` | 地图与飞机列表界面 |
| `app/src/main/cpp/` | ADS-B 解码器与 JNI 桥接 |
| `app/src/main/cpp/third_party/` | libusb、rtl-sdr-blog 源码 |
| `app/src/main/assets/` | 离线飞机数据库 |
| `tools/build_aircraft_db.py` | 从 tar1090-db 生成离线数据库的脚本 |

第三方组件及其许可证见 [Third-party components](#third-party-components)。
