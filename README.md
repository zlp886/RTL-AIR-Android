# zlpRTL

[中文](#中文) | [English](#english) | [日本語](#日本語)

---

## 中文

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

### 第三方组件

- [libusb](https://github.com/libusb/libusb):LGPL-2.1
- [rtl-sdr-blog](https://github.com/rtlsdrblog/rtl-sdr-blog)(librtlsdr 分支):GPL-2.0
- [MapLibre Native Android](https://github.com/maplibre/maplibre-native)
- 地图样式与瓦片:[OpenFreeMap](https://openfreemap.org/),地图数据 © OpenStreetMap 贡献者
- 飞机数据库:[tar1090-db](https://github.com/wiedehopf/tar1090-db)(Mictronics 数据)

本应用静态链接了 GPL-2.0 的 librtlsdr,分发时需要遵守 GPL 的要求。

### 免责声明

本项目仅用于学习和业余无线电爱好。接收航空无线电信号的合法性因国家和地区而异,请遵守当地法律法规。显示的数据不得用于导航或任何与安全相关的用途。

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

- [libusb](https://github.com/libusb/libusb): LGPL-2.1
- [rtl-sdr-blog](https://github.com/rtlsdrblog/rtl-sdr-blog) (librtlsdr fork): GPL-2.0
- [MapLibre Native Android](https://github.com/maplibre/maplibre-native)
- Map style and tiles: [OpenFreeMap](https://openfreemap.org/), map data © OpenStreetMap contributors
- Aircraft database: [tar1090-db](https://github.com/wiedehopf/tar1090-db) (Mictronics data)

The app statically links the GPL-2.0 librtlsdr, so distribution must comply with the GPL.

### Disclaimer

This project is for learning and hobby use only. The legality of receiving aeronautical radio signals varies by country and region; follow your local laws. The displayed data must not be used for navigation or any safety-related purpose.

---

## 日本語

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

### サードパーティコンポーネント

- [libusb](https://github.com/libusb/libusb):LGPL-2.1
- [rtl-sdr-blog](https://github.com/rtlsdrblog/rtl-sdr-blog)(librtlsdr フォーク):GPL-2.0
- [MapLibre Native Android](https://github.com/maplibre/maplibre-native)
- 地図スタイルとタイル:[OpenFreeMap](https://openfreemap.org/)、地図データ © OpenStreetMap contributors
- 航空機データベース:[tar1090-db](https://github.com/wiedehopf/tar1090-db)(Mictronics データ)

本アプリは GPL-2.0 の librtlsdr を静的リンクしているため、配布時は GPL の条件に従う必要があります。

### 免責事項

本プロジェクトは学習および趣味を目的としたものです。航空無線の受信に関する法規制は国や地域によって異なりますので、現地の法令を遵守してください。表示されるデータを航法や安全に関わる用途に使用しないでください。
