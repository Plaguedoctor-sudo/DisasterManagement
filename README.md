# DisasterManagement

**Android off-grid mesh-communications prototype. Not a certified emergency system. Do not rely on it to keep anyone alive.**

This repository grew out of a project whose documentation claimed a much more capable and
verified system than the code actually implemented. This README describes what is **true today**,
after an audit and cleanup. For the evidence, see [`IMPROVEMENT_PLAN.md`](IMPROVEMENT_PLAN.md).

---

## Read this first

- This is a **prototype**, under active development. It is not field-tested, not certified, not
  audited by a security professional, and not a substitute for first responders, satellite
  messengers, or licensed radio equipment.
- The previous `PROJECT_STATUS.md` "hardware verified / PASSED" table is **an unverified claim
  from a previous developer on a OnePlus Pad**. None of it was reproduced here. Treat it as a
  historical note, not evidence.
- **No signed APK is shipped in this repository.** Checksum files in
  `FINAL_HUMANITARIAN_DELIVERY_PACKAGE_v1.2.0/` reference files that do not exist here.
- The old documentation advertised DNS tunneling, domain fronting, a post-quantum handshake,
  "100% air-gapped" operation, an "AI" triage engine and a peeling decoder. Several of those
  were stubs, dead code, or plain fiction. They are corrected below.

---

## What actually works in this codebase

Verified by reading the code and by JVM unit tests — **not** by running on a device:

- **Local vault** using SQLCipher with a Hardware-KeyStore-sealed passphrase; tri-pool quotas
  (50/250/200 MB) with FIFO eviction.
- **Message encryption** using ChaCha20-Poly1305 with a **per-install group key**. Group keys are
  generated randomly on install and shared by QR. They are **not** derived from a PQ handshake.
- **Authenticated emergency beacons**: HMAC-SHA256 tags are computed and verified. Before the fix,
  the "Poly1305 tag" field was random bytes that nobody checked, so anyone could forge an SOS.
- **Authenticated message metadata**: a versioned AAD now covers envelope fields. Before the fix,
  sender/time/TTL/tag could be altered without invalidating the ciphertext.
- **Mesh transports in code**: Wi-Fi LAN (UDP 42424 / TCP 42425), BLE GATT/L2CAP/RFCOMM, Wi-Fi
  Direct, acoustic 4FSK, and an optical LT QR fountain. They are real implementations, but their
  on-device behavior is **unverified** in this environment.
- **FIPS 203 ML-KEM-768 primitives** exist in `HybridEngine` (BouncyCastle 1.81) with round-trip
  and tamper-rejection tests. **They are not wired into shipped traffic.**
- **A hybrid peer key-agreement protocol** (`PeerKeyAgreement`) exists with Ed25519 device identities,
  ephemeral X25519 + ML-KEM-768, HKDF derivation and full transcript signatures; both peers derive
  the same key in tests and tampering is rejected. It is now exposed through a **QR pairing flow**
  (RELAYS → "PAIR DEVICE VIA QR"): INIT QR → ACCEPT QR → shared channel key installed into the
  public broadcast group and the peer identity added to the trust anchor. **Two-device verification
  of this flow is still pending.**
- **Signature-based SOS beacons** now carry an Ed25519 device-identity signature in addition to the
  group-key HMAC. Receivers accept a beacon only if the signature comes from a trusted identity or the
  HMAC from a paired group key. The identity is software-generated in app-private storage, not Keystore-bound.
- **Consensus TTL and bounded replay checks** are now wired in production ingress; expired packets are
  dropped in tests.
- **Transport reporting is honest:** the app reports which transports were attempted and how many live
  peers existed, explicitly labelled "delivery unconfirmed". There are still no delivery receipts.
- **Deterministic START triage rules** (respiration / perfusion / mental status / ambulatory),
  with golden-vector tests. No model, no inference, no SALT implementation.
- **99 JVM unit tests pass**; `assembleDebug` builds, including the native JNI library.

---

## What does NOT work / was not true

- **The hybrid handshake is newly wired, not yet field-verified.** Pairing now derives a shared
  channel key and installs it in the broadcast group. The legacy `ephemeralX25519Pub` and
  `mlKemCiphertext` fields in Tier‑1 envelopes are still **reserved padding**, not key material. The old claim of "ML-KEM-768 + X25519 + HKDF hybrid
  encryption" described code that only existed in tests.
