# ADR 0018: Configurable GATT Operation Timeout on the Android and Apple Engines

**Status:** Proposed

**Date:** 2026-12-05

**Deciders:** Blue Falcon maintainers and community contributors

**Technical Story:** [Issue #343](https://github.com/Reedyuk/blue-falcon/issues/343) - the fixed 10-second operation watchdog disconnects a peripheral
while the user is still typing a pairing passkey.

## Context

Since #297 (Android) and #298 (Apple, fixing #290), both central engines guard each in-flight
GATT operation with a watchdog. If the platform callback does not arrive within 10 seconds, the
operation fails and the connection is quarantined and disconnected. This bounds recovery from a
lost callback without letting a late callback complete a newer operation.

The 10 seconds are fixed:

- Apple: `AppleCentralWriteController` schedules `delay(10_000L)` for reads, writes with response
  and notification subscription changes.
- Android: `GATT_OPERATION_TIMEOUT_MS = 10_000L` is passed to every connection's
  `CentralGattOperationGate`, which serializes all GATT operations.

ADR 0014 already named the risk: "a badly-chosen timeout could make an otherwise
slow-but-successful pairing-triggered read fail spuriously". This happens in practice. With a
BLE peripheral that requires LE Legacy pairing with a passkey, the first notification subscription
on iOS starts pairing. The system dialog appears about 0.3 s later, and
`didUpdateNotificationStateFor` only arrives after the user has entered the passkey. Measured on
an iPhone (iOS 27.2.1) with 3.8.1, entries took 8.4 s, 9.4 s and 25.8 s. The 25.8 s entry failed:
the watchdog fired at 10 s ("Apple subscription callback timed out"), the engine disconnected,
pairing was lost, and the dialog stayed on screen without effect. The same entry succeeds with
3.7.13, which had no watchdog. Without any entry, iOS cancels pairing itself after about 30 s.

The library cannot see that pairing is in progress: Core Bluetooth reports no pairing state, and
on Android the bond-state broadcast is not tied to the pending GATT operation. So the engine
cannot extend the deadline only while a dialog is on screen. The app knows its peripheral and can
choose a suitable value.

## Decision

We will make the watchdog timeout configurable per engine, with the current 10 seconds as the
default:

1. **Apple:** `AppleEngineConfiguration` gains
   `operationTimeout: Duration = AppleEngineConfiguration.DEFAULT_OPERATION_TIMEOUT` (10 s).
   `AppleEngine` passes it to `AppleCentralWriteController`, which uses it for every watchdog it
   schedules (read, write with response, subscription). The constructor
   `AppleEngineConfiguration(restorationIdentifier)` keeps its signature, also for Swift callers.
2. **Android:** `AndroidEngine` gains a last constructor parameter
   `operationTimeout: Duration = AndroidEngine.DEFAULT_OPERATION_TIMEOUT` (10 s), passed to each
   `CentralGattOperationGate`. The constructor `(Context, Logger?, Boolean)` keeps its signature,
   also for Java callers.
3. **One value per engine, not one per operation kind.** Pairing can be triggered by any access to
   a protected attribute (read, write or CCCD write), so an app that raises one would raise all of
   them. On Android every operation already shares one queue and one gate timeout.
4. **`Duration.INFINITE` turns the watchdog off**, following the `withTimeout` convention. The gate
   then schedules no timer. The value must be positive; zero and negative values are rejected at
   construction.

## Consequences

### Positive

- Apps with passkey pairing can keep current Blue Falcon versions instead of staying on 3.7.13.
- No behaviour change for anyone who does not set the value.
- The ownership invariants from #290/#297/#298 stay unchanged: a watchdog still only terminalizes
  the exact operation instance that scheduled it, and late callbacks are still rejected.

### Negative

- A larger value delays recovery from a callback that is really lost, by up to that value.
- With `Duration.INFINITE`, a lost callback keeps the operation pending until the peripheral
  disconnects or the engine is closed. On Apple, cancelling the caller does not release the
  physical slot (by design since #298); on Android the connection's GATT queue stays blocked.
  This is opt-in and documented.
- On Android the value also bounds service discovery and MTU requests, not only the operations
  that can trigger pairing.

### Neutral

- Windows, macOS-JVM, RPi and JS keep their own timeouts; they are not part of this change.
- The separate 10 s Apple terminal watchdog for connection teardown is unchanged.

## Alternatives Considered

### Alternative 1: Separate timeouts per operation kind (read, write, subscription)

**Pros:**
- Finer control; an app could raise only the subscription timeout.

**Cons:**
- Pairing is not tied to one operation kind, so callers would set all values to the same number.
- Android has one gate and one timeout for all operations; per-kind values need a new mapping
  from operation type to timeout in the gate.
- Three settings to document and test instead of one.

**Why not chosen:** More API for no practical gain in the pairing case.

### Alternative 2: Raise the fixed default (for example to 35 s)

**Pros:**
- No new API.

**Cons:**
- Slows recovery from lost callbacks for every app, including those that never pair.
- Still a guess; some peripherals or users may need more.

**Why not chosen:** The default suits the common case; only apps that pair need more.

### Alternative 3: Extend the deadline while pairing is in progress

**Pros:**
- Keeps fast recovery outside pairing.

**Cons:**
- Core Bluetooth exposes no pairing state; Android's bond broadcast cannot be matched reliably to
  the pending operation.

**Why not chosen:** Not implementable reliably on Apple.

## Implementation Notes

- Apple: `AppleCentralWriteController(operationTimeout = ...)` builds its default `scheduleTimeout`
  from the value and returns no job for `Duration.INFINITE`. Covered by
  `AppleCentralOperationTimeoutTest`.
- Android: `gattOperationWatchdogMillis(Duration)` validates and converts the value (`null` for
  infinite, at least 1 ms otherwise); `CentralGattOperationGate.timeoutMillis` became nullable.
  Covered by `AndroidOperationTimeoutTest` and new cases in `CentralGattOperationGateTest`.
- README documents the setting next to the scan settings.

## Related Decisions

- [ADR 0014: Suspend `readCharacteristic` Until the Value Is Actually Received](0014-suspending-characteristic-reads.md) -
  introduced bounded per-engine timeouts and named the pairing risk this ADR addresses.

## References

- [Issue #343: Make the 10 s GATT operation watchdog configurable](https://github.com/Reedyuk/blue-falcon/issues/343)
- [Issue #290: Apple central: provide bounded recovery for missing terminal and operation callbacks](https://github.com/Reedyuk/blue-falcon/issues/290)
- [PR #297: Android central: order GATT readiness and fence operation watchdogs](https://github.com/Reedyuk/blue-falcon/pull/297)
- [PR #298: Apple central: bound missing-callback recovery with peer epochs](https://github.com/Reedyuk/blue-falcon/pull/298)
