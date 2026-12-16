# Changelog

## 3.3.0

- Added support for openScale Provider API 4 while retaining Provider API 3 compatibility; Provider API 2 remains unsupported
- Improved recovery from stale and stalled S400 GATT connections
- Added passive Bluetooth diagnostics for investigating connection problems
- Improved peer transport recovery after repeated Bluetooth failures and advertising restarts
- Strengthened Bluetooth permission handling, GATT cleanup and peer pairing when permissions change
- Excluded ScaleLauncher app data from Android backup and device-to-device transfer
- Corrected status and interface text and resolved critical Android Lint errors
- Verified unit tests, GitHub CI, APK signing and practical measurement transfer to openScale and Health Connect

## 1.7.0

- Improved automatic peer visibility and transport recovery after Bluetooth interruptions
- Added controlled transport recovery after repeated failures of critical persistent messages
- Refreshed the adaptive launcher icon and added monochrome themed icon support
- Set English as the default Android language while retaining German localization
- Verified multi-device measurement routing and language and icon presentation

For the complete earlier release history, see the [German changelog](CHANGELOG.md).
