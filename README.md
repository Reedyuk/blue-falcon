# ![Blue Falcon](bluefalcon.png) Blue-Falcon 

[![CI](https://github.com/Reedyuk/blue-falcon/actions/workflows/release.yml/badge.svg)](https://github.com/Reedyuk/blue-falcon/actions/workflows/release.yml)
[![Maven Central](https://img.shields.io/maven-central/v/dev.bluefalcon/blue-falcon-core?label=Maven%20Central)](https://central.sonatype.com/search?q=dev.bluefalcon)
[![Kotlin](https://img.shields.io/badge/kotlin-2.3.0-blue.svg?logo=kotlin)](https://kotlinlang.org)
[![License](https://img.shields.io/github/license/Reedyuk/blue-falcon)](LICENSE)

[![Android](https://img.shields.io/badge/platform-android-brightgreen.svg?style=flat)](#)
[![iOS](https://img.shields.io/badge/platform-ios-lightgrey.svg?style=flat)](#)
[![macOS](https://img.shields.io/badge/platform-macos-lightgrey.svg?style=flat)](#)
[![watchOS](https://img.shields.io/badge/platform-watchos-lightgrey.svg?style=flat)](#)
[![Raspberry Pi](https://img.shields.io/badge/platform-rpi-lightgrey.svg?style=flat)](#)
[![JavaScript](https://img.shields.io/badge/platform-js-yellow.svg?style=flat)](#)
[![Windows](https://img.shields.io/badge/platform-windows-blue.svg?style=flat)](#)

**A Bluetooth Low Energy (BLE) Kotlin Multiplatform library for iOS, Android, MacOS, watchOS, Raspberry Pi, Windows, and JavaScript.**

Blue Falcon provides a unified API for Bluetooth LE operations across all platforms. Each platform implementation compiles to native code, ensuring optimal performance and seamless integration with platform-specific APIs.

> **🎉 Version 3.0+** introduces a plugin-based engine architecture inspired by Ktor, enabling extensibility. The 2.x API is still available via a compatibility layer — see the [Migration Guide](docs/MIGRATION_GUIDE.md).

## ✨ Features

- **🔌 Plugin Architecture** - Extensible engine system with official and community plugins
- **📱 Cross-Platform** - Single API for iOS, Android, macOS, watchOS, JavaScript, Windows, and Raspberry Pi
- **🔄 Legacy Support** - 2.x API available via compatibility layer (see [Migration Guide](docs/MIGRATION_GUIDE.md))
- **⚡ Native Performance** - Compiles to platform-native code (Obj-C, JVM, JS, etc.)
- **🔧 Flexible APIs** - Choose between Flow-based reactive API or delegate callbacks
- **🎯 Type-Safe** - Full Kotlin type safety across all platforms
- **Peripheral / GATT Server** - Advertising, local services, multi-central sessions, and targeted notifications on Android, iOS, and macOS (3.7.0+)

## 📦 Installation

> **Upgrading from 2.x?** See the [Migration Guide](docs/MIGRATION_GUIDE.md) — most apps require zero code changes.

### Core + Engine

```kotlin
commonMain.dependencies {
    implementation("dev.bluefalcon:blue-falcon-core:3.8.2")
}

// Add platform-specific engines
androidMain.dependencies {
    implementation("dev.bluefalcon:blue-falcon-engine-android:3.8.2")
}

iosMain.dependencies {
    implementation("dev.bluefalcon:blue-falcon-engine-ios:3.8.2")
}

watchosMain.dependencies {
    implementation("dev.bluefalcon:blue-falcon-engine-watchos:3.8.2")
}
```

#### Optional Plugins

```kotlin
commonMain.dependencies {
    // Logging support
    implementation("dev.bluefalcon:blue-falcon-plugin-logging:3.8.2")
    
    // Automatic retry with exponential backoff
    implementation("dev.bluefalcon:blue-falcon-plugin-retry:3.8.2")
    
    // Service/characteristic caching
    implementation("dev.bluefalcon:blue-falcon-plugin-caching:3.8.2")
    
    // Connection success/failure counts, operation latency, and throughput metrics
    implementation("dev.bluefalcon:blue-falcon-plugin-metrics:3.8.2")

    // Bounded, observable central GATT command queue
    implementation("dev.bluefalcon:blue-falcon-plugin-command-queue:3.8.2")
}
```

## 🚀 Quick Start

```kotlin
import dev.bluefalcon.core.*
import dev.bluefalcon.plugins.logging.*

// Configure with DSL
val blueFalcon = BlueFalcon {
    engine = AndroidEngine(context)  // or IosEngine(), MacosEngine(), etc.
    
    install(LoggingPlugin) {
        level = LogLevel.DEBUG
    }
    
    install(RetryPlugin) {
        maxAttempts = 3
        initialDelay = 500
    }
}

// Reactive Flow API
launch {
    blueFalcon.peripherals.collect { devices ->
        devices.forEach { device ->
            println("Device: ${device.name}")
        }
    }
}

// Start scanning
blueFalcon.scan()
```

### Scan and advertise settings

`scan()` keeps its previous defaults. Pass a `ScanConfig` to change them, for
example for duty cycling between foreground and background:

```kotlin
blueFalcon.scan(config = ScanConfig(mode = ScanMode.LowPower))          // background
blueFalcon.scan(config = ScanConfig(reportDelay = 5.seconds))           // Android batch scan
blueFalcon.scan(listOf(ServiceFilter(serviceUuid)),
    config = ScanConfig(platformServiceFilter = true))                   // Android scan with the screen off
```

Peripheral advertising takes `AdvertiseConfig(advertiseMode = AdvertiseMode.LowPower,
txPowerLevel = AdvertiseTxPower.Low)`.

| Setting | Default (unchanged) | Android | iOS / macOS / watchOS |
|---|---|---|---|
| `ScanConfig.mode` | `LowLatency` | `ScanSettings.setScanMode` | Ignored (OS controls the duty cycle) |
| `ScanConfig.reportDelay` | `0` | `setReportDelay`; needs offloaded batching support | Ignored |
| `ScanConfig.allowDuplicates` | `true` | Ignored (Android reports every advertisement) | `CBCentralManagerScanOptionAllowDuplicatesKey` |
| `ScanConfig.platformServiceFilter` | `false` | One `ScanFilter.setServiceUuid` per `ServiceFilter`; misses devices that put the UUID only in service data (#222) | Ignored (Core Bluetooth always filters by service) |
| `AdvertiseConfig.advertiseMode` | `Balanced` | `AdvertiseSettings.setAdvertiseMode` | Ignored |
| `AdvertiseConfig.txPowerLevel` | `Medium` | `AdvertiseSettings.setTxPowerLevel` | Ignored |

Windows, JS and Raspberry Pi engines ignore `ScanConfig`.

### GATT operation timeout (Android, iOS, macOS, watchOS)

The Android and Apple engines wait at most 10 seconds for the platform callback of a GATT
operation. If it does not arrive, the operation fails and the engine disconnects the peripheral,
so a lost callback cannot block the connection forever.

Some operations take longer for a good reason. With a peripheral that requires passkey pairing,
the first access to a protected attribute (often the first notification subscription) opens the
system pairing dialog, and the callback only arrives after the user has typed the passkey. Raise
the timeout for such peripherals:

```kotlin
val engine = IosEngine(AppleEngineConfiguration(operationTimeout = 40.seconds))
val engine = AndroidEngine(context, operationTimeout = 40.seconds)
```

| Engine | Setting | Covers |
|---|---|---|
| `AppleEngine`, `IosEngine`, `MacosEngine`, `WatchosEngine` | `AppleEngineConfiguration.operationTimeout` | reads, writes with response, notification subscription changes |
| `AndroidEngine` | `operationTimeout` constructor parameter | every queued GATT operation (discovery, MTU, reads, writes, descriptor writes) |

The default stays 10 seconds. `Duration.INFINITE` turns the watchdog off; an operation whose
callback never arrives then stays pending until the peripheral disconnects. iOS cancels an
unanswered pairing dialog itself after about 30 seconds.

## Peripheral / GATT Server (3.7.0+)

The `blue-falcon-peripheral` module provides the BLE Peripheral role alongside the
Central engines. Production GATT-server backends are available on **Android, iOS,
and macOS**; the other Central platforms do not currently provide this server API.

```kotlin
commonMain.dependencies {
    implementation("dev.bluefalcon:blue-falcon-peripheral:3.8.2")
    // Optional bounded notification queue with fair per-session scheduling
    implementation("dev.bluefalcon:blue-falcon-plugin-queue:3.8.2")
}
```

The module supports a configurable local service/characteristic/descriptor tree,
advertising, independent `PeripheralSession` instances for connected centrals,
subscription tracking, per-session `maximumUpdateValueLength`, and targeted
`session.notify()` calls. Requests include reads, writes, descriptor operations,
and prepared-write batches (`GattCharacteristicWriteBatchRequest`). Applications
must validate requests and send the appropriate ATT responses. Extend the manager
through `PeripheralPluginRegistry`, or install `QueuePlugin` for bounded FIFO
notification queues with aggregate byte limits and fair round-robin scheduling.

Create the manager in platform code:

```kotlin
// Android: dev.bluefalcon.peripheral.android.createBlueFalconPeripheral
val peripheral = createBlueFalconPeripheral(applicationContext)

// iOS/macOS: dev.bluefalcon.peripheral.apple.createBlueFalconPeripheral
val peripheral = createBlueFalconPeripheral()
```

Configure and start it from an application-owned coroutine scope:

```kotlin
import dev.bluefalcon.peripheral.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

val serviceUuid = "84f7e120-63fd-4f79-8b08-5b9780a36a94"
val characteristicUuid = "84f7e121-63fd-4f79-8b08-5b9780a36a94"

// Install the request collector before advertising. This minimal example accepts
// ordinary writes and explicitly rejects other operations.
applicationScope.launch(start = CoroutineStart.UNDISPATCHED) {
    peripheral.requests.collect { request ->
        val status = if (request is GattCharacteristicWriteRequest &&
            !request.preparedWrite && request.offset == 0
        ) {
            println("Received ${request.value.size} bytes from ${request.session.id}")
            GattResponseStatus.Success
        } else {
            GattResponseStatus.RequestNotSupported
        }
        request.response?.respond(status)
    }
}

applicationScope.launch {
    peripheral.sessions.collect { sessions ->
        println("Connected centrals: ${sessions.size}")
    }
}

applicationScope.launch {
    peripheral.start(PeripheralConfig(
        advertiseConfig = AdvertiseConfig(
            localName = "Blue Falcon Peripheral",
            serviceUuids = listOf(serviceUuid),
            services = listOf(GattServiceConfig(
                uuid = serviceUuid,
                characteristics = listOf(GattCharacteristicConfig(
                    uuid = characteristicUuid,
                    properties = setOf(
                        CharacteristicProperty.WRITE,
                        CharacteristicProperty.NOTIFY,
                    ),
                )),
            )),
        ),
    ))
}
```

Use `PeripheralConfig.restorationIdentifier` for Apple state restoration and
declare `bluetooth-peripheral` in `UIBackgroundModes` when enabling it on iOS.
Advertisement fields are platform-dependent:

| Field | Android | iOS / macOS |
|---|---|---|
| `localName` | Ignored. Android cannot set a name per advertiser. | Advertised |
| `includeSystemDeviceName` (default `false`) | Puts the system Bluetooth adapter name (for example "Alice's Pixel") in the scan response | Ignored |
| `serviceUuids` | Advertised | Advertised |
| `manufacturerData` | Advertised | Not supported: `start` fails |
| `serviceData` | Advertised | Not supported: `start` fails. Core Bluetooth does not support service data for advertising |

By default Blue Falcon never broadcasts the system device name. Set
`includeSystemDeviceName = true` only if the user agrees to be identified by it.

Inspect `peripheral.capabilities` and typed notification results before
relying on platform-specific behavior. `stop()` is restartable; `close()` is
terminal and should run before cancelling the owning scope.

See the **[Peripheral Echo Server example](examples/Peripheral-Example/README.md)**
for complete request routing, targeted notifications through `QueuePlugin`,
platform permissions, lifecycle ownership, and restoration setup.

### L2CAP channel server

For bulk data, a running peripheral can publish an L2CAP connection-oriented
channel. Accepted channels use the same `BluetoothSocket` contract as
`BlueFalcon.openL2capChannel` on the central side:

```kotlin
if (peripheral.capabilities.l2capServer) {
    val listener = peripheral.publishL2capChannel(secure = true)
    // Tell centrals the PSM, e.g. in a readable characteristic
    // (Apple convention: ABDD3056-28FA-441D-A470-55A75A52553A, UInt16 little-endian).
    publishPsm(listener.psm)
    applicationScope.launch {
        listener.sockets.collect { socket ->
            launch { socket.incoming.collect { chunk -> handle(socket.sessionId, chunk) } }
        }
    }
}
```

| | Android | iOS / macOS |
|---|---|---|
| Support | Android 10 (API 29)+, `BLUETOOTH_CONNECT` on 12+ | iOS 11+ / macOS 10.13+ |
| Native API | `listenUsingL2capChannel` / `listenUsingInsecureL2capChannel` | `publishL2CAPChannelWithEncryption` |

`stop()`, `close()` and `listener.close()` unpublish the channel and close every
accepted socket. Each listener holds at most 16 open sockets. Inbound data is
buffered without loss until you collect `incoming`. See
[ADR 0016](docs/adr/0016-peripheral-l2cap-coc-server.md).

## 📚 Documentation

- **[Migration Guide](docs/MIGRATION_GUIDE.md)** - Upgrading from 2.x (legacy API reference)
- **[API Reference](docs/API_REFERENCE.md)** - Complete API documentation
- **[Plugin Development](docs/PLUGIN_DEVELOPMENT_GUIDE.md)** - Creating custom plugins
- **[Testing Guide](docs/TESTING_GUIDE.md)** - Testing your BLE code
- **[Publishing Guide](docs/PUBLISHING.md)** - Release and publishing process
- **[Windows Setup](library/src/windowsMain/WINDOWS.md)** - Windows support details, including native DLL build steps
- **[Peripheral / GATT Server example](examples/Peripheral-Example/README.md)** - Advertising, request handling, multi-central sessions, and queued notifications
- **Windows adapter selection** - `WindowsEngine` supports `adapters()` and `selectAdapter(identifier)` for multi-radio hosts

### Architecture

- **[ADR 0001](docs/adr/0001-add-windows-platform-support.md)** - Windows Platform Support
- **[ADR 0002](docs/adr/0002-adopt-plugin-based-engine-architecture.md)** - Plugin-Based Engine Architecture

## 🎯 Platform Support

| Platform | Engine Module | Status | Notes |
|----------|--------------|--------|-------|
| **Android** | `blue-falcon-engine-android` | ✅ Stable | Full BLE support including L2CAP, bonding |
| **iOS** | `blue-falcon-engine-ios` | ✅ Stable | CoreBluetooth wrapper |
| **macOS** | `blue-falcon-engine-macos` | ✅ Stable | CoreBluetooth wrapper |
| **watchOS** | `blue-falcon-engine-watchos` | 🆕 New | CoreBluetooth wrapper (central role only) |
| **JavaScript** | `blue-falcon-engine-js` | ✅ Stable | Web Bluetooth API (`js` browser target) |
| **Wasm (browser)** | `blue-falcon-engine-js` | ✅ Stable | Web Bluetooth API (`wasmJs` browser target) |
| **Windows** | `blue-falcon-engine-windows` | ✅ Stable | WinRT via JNI (Windows 10 1803+) |
| **Raspberry Pi** | `blue-falcon-engine-rpi` | ✅ Stable | Blessed library (BlueZ) |

### Platform Requirements

#### Android
- Minimum SDK: 24 (Android 7.0)
- Compile / target SDK: 36 (Android 16)

##### Android permissions

The Android engine merges these permissions into your app:

| Permission | Declared for |
|---|---|
| `BLUETOOTH`, `BLUETOOTH_ADMIN` | Android 11 and lower (`maxSdkVersion="30"`) |
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | Android 11 and lower (`maxSdkVersion="30"`); BLE scans need location only there |
| `BLUETOOTH_SCAN` | Android 12+, with `usesPermissionFlags="neverForLocation"` |
| `BLUETOOTH_CONNECT`, `BLUETOOTH_ADVERTISE` | Android 12+ |

`neverForLocation` tells Android that scan results are not used to derive
location. Android then filters some beacon advertisements from the results.

**If your app needs location on Android 12+** (for any reason, including maps),
remove the library's limit in your own manifest. A plain re-declaration is not
enough: the manifest merger keeps the library's `maxSdkVersion`.

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION"
        tools:remove="android:maxSdkVersion" />
</manifest>
```

**If your app derives location from BLE scans** (for example beacon
positioning), remove the flag too:

```xml
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    tools:remove="android:usesPermissionFlags" />
```

You still request the runtime permissions yourself.

#### iOS
- Minimum: iOS 13.0+
- Xcode 14.0+

##### Background scan restoration (iOS)

Pass a restoration identifier so that iOS can hand back a running scan after it ends the app in the background:

```kotlin
val engine = IosEngine(AppleEngineConfiguration(restorationIdentifier = "com.example.central"))
val blueFalcon = BlueFalcon(engine)

// Set once, when iOS relaunches the app with a scan it restored. Core Bluetooth keeps
// that scan running, and discoveries arrive in `peripherals` without a new scan() call.
engine.restoredScan.filterNotNull().collect { scan -> println("Restored scan for ${scan.filters}") }
```

- **Only scans are restored, not connections.** Every connection uses its own per-peer `CBCentralManager`, and those managers have no restoration identifier. After a relaunch, scan and connect again.
- iOS doesn't relaunch or restore an app that the user force-quit from the app switcher.
- Add `bluetooth-central` to `UIBackgroundModes` in `Info.plist`. Without it, Core Bluetooth throws `NSInternalInconsistencyException` when the engine is created.
- Create the engine early during launch (for example in `application(_:didFinishLaunchingWithOptions:)`), and use the same identifier every time.
- macOS doesn't support state restoration. The identifier has no effect there.

#### macOS
- Minimum: macOS 10.15+

#### watchOS
- Minimum: watchOS 7.0+

#### JavaScript / Wasm (browser)
- Modern browsers with Web Bluetooth support
- HTTPS required (security policy)
- The `blue-falcon-engine-js` artifact ships both `js` and `wasmJs` browser variants; Gradle resolves the right one for your target automatically
- `scan()` opens the browser's device chooser; dismissing it without picking a device is a no-op (no peripheral added), not an error

#### Windows
- Windows 10 version 1803 (April 2018 Update) or later
- JDK 11+

##### Building `bluefalcon-windows.dll` (from source)

If you are building Blue Falcon's Windows implementation from source, build the native DLL with CMake:

```powershell
cd library\src\windowsMain\cpp
mkdir build
cd build
cmake .. -G "Visual Studio 16 2019" -A x64
cmake --build . --config Release
```

The resulting `bluefalcon-windows.dll` is generated in the `Release` directory. Copy it to your Java library path or to `library/src/windowsMain/resources/`.

For full Windows setup and troubleshooting, see:
- `library/src/windowsMain/WINDOWS.md`
- `library/src/windowsMain/cpp/README.md`

#### Raspberry Pi
- Linux with BlueZ 5.0+
- JDK 11+

## 🏗️ Architecture

Blue Falcon 3.0 uses a three-layer architecture:

```
┌─────────────────────────────────────────┐
│         Your Application Code           │
└─────────────────────────────────────────┘
                    ↓
┌─────────────────────────────────────────┐
│  Core (Interfaces + Plugin System)      │
│  • BlueFalcon API                        │
│  • Plugin Registry                       │
│  • Type Definitions                      │
└─────────────────────────────────────────┘
                    ↓
┌─────────────────────────────────────────┐
│  Platform Engines (7 implementations)   │
│  • AndroidEngine                         │
│  • IosEngine, MacosEngine, WatchosEngine│
│  • JsEngine                              │
│  • WindowsEngine                         │
│  • RpiEngine                             │
└─────────────────────────────────────────┘
                    ↓
┌─────────────────────────────────────────┐
│  Native Platform APIs                    │
│  • Android Bluetooth                     │
│  • CoreBluetooth (iOS/macOS/watchOS)    │
│  • Web Bluetooth                         │
│  • Windows WinRT                         │
│  • BlueZ (Linux)                         │
└─────────────────────────────────────────┘
```

### Official Plugins

- **LoggingPlugin** - Configurable logging with custom loggers
- **RetryPlugin** - Automatic retry with exponential backoff
- **CachingPlugin** - Service/characteristic discovery caching
- **MetricsPlugin** - Connection success/failure counts, operation latency histograms, and read/write throughput ([ADR 0012](docs/adr/0012-metrics-observability-plugin.md))

See the [Plugin Development Guide](docs/PLUGIN_DEVELOPMENT_GUIDE.md) to create your own!

## 🤝 Contributing

We welcome contributions! Blue Falcon follows a structured decision-making process:

### Proposing Major Changes

For significant architectural changes or new features:

1. **Create an Architecture Decision Record (ADR)**
   ```bash
   # Use the ADR template
   cp docs/adr/ADR-TEMPLATE.md docs/adr/XXXX-your-proposal.md
   ```

2. **Let AI help you write it**
   - Use GitHub Copilot or your preferred AI assistant
   - Reference existing ADRs for context
   - See [Contributing Guide](CONTRIBUTING.md) for details

3. **Submit a Pull Request**
   - Link to your ADR
   - Discuss with maintainers
   - Implement once approved

### Quick Contributions

For bug fixes, docs, or small improvements:

1. Fork the repository
2. Create a feature branch
3. Make your changes
4. Submit a Pull Request

See [CONTRIBUTING.md](CONTRIBUTING.md) for detailed guidelines.

## 📖 Examples
blueFalcon.clearPeripherals()

// Check scanning state
val scanning: Boolean = blueFalcon.isScanning
```

#### Observing Discovered Devices

```kotlin
// Observe discovered peripherals via StateFlow
blueFalcon.peripherals.collect { peripherals: Set<BluetoothPeripheral> ->
    // update your UI with the discovered devices
}

// Observe Bluetooth manager state (Ready / NotReady)
blueFalcon.managerState.collect { state: BluetoothManagerState ->
    when (state) {
        BluetoothManagerState.Ready -> { /* Bluetooth is available */ }
        BluetoothManagerState.NotReady -> { /* Bluetooth is unavailable */ }
    }
}
```

#### Connection Management

```kotlin
// Connect to a peripheral (autoConnect = false for direct connection)
blueFalcon.connect(bluetoothPeripheral, autoConnect = false)

// Disconnect from a peripheral
blueFalcon.disconnect(bluetoothPeripheral)
```

> ⚠️ **Do not call `connectionState()` immediately after `connect()`.**
> BLE connections are asynchronous. Polling `connectionState()` right after initiating a connection
> will return `Disconnected` because the platform callback has not fired yet.
> Use `connectionStateUpdates` instead to react to the actual state change:

```kotlin
// ✅ Reactive — subscribe BEFORE calling connect()
launch {
    blueFalcon.connectionStateUpdates.collect { update ->
        when (update.state) {
            BluetoothPeripheralState.Connected    -> println("${update.peripheral.name} connected")
            BluetoothPeripheralState.Disconnected -> println("${update.peripheral.name} disconnected")
            else -> Unit
        }
    }
}

blueFalcon.connect(bluetoothPeripheral)

// ❌ Avoid — connectionState() is a snapshot and will return Disconnected if called too early
val state: BluetoothPeripheralState = blueFalcon.connectionState(bluetoothPeripheral)
```

```kotlin
// Request connection priority (Android-specific, no-op on other platforms)
blueFalcon.requestConnectionPriority(bluetoothPeripheral, ConnectionPriority.High)
// Options: ConnectionPriority.Balanced, ConnectionPriority.High, ConnectionPriority.Low

// Retrieve a previously known peripheral by identifier
val peripheral: BluetoothPeripheral? = blueFalcon.retrievePeripheral("device-identifier")
// Android: MAC address format (e.g., "00:11:22:33:44:55")
// iOS/Native: UUID format (e.g., "XXXXXXXX-XXXX-XXXX-XXXX-XXXXXXXXXXXX")
```

#### Service & Characteristic Discovery

When `autoDiscoverAllServicesAndCharacteristics` is `true` (default), services and characteristics are discovered automatically after connection. You can also trigger discovery manually:

```kotlin
// Discover services (optionally filter by service UUIDs)
blueFalcon.discoverServices(bluetoothPeripheral, serviceUUIDs = emptyList())

// Discover characteristics for a specific service (optionally filter by UUIDs)
blueFalcon.discoverCharacteristics(
    bluetoothPeripheral,
    bluetoothService,
    characteristicUUIDs = emptyList()
)
```

#### Reading & Writing Characteristics

```kotlin
// Read a characteristic value - suspends until the platform actually delivers a result (ADR 0014)
when (val result = blueFalcon.readCharacteristic(bluetoothPeripheral, bluetoothCharacteristic)) {
    is CharacteristicReadResult.Success -> println("Read ${result.value?.size} bytes")
    is CharacteristicReadResult.Failed -> println("Read failed: ${result.cause?.message}")
    CharacteristicReadResult.Disconnected -> println("Peripheral disconnected mid-read")
    CharacteristicReadResult.Unsupported -> println("Read not supported on this platform")
}

// Compatibility overload: no typed delivery outcome
blueFalcon.writeCharacteristic(
    bluetoothPeripheral,
    bluetoothCharacteristic,
    "Hello BLE",
)

// Typed central write
val payload = "Hello BLE".encodeToByteArray()
val result = blueFalcon.writeCharacteristic(
    bluetoothPeripheral,
    bluetoothCharacteristic,
    payload,
    CharacteristicWriteType.WithoutResponse,
)
```

The typed overload is implemented by Android, iOS, native macOS, and watchOS. A `Backpressured` result means
the payload was not retained; wait until the matching entry in
`characteristicWriteCapabilities` is ready and submit it again. `characteristicWriteReady` is only
an edge-triggered optimization and may be missed by a late collector. Other engines currently return
`Unsupported`.

For applications that want bounded buffering and automatic readiness handling, install the optional
command queue plugin:

```kotlin
val commandQueue = CommandQueuePlugin.create {
    maxPendingItemsPerPeripheral = 64
    maxPendingBytes = 64 * 1024
}

val blueFalcon = BlueFalcon {
    engine = platformEngine
    install(commandQueue)
}

launch {
    commandQueue.state.collect { snapshot ->
        println("queued=${snapshot.queuedCount}, sending=${snapshot.inFlightCount}")
    }
}

val result = commandQueue.send(
    peripheral = bluetoothPeripheral,
    characteristic = bluetoothCharacteristic,
    value = payload,
    writeType = CharacteristicWriteType.WithoutResponse,
)

val reading = commandQueue.read(bluetoothPeripheral, bluetoothCharacteristic)
val services = commandQueue.discoverServices(bluetoothPeripheral)
val characteristics = commandQueue.discoverCharacteristics(
    bluetoothPeripheral,
    bluetoothService,
)
val mtuRequest = commandQueue.changeMtu(bluetoothPeripheral, 247)
val subscription = commandQueue.setNotificationSubscription(
    bluetoothPeripheral,
    bluetoothCharacteristic,
    enabled = true,
)
```

The plugin places writes, reads, discovery, MTU requests, and subscription changes into one FIFO per
peripheral while allowing different peripherals to progress concurrently. It waits for confirmed
read, discovery, and subscription outcomes and for durable write readiness after backpressure. MTU
APIs do not expose a portable negotiated result, so a successful command reports that the change was
requested. The plugin does not fragment, persist, reconnect, or retry terminal failures. Call
`commandQueue.close()` when its owning client is no longer used.

For the complete API including descriptors, MTU, L2CAP, and bonding, see the [API Reference](docs/API_REFERENCE.md).

## 📄 License

Blue Falcon is released under the [MIT License](LICENSE).

## 🙏 Acknowledgments

- Built with [Kotlin Multiplatform](https://kotlinlang.org/docs/multiplatform.html)
- Inspired by the [Ktor](https://ktor.io/) plugin architecture
- Community contributors and plugin developers

## 📞 Support

- **Issues:** [GitHub Issues](https://github.com/Reedyuk/blue-falcon/issues)
- **Discussions:** [GitHub Discussions](https://github.com/Reedyuk/blue-falcon/discussions)
- **Documentation:** [docs/](docs/)

---

**Made with ❤️ by the Blue Falcon community**