- **No 4,096-byte invariant across all transports.** Tier‑1 envelopes are 4,096 bytes; acoustic
  bursts and optical QR droplets are not. `copyOf(4096)` truncates oversized frames and pads
  undersized ones — it does not enforce an invariant.
- **Not "100% air-gapped."** The manifest declares `INTERNET`, and cleartext HTTP is explicitly
  permitted to loopback and two hotspot gateway IP ranges for offline APK sideloading. The air-gap
  audit now reports "NOT VERIFIED" when WAN capability is present.
- **No DNS tunneling or domain fronting.** Those classes were deleted: they were never called,
  truncated ~99% of the packet, used hardcoded endpoints, and leaked sockets. There is no WAN
  egress feature in this app. A standalone Base32 codec remains as a utility.
- **No "AI" and no SALT triage.** The advisor is a deterministic rule engine plus keyword-based
  field-manual lookup. It is **informational only**, not medical advice. Some unsafe absolute
  claims in the old medical text were corrected; it still needs clinical review.
- **No peeling decoder.** The optical fountain decoder uses GF(2) Gaussian elimination.
- **No mlock-protected session keys.** The JNI `mlock` code is now bounds-safe, but the app allocates
  a buffer and never stores keys in it. A JVM heap fallback exists when the native library is absent.
- **Panic purge is one-tap and ungated.** It wipes the SQLCipher DB, media, voice memos and identity
  prefs, then kills the process. Two-person-integrity code now requires an authorized roster and
  binds endorsements to signing keys, but there is no UI flow to use it for the panic button.
- **"Crypto-shredding" is cosmetic.** The subkey sits in the same database as the ciphertext;
  overwriting 32 bytes does not provide durable destruction on flash storage.
- **No shipped signed APK, no reproducible distributed artifact.** Release signing is externalized
  to secrets; R8 is enabled and a local test build was verified, but nothing is published here.

---

## Remaining known gaps

- The QR pairing flow has not yet been verified end-to-end on two devices. Until that trial passes,
  do not assume cross-device messaging works; the previous two-device trial failed before this wiring
  was added.
- There are no delivery acknowledgements or retry logic. Failures are reported as "unconfirmed", not
  resolved. Two-device field trials, independent security review and clinical review of the medical
  text have not been performed and cannot be performed from this environment.
- TPI has no roster-provisioning UI and no endorsement-capture flow.
- Wi-Fi/BLE/audio/camera/Keystore behavior has no instrumented or device-based tests.
- R8 keep-rules are verified for a single local build only; dependency upgrades may break them.
- Medical guidance in the offline manual has not been clinically reviewed.

---

## Building and testing

Prerequisites: JDK 17, Android SDK 34, CMake 3.22.1, NDK 26.3.11579264.

```bash
git clone git@github.com:Plaguedoctor-sudo/DisasterManagement.git
cd DisasterManagement

./gradlew clean testReleaseUnitTest   # 99 JVM unit tests
./gradlew assembleDebug               # debug APK, no secrets needed
```

Release builds require external signing material:

```bash
export RELEASE_STORE_FILE=/path/to/release.jks
export RELEASE_STORE_PASSWORD=...
export RELEASE_KEY_ALIAS=...
export RELEASE_KEY_PASSWORD=...
./gradlew assembleRelease
```

`assembleRelease` fails fast with a clear message if these are absent. Signing uses APK Signature
Scheme v2/v3; v1 is not emitted for `minSdk = 26`. R8/minification is enabled for release.

CI runs tests and `assembleDebug` on every push/PR via `.github/workflows/android.yml`.

---

## Documentation map

- [`IMPROVEMENT_PLAN.md`](IMPROVEMENT_PLAN.md) — the 10-phase audit, every fix, and the test that
  proves it. Includes an explicit list of remaining gaps.
- [`PROJECT_STATUS.md`](PROJECT_STATUS.md) — historical developer status notes; read the correction
  banner at the top before believing anything in it.
- [`HOW_TO_USE.md`](HOW_TO_USE.md), [`DISPATCH_COMMUNICATIONS.md`](DISPATCH_COMMUNICATIONS.md),
  [`FDROID_SUBMISSION.md`](FDROID_SUBMISSION.md) — operator and packaging material; unverified.

---

## License

Apache License 2.0. See [`LICENSE`](LICENSE). No warranty, no fitness-for-purpose guarantee, and no
claim that this software is safe for emergency use.
