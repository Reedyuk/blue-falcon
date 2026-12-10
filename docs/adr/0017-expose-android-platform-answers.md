# ADR 0017: Expose Android's Answers for Scan Filtering, Connection Priority and Peripheral Disconnect

**Status:** Proposed

**Date:** 2026-12-10

**Deciders:** Blue Falcon maintainers and community contributors

**Technical Story:** [Issue #345](https://github.com/Reedyuk/blue-falcon/issues/345) (platform scan filter), [Issue #346](https://github.com/Reedyuk/blue-falcon/issues/346) (connection priority result), [Issue #347](https://github.com/Reedyuk/blue-falcon/issues/347) (peripheral disconnect confirmation)

## Context

Three Android behaviours are hidden behind Blue Falcon's API today. In each case the platform gives
an answer or makes a distinction that a long-running app needs, and the library drops it:

1. **Scan filtering.** `AndroidEngine.scan(filters, config)` always passes one empty `ScanFilter`
   to `BluetoothLeScanner.startScan` and matches `ServiceFilter`s in software. That is deliberate:
   issue #222 showed that some accessories put their UUID only in the service data AD structure,
   which a platform `setServiceUuid` filter does not match. Android, however, treats this scan as
   unfiltered. Since Android 8.1 an unfiltered scan stops while the screen is off, and after 30
   minutes it is downgraded to opportunistic, so it sees nothing unless another app scans. Every
   advertisement nearby also wakes the application processor. A caller cannot change the platform
   filter list, which is built inside `scan`.
2. **Connection priority.** `requestConnectionPriority` returns `Unit`. Android's
   `BluetoothGatt.requestConnectionPriority` returns `false` when the stack does not take the
   request (for example while another GATT operation is in flight), and the engine drops that
   value. A caller cannot retry or even log whether its request was taken.
3. **Peripheral disconnect.** On Android, `PeripheralSession.disconnect()` returns
   `DisconnectResult.Disconnected` as soon as it has called `BluetoothGattServer.cancelConnection`,
   while the session stays `Active` until `onConnectionStateChange`. `cancelConnection` returns
   nothing and only releases this app's hold on the link. When another GATT server on the phone
   (for example Google Play services) holds the same link, the link stays up and data keeps
   flowing; the callback came about 100 s later in one observed case (Pixel 6a, Android 17). The
   caller is told `Disconnected` for a live link.

Constraints: every change must be source and binary compatible with 3.8 (JVM, Android and klib);
defaults must keep today's behaviour, except where today's behaviour is a wrong answer (item 3);
platforms without the Android API must keep working unchanged.

## Decision

We will add one opt-in setting, one new query and one corrected result, each in its own pull request.

### 1. Opt-in platform service UUID scan filter (`core`, `engines/android`)

```kotlin
data class ScanConfig(
    val mode: ScanMode = ScanMode.LowLatency,
    val reportDelay: Duration = Duration.ZERO,
    val allowDuplicates: Boolean = true,
    val platformServiceFilter: Boolean = false, // new
)
```

When `platformServiceFilter` is `true` and the scan has service filters, `AndroidEngine` passes one
`ScanFilter.Builder().setServiceUuid(uuid)` per distinct `ServiceFilter` UUID, so the controller
filters and Android keeps the scan running with the screen off. Software matching still applies.
With the default `false`, or with no service filters, the engine passes one empty filter as today.
Apple engines ignore the field (Core Bluetooth always filters by service); Windows, JS and Raspberry
Pi ignore it as they ignore the rest of `ScanConfig`.

**Limit:** a platform service UUID filter matches only the service UUID lists of an advertisement.
With the flag on, devices that put their UUID only in service data are not found (issue #222). The
default stays off for that reason, and the KDoc and README say so.

### 2. `requestConnectionPriorityWithResult` (`core`, `engines/android`)

```kotlin
// BlueFalcon (final) and BlueFalconEngine (with a default body)
fun requestConnectionPriorityWithResult(
    peripheral: BluetoothPeripheral,
    priority: ConnectionPriority,
): ConnectionPriorityResult

sealed interface ConnectionPriorityResult {
    data object Requested : ConnectionPriorityResult     // Android returned true
    data object Rejected : ConnectionPriorityResult      // Android returned false; nothing changed
    data object Disconnected : ConnectionPriorityResult  // no current connection
    data object Unsupported : ConnectionPriorityResult   // no platform API; nothing requested
    data class Failed(val cause: Throwable?) : ConnectionPriorityResult // e.g. SecurityException
}
```

`AndroidEngine` maps the framework's boolean for each current GATT client of the device (normally
one; any `true` counts as `Requested`). The engine interface's default body returns `Unsupported`,
so other engines and third-party engines need no change. `Requested` means Android took the
request, not that the connection parameters changed. `requestConnectionPriority` is unchanged.

### 3. `disconnect()` reports `Disconnected` only after the platform closes the connection (`peripheral`)

```kotlin
data class PeripheralConfig(
    /* existing parameters */
    val disconnectConfirmationTimeout: Duration = 5.seconds, // new; positive and finite
)

class PeripheralDisconnectTimeoutException(
    val sessionId: PeripheralSessionId,
    val timeout: Duration,
) : IllegalStateException
```

Where the backend reports connection closure (`PeripheralCapabilities.connectionLifecycleVisibility`,
today Android), `PeripheralSession.disconnect()` waits after the platform took the request, outside
the session's operation lock, for the session to leave `Active`, up to
`disconnectConfirmationTimeout`:

- closure reported in time: `DisconnectResult.Disconnected`, as before;
- no closure in time: `DisconnectResult.Failed(PeripheralDisconnectTimeoutException)`, and the
  session stays `Active`, which matches the link. A late platform callback still closes the session.

Backends without closure reports (Apple, which returns `Unsupported` for a forced disconnect) never
wait.

**Behaviour change:** on Android, `disconnect()` now returns after the platform's disconnect callback
(normally well under a second) instead of immediately, and returns `Failed` after 5 s when another
GATT server keeps the link up. Callers that already handle `DisconnectResult.Failed` need no change.

### Compatibility

All three are additions. For the two data classes that gain a property, the 3.8 constructor and
`copy` stay as `@Deprecated(level = HIDDEN)` overloads with their default values, so call sites
compiled against 3.8, including those that omit arguments, still link. The 3.8.1 JVM, Android and
klib ABI dumps (Kotlin `abiValidation`) are a subset of the new ones. The new `BlueFalconEngine`
method has a default body (JVM default method plus `DefaultImpls`).

## Consequences

### Positive

- Android apps can scan with the screen off and past 30 minutes without restarting the scan.
- Callers can retry a rejected priority request and log what Android answered.
- `DisconnectResult.Disconnected` now means the link is gone, matching `session.state`.
- No change for callers that use the defaults, apart from the corrected disconnect result.

### Negative

- `platformServiceFilter = true` misses devices that advertise their UUID only in service data (#222).
- Two ways to request connection priority exist side by side.
- `disconnect()` on Android can now take up to `disconnectConfirmationTimeout` and can return
  `Failed` where it used to return `Disconnected`.

### Neutral

- Each data class carries a hidden overload for binary compatibility.
- Apple, Windows, JS and Raspberry Pi behaviour is unchanged.

## Alternatives Considered

### Alternative 1: Platform scan filters by default

**Pros:** every Android app gets screen-off scanning.

**Cons:** breaks #222 for existing users.

**Why not chosen:** a silent regression for devices that use service data.

### Alternative 2: Add a service-data platform filter next to the service UUID filter

Android ORs platform filters, so `setServiceData(uuid, byteArrayOf())` per UUID may also match #222
devices.

**Pros:** could make the flag safe for #222 devices.

**Cons:** not verified across controllers with filter offload.

**Why not chosen:** left as a possible follow-up; the first change stays small.

### Alternative 3: Change `requestConnectionPriority` to return a value

**Pros:** one function.

**Cons:** breaks source and binary compatibility for callers and engine implementations.

**Why not chosen:** compatibility.

### Alternative 4: Keep `Disconnected` and document that it means "requested"

**Pros:** no behaviour change.

**Cons:** the result keeps contradicting `session.state`; every caller has to wait for the state itself.

**Why not chosen:** the library already knows when the platform closes the connection.

### Alternative 5: Wait for closure without a timeout

**Pros:** never returns `Failed` for a slow callback.

**Cons:** `disconnect()` can hang for minutes or forever when another GATT server holds the link.

**Why not chosen:** a bounded, configurable wait gives callers a definite answer.

## Implementation Notes

- One pull request per change, each with unit tests: `AndroidScanSettingsTest` (platform filter
  list), `ConnectionPriorityResultTest` (core and Android mapping),
  `PeripheralSessionContractTest` and `AndroidPeripheralDisconnectConfirmationTest` (disconnect).
- The pull requests are independent of each other.

## Related Decisions

- [ADR 0007: Introduce a Production-Grade Peripheral/GATT Server Module](0007-introduce-production-grade-peripheral-module.md)
- [ADR 0008: Structured Per-Peripheral Connection State Machine](0008-structured-peripheral-connection-state-machine.md)

## References

- [Issue #222](https://github.com/Reedyuk/blue-falcon/issues/222): devices that put their UUID only in service data
- [Android `ScanFilter.Builder.setServiceUuid`](https://developer.android.com/reference/android/bluetooth/le/ScanFilter.Builder#setServiceUuid(android.os.ParcelUuid))
- [Android `BluetoothGatt.requestConnectionPriority`](https://developer.android.com/reference/android/bluetooth/BluetoothGatt#requestConnectionPriority(int))
- [Android `BluetoothGattServer.cancelConnection`](https://developer.android.com/reference/android/bluetooth/BluetoothGattServer#cancelConnection(android.bluetooth.BluetoothDevice))
