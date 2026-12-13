# TeslaDroid v2 (branch DroidTesla_v2)

Android apps on the Tesla screen, through the car's own browser. Rewritten from scratch (2.0.0-alphaN).
The phone makes a car-shaped virtual screen (privileged helper, started once over Wireless debugging),
shares its hotspot, and serves a page the car opens at `http://7.7.7.8.sslip.io:7777/`.

- Architecture: [docs/V2-architecture.md](docs/V2-architecture.md)
- Car test checklist: [docs/V1-test-checklist.md](docs/V1-test-checklist.md)
- Licence codes: `tools/license/tdlicense.py` (same format as 1.x: old codes keep working)

Build: `cd android && ./gradlew assembleRelease testDebugUnitTest`. Official builds need the private
release key (`android/keystore.properties` + `android/keystore/release.keystore`, never committed).
