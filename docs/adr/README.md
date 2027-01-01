# Architecture Decision Records (ADRs)

This directory contains Architecture Decision Records (ADRs) for the Blue Falcon project.

## What is an ADR?

An Architecture Decision Record (ADR) is a document that captures an important architectural decision made along with its context and consequences. ADRs help:

- Preserve the reasoning behind important decisions
- Onboard new team members and AI assistants
- Avoid revisiting settled decisions
- Understand the evolution of the architecture over time

## ADR Naming Convention

ADRs follow this naming pattern:

```
NNNN-title-with-dashes.md
```

Where:
- `NNNN` is a zero-padded sequential number (0001, 0002, etc.)
- `title-with-dashes` is a brief, descriptive title in kebab-case

Examples:
- `0001-use-kotlin-multiplatform.md`
- `0002-adopt-stateflow-for-state-management.md`
- `0003-implement-windows-support-via-jni.md`

## Creating a New ADR

To create a new ADR, use AI assistance by asking:

> "Create a new ADR for [decision topic]"

Or manually:

1. Find the highest numbered ADR in this directory
2. Create a new file with the next number
3. Copy the template from `ADR-TEMPLATE.md`
4. Fill in the sections
5. Commit with a descriptive message

## ADR Status

ADRs can have the following statuses:

- **Proposed** - Under discussion, not yet approved
- **Accepted** - Approved and currently in effect
- **Deprecated** - No longer recommended but not superseded
- **Superseded** - Replaced by another ADR (reference the new ADR number)
- **Rejected** - Considered but not adopted

## Index

<!-- Add links to ADRs here as they are created -->

- [ADR 0001: Add Windows 10 Platform Support Using Native WinRT APIs](0001-add-windows-platform-support.md) - **Accepted** - 2026-04-10
- [ADR 0002: Adopt Plugin-Based Engine Architecture](0002-adopt-plugin-based-engine-architecture.md) - **Proposed** - 2026-04-10
- [ADR 0003: Add Nordic FOTA Plugin Using SMP Protocol](0003-nordic-fota-plugin.md) - **Accepted** - 2026-04-12
- [ADR 0004: Expose Characteristic Notification Events to Consumers and Plugins](0004-expose-characteristic-notification-events.md) - **Accepted** - 2026-04-18
- [ADR 0005: BLE Device Cloning Plugin](0005-ble-device-cloning-plugin.md) - **Implemented** - 2026-05-15
- [ADR 0006: BLE Device Broadcast Plugin](0006-ble-device-broadcast-plugin.md) - **Accepted** - 2026-05-15
- [ADR 0007: Introduce a Production-Grade Peripheral/GATT Server Module](0007-introduce-production-grade-peripheral-module.md) - **Implemented** - 2026-07-16
- [ADR 0008: Structured Per-Peripheral Connection State Machine](0008-structured-peripheral-connection-state-machine.md) - **Implemented** - 2026-08-27
- [ADR 0009: Bonding/Pairing Plugin](0009-bonding-pairing-plugin.md) - **Proposed** - 2026-08-27
- [ADR 0010: RSSI/Proximity Plugin](0010-rssi-proximity-plugin.md) - **Proposed** - 2026-08-27
- [ADR 0011: Mesh/Multi-Hop Relay Plugin](0011-mesh-multi-hop-relay-plugin.md) - **Proposed** - 2026-08-27
- [ADR 0012: Metrics/Observability Plugin](0012-metrics-observability-plugin.md) - **Implemented** - 2026-08-27
- [ADR 0013: Add Windows Bluetooth Adapter Enumeration and Selection](0013-add-windows-adapter-selection.md) - **Accepted** - 2026-09-01
- [ADR 0014: Suspend `readCharacteristic` Until the Value Is Actually Received](0014-suspending-characteristic-reads.md) - **✅ Implemented** - 2026-09-09
- [ADR 0015: Add an Observable Central Command Queue Plugin](0015-observable-central-command-queue.md) - **✅ Implemented** - 2026-10-01
- [ADR 0016: Peripheral-Role L2CAP CoC Server](0016-peripheral-l2cap-coc-server.md) - **Proposed** - 2026-11-25
- [ADR 0017: Expose Android's Answers for Scan Filtering, Connection Priority and Peripheral Disconnect](0017-expose-android-platform-answers.md) - **Proposed** - 2026-12-10
- [ADR 0018: Configurable GATT Operation Timeout on the Android and Apple Engines](0018-configurable-gatt-operation-timeout.md) - **Proposed** - 2026-12-05
- [ADR 0019: Let the GATT Server Hold a Central's Connection on Android](0019-hold-a-peripheral-session.md) - **Proposed** - 2027-01-01
