# ADR 0019: Let the GATT Server Hold a Central's Connection on Android

**Status:** Proposed

**Date:** 2027-01-01

**Deciders:** Blue Falcon maintainers and community contributors

**Technical Story:** An app that is central and peripheral at once loses the surviving link about 4 seconds after it closes
the redundant one.

## Context

Two phones that both scan and advertise often connect to each other twice: each is the other's central. Both GATT roles
then share one physical connection. The app keeps one role and closes the other.

Android counts the apps that hold a connection. A GATT client holds the one it opened. A GATT server to which a central
connected does not hold anything. When the client closes, no holder is left, and Android starts its idle timer although the
central still uses the server:

```
gatt_update_app_use_link_flag: GATT fixed channel is no longer useful, start link idle timer for 4 seconds
l2c_link_timeout ... All channels closed
CONNECTION_TERMINATED_BY_LOCAL_HOST(0x16)
```

Measured on a Pixel 6a (Android 17) with an iPhone 16 Pro as the central, 1 m apart:

| What the app did | Link |
|---|---|
| closed its GATT client | ended after 4.1 to 4.5 s, 8 of 8 |
| called `BluetoothGattServer.connect(device, false)` on its server first, then closed the client | still up after 60 s, no idle timer, 3 of 3 |

`BluetoothGattServer.cancelConnection` gives the hold up again. Blue Falcon owns the `BluetoothGattServer`, so an app cannot
make the call itself.

## Decision

1. `PeripheralSession` gains `suspend fun hold(): HoldResult`, with a default that returns `HoldResult.Failed`, so other
   implementations of the interface still compile.
2. `HoldResult` is `Held`, `NotRequired` or `Failed(cause)`.
3. **Android:** `hold()` calls `connect(device, false)` on the server and for the device of that session. A second call
   does nothing. The state of the hold is read and changed only under the stack's lock.
4. **The hold ends** with `disconnect()`, with the connection, with the retirement of the session and with the server. At
   the end of a held connection the stack calls `cancelConnection`: if the connection was gone before Android reported it,
   `connect` has started a dial of up to 30 seconds, and this takes it back.
5. **Apple:** `hold()` returns `NotRequired` and does nothing.
6. **Only on request.** A GATT server also hears of connections that other apps opened. Holding every one would keep
   strangers' connections open.

## Consequences

### Positive

- An app with both roles can close the redundant one and keep the link.
- No behaviour change for anyone who does not call it.

### Negative

- After `disconnect()` a held connection ends after Android's idle timer, about 4 seconds, if nobody else holds it.
  `PeripheralConfig.disconnectConfirmationTimeout` is 5 seconds by default, so the margin is small.
- Measured on one pair of phones and for 60 seconds.
- If the central is already connected again when Android reports the old end, that `cancelConnection` may reach the new
  connection. Not checked. An app that holds each session it needs holds the new one as well.

### Neutral

- The behaviour of `connect` on an open connection was read in AOSP (`GATT_Connect`, `gatt_update_app_use_link_flag`). The
  public documentation does not describe it.

## Alternatives Considered

### Alternative 1: Hold every connection when it opens

**Why not chosen:** it would also hold connections of other apps.

### Alternative 2: Keep the redundant GATT client open

It works too (3 of 3 after 60 seconds), and needs no change here.

**Why not chosen:** the app keeps a half-open client that still gets notifications and must be closed at every end of the
link.

## Implementation Notes

- `AndroidSessionHolds` keeps the state. Covered by `AndroidSessionHoldsTest` and `AndroidPeripheralHoldTest`.
