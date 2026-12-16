# DisasterManagement: Honest Project Status

> **Status correction (2026-12-10, updated 2026-12-15).** The original checklist and the
> "Hardware Verified / PASSED" table from the previous developer described design intent and
> observations on one device. They were **not reproduced** in CI or in this checkout. A full code
> audit found that several advertised capabilities were stubs, dead code, or plain fiction.
> The verified state below supersedes the old document. Evidence is in `IMPROVEMENT_PLAN.md`.

---

## 1. What is actually implemented and reachable

Verified by reading the code and by JVM tests — **not** by device-level functional testing:

- SQLCipher vault with a Hardware-KeyStore-sealed passphrase; tri-pool quotas (50/250/200 MB)
  with FIFO eviction.
- Tier-1 envelope encryption with ChaCha20-Poly1305. Group keys are generated per install and
  shared by QR. There is **no** automated key negotiation between devices.
- HMAC-authenticated emergency beacons and a versioned AAD covering Tier-1 metadata. Forged
  beacons and tampered metadata are rejected in unit tests.
- Wi-Fi LAN, BLE GATT/L2CAP/RFCOMM, Wi-Fi Direct, acoustic 4FSK and optical LT QR transports
  exist as code. Their on-device behavior is **unverified** here.
- Bounds-safe native JNI locked-memory API; the app does not actually store keys in it.
- Deterministic START triage rules and offline field manuals; no model inference, no SALT.
- R8-enabled release builds with external signing secrets; v2/v3 signatures verified locally
  with a temporary test keystore. No APK is shipped in this repository.

A hybrid peer key-agreement module with Ed25519 identities, transcript-bound X25519 + ML-KEM-768
and HKDF (`PeerKeyAgreement`) is now exposed through a QR pairing UI: the derived channel key is
installed into the public broadcast group and the peer identity is added to the trust anchor.
**This has not yet passed a two-device field trial.** Emergency beacons carry an Ed25519 identity
signature; TTL/replay validation is wired into ingress; transport reporting distinguishes
"attempted" from "delivered"; an instrumented smoke test exists under `app/src/androidTest` with
the AndroidX runner. Version is `1.3.0-dev` (versionCode 4).

**Test status:** `./gradlew clean testReleaseUnitTest assembleDebug assembleDebugAndroidTest` →
**112 unit tests, 0 failures**; instrumented tests compile. An earlier run with the deprecated
default test runner hit an app-startup ANR; after switching to `AndroidJUnitRunner` the device
disconnected before a final `connectedAndroidTest` run, so instrumented execution remains
**unverified**.

---

## 2. What the old document claimed but the code does not do

| Old claim | Reality |
|---|---|
| ML-KEM-768 + X25519 + HKDF hybrid handshake protects traffic | Methods exist in `HybridEngine` (FIPS 203 primitives, BouncyCastle 1.81) but have **no production callers**. Envelopes carry random/zeros in the reserved key fields. |
| Strict 4,096-byte invariant across all transports | Only Tier-1 envelopes are 4,096 bytes. Optical droplets are 128-byte payloads; acoustic frames are arbitrary. |
| "AI" START/SALT engine | Deterministic START rules only; no SALT, no inference. |
| Peeling decoder / Robust Soliton distribution | GF(2) Gaussian elimination; fixed probability table, not Robust Soliton. |
| `mlock()` pins session keys | JNI API is real but unused for key material. |
| 100% air-gapped / WAN egress permanently neutralized | `INTERNET` permission present; cleartext HTTP allowed to LAN gateways; air-gap "audit" is one permission check plus static strings. DNS tunneling/domain fronting were deleted. |
| FIPS 140-3 validated | Local known-answer tests only, not FIPS validation. |
| Two-person integrity gates panic purge | Roster/endorsement verification exists but has no UI; the panic button is one-tap. |
| DEFCON 1 Citadel lockdown | `engageCitadelDefense()` has no caller; the flag is never raised. |
| Consensus TTL replay protection | `isPacketWithinTtl()` has no production caller; only bundle-ID replay is bounded. |
| Geographic mesh prioritization | `haversineDistanceMeters()` has no caller. |
| Survivor simulation / radio silence / 100 ms LPI burst | Classes and methods exist but are never invoked in production. |
| Ambush-lure detection | Always called with an empty threat list. |
| Signed universal APK with checksums | No APK or matching checksum file exists in the repo. |
| Hardware verified / PASSED | Unverifiable claims by the previous developer; no device farm or instrumented tests. |

---

## 3. Remaining work requiring a decision

- Wire the existing `PeerKeyAgreement` module into QR pairing: identity bundle exchange, initiation,
  acceptance and per-peer key storage. A protocol module alone does not protect traffic.
- Implement delivery acknowledgements and retry; the current report says "delivery unconfirmed".
- Obtain an independent security review and a clinical review of the offline medical text.
- Run two-device field trials (no second handset was available here). Publish a signed release only
  with the project owner's keystore.
- Provide a TPI UI flow (officer roster + two endorsements) if the one-tap purge should be gated.
- Decide whether to wire DEFCON escalation, TTL enforcement, stealth/LPI and simulation features —
  or remove them and their tests.
- Publish a signed APK only with the project owner's real release keystore.
- Add instrumented/device tests for BLE, Wi-Fi, acoustic, camera and Keystore behaviour.

---

## 4. Build and release

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk   # platform 34, build-tools 34, CMake 3.22.1, NDK 26.3.11579264
./gradlew clean testReleaseUnitTest
./gradlew assembleDebug
```

Release signing is externalized:

```bash
export RELEASE_STORE_FILE=/path/to/release.jks
export RELEASE_STORE_PASSWORD=...
export RELEASE_KEY_ALIAS=...
export RELEASE_KEY_PASSWORD=...
./gradlew assembleRelease
```

`assembleRelease` fails fast when signing material is absent. It uses APK Signature Scheme v2/v3
(v1 is not emitted for `minSdk = 26`). R8 is enabled for release.

CI: `.github/workflows/android.yml` runs tests and `assembleDebug` on every push/PR.

---

## 5. Documentation map

- `README.md` — brutally honest front page.
- `IMPROVEMENT_PLAN.md` — 10-phase audit, fixes, tests, device smoke test and wiring audit.
- `HOW_TO_USE.md`, `DISPATCH_COMMUNICATIONS.md`, `FDROID_SUBMISSION.md` — operator/packaging
  material from the original project; unverified.
