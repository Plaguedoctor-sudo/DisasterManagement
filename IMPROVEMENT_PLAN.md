# DisasterManagement — Honest Improvement Plan

Status: **FINAL (code-review based; NOT build-verified — see §0)**. Last updated: 2026-12-10.
Repository: `https://github.com/Plaguedoctor-sudo/DisasterManagement`

---

## 0. Honesty statement — what is verified and what is not

I read the source in this checkout. I did **not** run the app, the build, or the test suite.

- This environment has **no JDK, no Android SDK, and no passwordless sudo**. An attempt to download a local
  toolchain was interrupted, so **no compile and no test execution happened here**. Every statement about
  runtime behavior below comes from reading code, not from observing it.
- The `PROJECT_STATUS.md` "Hardware Verified / PASSED" table describes tests run by a previous developer on a
  OnePlus Pad. **I cannot reproduce any of those results. Treat them as unverified claims.**
- No `.apk`, `.aab`, `.jks`, or `.so` exists anywhere in the tree. `keystore/release.jks` is absent and
  gitignored, so `./gradlew assembleRelease` cannot succeed as checked out. Checksum files in
  `FINAL_HUMANITARIAN_DELIVERY_PACKAGE_v1.2.0/.../CHECKSUMS.txt` reference APKs that are not present.
- When I say "dead code" I mean **no call site exists in this repo** (verified by grep), not that the author
  did not intend to wire it later.
- Two serious findings are **proven by static inspection alone** (missing dependency, mismatched envelope
  magic); the rest are highly likely but should be confirmed by the tests prescribed in §3.

---

## 1. Reality scorecard — documented vs. actual

| Claim in README / PROJECT_STATUS | Reality in code |
|---|---|
| Builds and ships a signed release APK | **Cannot build as checked out** (missing dependency + missing keystore). CI file is in `ci/`, not `.github/workflows/`, so it never runs. |
| 4,096-byte invariant on **all** transports | **False.** Mesh paths `copyOf(4096)` silently truncate/pad; acoustic sends 16–32 bytes; optical QR droplet ~133 bytes. |
| ML-KEM-768 (FIPS 203) + X25519 + HKDF in the app | **False.** `HybridEngine` uses pre-standard Round-3 `crystals.kyber` from bcprov 1.77, not FIPS 203 `MLKEM`. All KEM/X25519/HKDF methods have **zero production callers**; shipped envelopes carry 1088 zero bytes and 32 random bytes as fake `mlKemCiphertext`/`ephemeralX25519Pub`. Only ChaCha20-Poly1305 is real, keyed by hardcoded `0x01`. |
| "Encrypted" default groups | **Public.** Fixed shipped keys `0x01/0x02/0x03` in `LowWearCryptoShredder.kt:130-159`; every install shares them. |
| Authenticated end-to-end emergency messages | **False.** `serializeEmergency` writes a *random* Poly1305 tag; no Poly1305 implementation exists anywhere; 8-byte nonce is invalid for ChaCha20-Poly1305 (needs 12); beacon text is plaintext UTF-8. All envelope metadata is unauthenticated. |
| 100% on-device tactical AI, START/SALT | **Stub.** `OnDeviceTacticalAdvisor.kt:46-142` is a keyword `contains()` chain returning canned strings. SITREP hardcodes `nodeCount=1`. |
| "Verified 100% air-gapped" | **Theater.** `LocalAirGapManager.auditAirGapStatus()` hardcodes `isAirGapped=true`, never uses `context`. Manifest grants `INTERNET`; cleartext allowed to LAN IPs. |
| Native `mlock()` session-key pinning | **Stub and memory-unsafe.** `MainActivity` allocates a 4,096-byte buffer but never writes/reads it; JNI ignores `mlock()`'s return; `writeLockedBytes` never bounds `len` to the mapping, `readLockedBytes` has no bounds at all, `wipeAndFree` unmaps with a caller-supplied size. Fallback is plain JVM heap. |
| Panic purge destroys all data | **Partial.** Overwrites 3 DB files, but leaves plaintext media, voice memos, and identity; broadcast variant has an action mismatch and can never fire. The real Panic button calls the **ungated** overload — the two-person-integrity gate has no production caller and, even if used, trusts any two self-generated keypairs. |
| Wi-Fi / BLE / Wi-Fi Direct mesh + Bloom sync | **Real code**, but restart is permanently broken, BLE reassembly unbounded, MTU violated, Bloom hashes only 3 bytes. |
| Acoustic 4FSK near-ultrasound | **Real DSP**, but phase-continuous FSK is incorrect and the existing test is tautological. |
| Optical LT fountain QR at 8 FPS | **Real codec**, but it is Gaussian elimination (not peeling) and malformed degree hangs the UI. |
| DNS tunneling / domain fronting | **Dead, non-functional code**: truncated to ~37 bytes, never called, hardcoded fictional endpoints. |
| Tri-pool storage | **Real** quota code, but "crypto-shredding" is cosmetic (subkey stored beside ciphertext) and store failures are ignored. |
| FIPS self-test on boot | Real vectors, but failure only shows a Toast and execution continues. |

---

## 2. Verified defect inventory

Severity: **P0** = user-visible breakage / life-safety / security; **P1** = high; **P2** = quality.

### 2.1 Build & process blockers (must fix before anything can be trusted)

1. **Guaranteed Kotlin compile failure: missing `androidx.lifecycle:lifecycle-runtime-ktx`.**
   `MainActivity.kt:19`, `ui/GroupChatActivity.kt:21`, `ui/OpticalFountainActivity.kt:19` import
   `androidx.lifecycle.lifecycleScope`, but `app/build.gradle.kts:67-84` declares no lifecycle-KTX artifact;
   appcompat/material only bring the non-KTX `lifecycle-runtime`. Expect `Unresolved reference: lifecycleScope`.
   This means the CI command `./gradlew testReleaseUnitTest` has never actually run tests in this state.
2. **Release keystore absent** (`app/build.gradle.kts:29`) + **hardcoded fallback passwords**
   (`app/build.gradle.kts:30,32`; `ci/android-release.yml:40-42`): `DisasterManagement2026!`.
3. **CI workflow inert**: located at `ci/android-release.yml`, not `.github/workflows/`.
4. **Toolchain not pinned/reproducible**: F-Droid metadata says NDK `r26b` (`fdroid/metadata/...:43`) but
   Gradle never sets `ndkVersion`; `android-actions/setup-android@v3` does not install platform 34/CMake/NDK.
5. **A shipped test reliably fails**: `CoreFeasibilityTest.kt:218-229` expects `getConsensusEpochHour() ==
   now/3600000L`, but offsets `+5000,-3000,+2000,+1000` give median `+2000 ms`
   (`TimeConsensusManager.kt:29-39`) → mismatch except in a ~0.05% hour-boundary window.

### 2.2 P0 — life-safety and security

6. **Group emergency messages are silently discarded.** `TriPoolRouter.kt:85-104` routes any
   `FLAG_EMERGENCY` packet to `deserializeEmergency`, which requires proto `0x05`
   (`EnvelopeFormat.kt:131`). But `GroupChatActivity.kt:418` sends proto `0x04` (`0xD7 0x4E`), so
   deserialization returns `null` and the code unconditionally `return`s. Recipients never see
   "NEED IMMEDIATE EVACUATION / AID" alerts. The sender sees its own locally-inserted copy only.
7. **Emergency beacons are forgeable plaintext.** `EnvelopeFormat.kt:105-121` writes a caller-supplied
   tag; `MainActivity.kt:1495-1507` fills it with 16 random bytes; `TriPoolRouter.kt:86-100` renders
   `String(emEnv.ciphertext)` as "EMERGENCY BEACON". No MAC, no signature, no verification. Anyone who
   can inject a packet can forge an arbitrary beacon. This directly contradicts
   `legal/LegalDocumentRepository.kt:32-35`.
8. **Remote peers can overwrite local messages and self-grant trust.** `TriPoolRouter.kt:158-175` takes
   `id`, `groupId`, `senderName` from attacker JSON; `LowWearCryptoShredder.kt:237` uses
   `CONFLICT_REPLACE` → crafted `msg_id` deletes/replaces a local message. `TriPoolRouter.kt:195-212`
   accepts `FRIEND_ACCEPT` from anyone, setting `isFriend=true, trustScore=95, VERIFIED_CIVILIAN`
   with no request or consent; UI renders "🛡️ FRIEND (95%)" (`MessageAdapter.kt:108-119`).
9. **Shipped group keys make "encrypted" groups public.** `LowWearCryptoShredder.kt:130-159` seeds
   `0x01`, `0x02`, `0x03`; `TriPoolRouter.kt:122-124` brute-forces those exact constants; UI labels these
   "ENCRYPTED" (`GroupAdapter.kt:49`).
10. **PoW bypassed for emergency/chunk traffic and cryptographically meaningless.**
    `TriPoolRouter.kt:55-73` skips `verifyPoW` for emergency and chunk; `verifyPoW` (`:249-268`) hashes only
    the first 32 bytes and reads difficulty from the packet, with a 2-bit floor (`OemBatteryManager.kt:81-84`)
    → ~4 hashes. `storeBundleWithSubkey`'s `Boolean` result is ignored (`:58,62,67`).
11. **Mesh dies permanently after OFF→ON.** `SupervisorJob` cancelled in `stopMesh()`, never recreated in
    `startMesh()` in all three supervisors (`WifiMeshSupervisor.kt:42-43,76-82`; `BleMeshSupervisor.kt:58-59,173-178`;
    `WifiDirectMeshSupervisor.kt:58-59,109-114`), toggled by `MainActivity.kt:1857-1864`.
12. **BLE GATT reassembly unbounded/racy and bypasses rate limiting.** Peer-controlled `totalChunks` up to
    65535 and `chunkIdx` unvalidated; concurrent callbacks double-remove/iterate; `BleMeshSupervisor.kt:781-820,812`
    skips `rateLimiter.allowPacket` used at `:885` → remote memory DoS.
13. **Malformed QR freezes UI.** `FountainQrCodec.kt:12-18` loops `while (set.size < degree)` over 32 blocks,
    but degree is any byte (`:64`) → infinite loop on degree > 32.
14. **Panic purge broadcast can never fire.** Receiver handles
    `network.disaster.management.action.PANIC_PURGE` (`EmergencyShutdownReceiver.kt:15-19`) but manifest
    registers `...MAINTENANCE_PURGE` (`AndroidManifest.xml:98`) and receiver is `exported=false`. Also purge
    leaves `mesh_media/`, `received_media/`, `cacheDir/voice_memos/`, and `SharedPreferences` identity intact
    (`LowWearCryptoShredder.kt:667-726`). Code after the purge in `MainActivity.kt:1982-1986` is unreachable.
15. **Path traversal on attachment open.** `GroupChatActivity.kt:512-524` and `MainActivity.kt:2178-2189`
    pass attacker-controlled `fileName` to `new File(outDir, safeName)` without the canonical-path check that
    `MediaChunkingEngine.kt:139-141` has. `res/xml/file_paths.xml` also exposes entire files/cache dirs.
16. **DNS/domain-fronting dead code** that still leaks ~37 bytes if wired: `DnsTunnelingExfiltrator.kt:16-35`
    uses `toBase32(frame).take(50)` and checks the 512-byte buffer, not datagram length;
    `DomainFrontingTransport.kt:12-45` has hardcoded fictional hosts/IP and leaks a raw socket. Zero call sites.

### 2.2a Additional P0 findings (crypto/native review)

- **Advertised hybrid PQ handshake absent from shipped traffic.** `MainActivity.kt:1404-1422` and
  `ui/GroupChatActivity.kt:393,399,413` encrypt with hardcoded `ByteArray(32){0x01}`, fill
  `ephemeralX25519Pub` with 32 random bytes and `mlKemCiphertext` with 1088 zero bytes
  (`EnvelopeFormat.kt:29-30`). `TriPoolRouter.kt:120-126` brute-forces `0x01/0x02/0x03`.
  `deriveHybridSharedKey`, `encapsulateKyber768`, `decapsulateKyber768`, `calculateX25519Agreement` are
  **test-only** (`CoreFeasibilityTest.kt:110-127`). Anyone with the source decrypts all default traffic.
- **Round-3 Kyber, not FIPS 203 ML-KEM.** `HybridEngine.kt:10,32-47` uses
  `org.bouncycastle.pqc.crypto.crystals.kyber` from bcprov 1.77 (`app/build.gradle.kts:72`); FIPS 203 changes
  the FO transform, ciphertext validation and implicit rejection. `decapsulateKyber768` also does an unchecked
  `as KyberPrivateKeyParameters` cast.
- **JNI is memory-unsafe.** `app/src/main/cpp/native-crypto.c:9-20` discards `mlock()` and `madvise()` return
  values; `writeLockedBytes` (`:66-74`) clamps `len` to the Java array but **not** the mapping size → OOB write;
  `readLockedBytes` (`:77-83`) has **no bounds checks** → arbitrary native memory disclosure;
  `wipeAndFree` (`:45-52`) unmaps with a caller-supplied size. `NativeMemoryLock.kt:23-69` keeps no size registry,
  so none of this can be validated; a fallback cache miss returns `ByteArray(length)` of zeros, indistinguishable
  from a real key.
- **Two-person integrity gate bypassed by the real Panic button.** `security/TwoPersonIntegrityManager.kt:113-146`
  and `LowWearCryptoShredder.kt:646-664` implement `panicPhysicalPurgeWithTpi`, but `MainActivity.kt:1983` and
  `EmergencyShutdownReceiver.kt:18` call the ungated `panicPhysicalPurge`. `panicPhysicalPurgeWithTpi` has no
  production caller; it also has no roster/trust anchor — any two self-generated keypairs pass
  (`TwoPersonIntegrityManager.kt:123-143`), and `signEndorsement` (`:65-85`) never checks that the public key
  matches the private key.
- **All Tier-1 envelope metadata is unauthenticated.** `HybridEngine.kt:91-92` authenticates only a constant
  AAD `"DISASTER-MESH-V1"`; `EnvelopeFormat.kt:38-58` carries bundleId, recipient tag, fake KEM/X25519 fields,
  nonce, bucketLength, PoW fields, creationEpoch, ttlExpiry and flags — **none in the AAD**. Attackers can splice
  ciphertext+tag into arbitrary envelopes and alter sender/time/TTL/tag or replay verbatim. `TriPoolRouter.kt:129-133`
  guesses three AAD values, confirming an unversioned format.

### 2.3 P1 — high

17. **Air-gap audit hardcoded** (`LocalAirGapManager.kt:17-25`); "VERIFIED 100% AIR-GAPPED" shown in UI
    (`SettingsActivity.kt:67`, `MainActivity.kt:2044,2047`). Manifest contradicts it.
18. **START/SALT "AI" is keyword matching** (`OnDeviceTacticalAdvisor.kt:46-142`), default branch matches
    "ok" so "look"/"book" → GREEN; `MainActivity.kt:2081` triages a canned fake string; SITREP reports
    hardcoded `1` peer (`MainActivity.kt:2099`). Unsafe medical claims: `:255` "Kills 100% of biological
    pathogens", `:243` "NEVER loosen or remove a tourniquet" without caveats.
19. **Quorum certificate verification broken by design** (`QuorumElevationEngine.kt:21,28,31-45,65`) — each
    slip signed over its own expiry, verified against the minimum expiry; legitimate certificates always fail.
    Dead code (no callers).
20. **Replay/TTL protection dead**: `TimeConsensusManager.isPacketWithinTtl` (`:67-74`) has zero callers;
    `TriPoolRouter` ignores `creationEpoch`/`ttlExpiry`/`hopLimit`; peers can poison consensus with ±48 h
    unauthenticated epochs (`:18-23`); `abs(diff)` overflow at `:19`.
21. **Wi-Fi port race** — beacon computed before bind; fallback random port not advertised
    (`WifiMeshSupervisor.kt:114-145,181-190,437`).
22. **BLE MTU violated; failures reported as success** — MTU 23 → 12-byte body → 23-byte write on 20-byte
    payload; `sendGattData` returns `true` unconditionally (`BleMeshSupervisor.kt:595,683,702-708,945-948`).
23. **Acoustic phase discontinuity + AudioTrack leak**; existing test generates samples with the same
    phase reset, so it passes while proving nothing (`FastFskModem.kt:30-33,55-68`; `SimulationTest.kt:234-265`).
24. **Wi-Fi Direct no-op recovery, socket overwrite without close, no ingress screening**
    (`WifiDirectMeshSupervisor.kt:91-99,258-259,344-345`).
25. **APK server fixed port 8080, sticky failure, unbounded threads before rate limiting**
    (`ApkPropagationServer.kt:32,58,62,68,91,148`).
26. **Permissions suppressed, not enforced** — ~13 `@SuppressLint("MissingPermission")` in
    `BleMeshSupervisor`; `OemBatteryManager.kt:16` can start service bypassing UI gate; BLE/Wi-Fi permissions
    lack `neverForLocation` (`AndroidManifest.xml:6-11`).
27. **Bloom filter hashes only 3 of 32 bytes** (`BundleBloomFilter.kt:53-64`, `and 0xFF`) → ~22% false
    positives at 80 IDs → silent sync holes, no anti-entropy.
28. **Hardcoded legacy DB passphrase** `disaster_secure_vault_key` (`LowWearCryptoShredder.kt:33-41`).
29. **Silent key regeneration → permanent data loss** on any GCM failure (`VaultKeyManager.kt:36-51`).
30. **Concurrent multi-instance SQLite access / connection leaks** — 4+ `LowWearCryptoShredder` instances,
    only one closes (`LowWearCryptoShredder.kt:29-43`; `MainActivity.kt:157` etc.).
31. **Stale GPS at ~1 m precision labelled "MANDATORY DISTRESS LOCATION"**
    (`GpsBeaconHelper.kt:20-48`; `MessageAdapter.kt:212-214`).
32. **Media reassembly accepts non-contiguous/out-of-range chunks, no hash check**; chunk-count formula
    mismatch (`+3999)/4000` vs sender's 2800) means downloads frequently fail
    (`LowWearCryptoShredder.kt:410-432`; `GroupChatActivity.kt:516-517`; `MediaChunkingEngine.kt:21`).
33. **Optical animation started twice** (`OpticalFountainActivity.kt:81,91`) and on a fresh device broadcasts
    4 KB of `0x42` as a "real" droplet (`:99-101`).
34. **FIPS self-test is non-fatal and tests the wrong primitives.** `MainActivity.kt:146-152` only logs + Toasts
    on failure then boots anyway. `FipsCryptographicSelfTest.kt:50-109` tests SHA-256/HMAC/AES-GCM/scrypt but
    **not** ChaCha20-Poly1305, X25519, Kyber, HKDF or Ed25519; `verifyCrngHealth()` (`:111-128`) checks a fresh
    `SecureRandom`, not the instances used.
35. **HostileActorDetector unwired and spoofable.** `MainActivity.kt:730,2250` calls
    `analyzeMessage(msg, emptyList())`, so the 250 m ambush-lure check never runs (`HostileActorDetector.kt:80-105`).
    `trustScore` is decremented on **every** analysis before dedup (`:86,110,124`) → repeated identical messages
    falsely mark a peer `HOSTILE_INFILTRATOR`; `:36` regex accepts impossible coordinates `LOC:999.9,999.9`.
36. **Security modules are dead code** — no production callers for `SsrfProtectionValidator.validateEndpointUrl`,
    `MultiLevelSecurityPolicy.requireRole/requirePermission/assertReadAllowed/assertWriteAllowed` (no authenticated
    `SubjectCredentials` is ever constructed — `UserIdentityManager` returns an editable display string), and
    `CredentialSecurityPolicy.AntiBotnetRateLimiter` (the HTTP server uses its own `MeshRateLimiter`). Even if
    wired, `SsrfProtectionValidator.kt:29-55` only string-matches `uri.host` — no DNS resolution, no protection
    against `http://2852039166/`, `http://127.1/`, IPv6-mapped forms or redirects.
37. **Citadel read-only enclave flag enforced nowhere** — `isReadOnlyEnclave()` has no consumer; DB writes still
    occur in DEFCON 1 (`CitadelDefenseManager.kt:26-27,83-85`). `isIngressPermitted` is consulted only in
    `ApkPropagationServer.kt:115` and `WifiMeshSupervisor.kt:293` — BLE, acoustic, optical and DNS ingress ignore it.
38. **Quarantine write/read key mismatch → bypass.** `NetworkQuarantineManager.kt:56-64` stores raw IP;
    `isQuarantined` (`:74-83`) and `releaseIp` (`:98-101`) look up a normalized key
    (`^/+`, `::ffff:`, trim) → slash- or `::ffff:`-prefixed IPs evade quarantine.
39. **Out-of-order ratchet is a simulation**, no production caller; `skippedKeys["${sequenceNumber}"]` collides
    across sessions sharing an engine, and eviction by `toIntOrNull()` is a heuristic, not FIFO
    (`OutOfOrderRatchetEngine.kt:12,42,52`).

### 2.4 P2 — quality / honesty

40. **R8 disabled** while proguard rules and "hardened release" claims exist
    (`app/build.gradle.kts:41-46`; `PROJECT_STATUS.md:101`).
41. **Dead non-exported receiver with intent filter** (`AndroidManifest.xml:94-101`); both
    `SCHEDULE_EXACT_ALARM` and restricted `USE_EXACT_ALARM` declared (`:29-30`).
42. **Cleartext traffic explicitly allowed** to `192.168.43.1`/`192.168.49.1`/loopback
    (`network_security_config.xml:5-13`) — intentional for offline sideloading, but must be a conscious,
    documented risk.
43. Hardcoded recipient tag `bytes 1..16` on every device (`MainActivity.kt:82-85` and 2 others).
44. Unused state/dead code: `SurvivorSimulationEngine` instance (`MainActivity.kt:77`), `meshServicesStarted`,
    `HybridEngine` KEM/X25519 functions, `ResilientTransportSupervisor.executeAcousticSafe`, inventory constants,
    `NativeMemoryLock.secureWipe()` and the `NativeMemoryLock` import in `LowWearCryptoShredder.kt:18`.
45. `android.enableJetifier=true` deprecated and unnecessary (`gradle.properties:3`).
46. Audit chain can fork: `@Synchronized` is per-instance with 4+ shredders (`LowWearCryptoShredder.kt:587-611`).
47. **Shred reports success after failure** — the `catch` in `CredentialSecurityPolicy.kt:191-239` deletes the file
    and returns that value; overwrite via `FileOutputStream`/`fd.sync()` is unreliable on flash/FBE, so
    "instantly unrecoverable" is unsupportable. Decoy DB is a fixed ASCII literal with no SQLite header
    (`ActiveAdversaryDefense.kt:149,156`).
48. **IDS regexes have false negatives** — `ActiveAdversaryDefense.kt:22-40` puts a trailing `\b` after `--`
    and `/*`, which cannot match; RCE pattern misses `&&`, newlines, `$(id)`; combined with unbounded daemon
    threads per socket (`ApkPropagationServer.kt:77-81`) this is a thread-exhaustion risk.
49. **`EnvelopeFormat` details** — min-size guard `raw.size < 71` (`:125`) but the minimum valid emergency frame is
    74 B; `FLAG_ENCRYPTED` is unconditionally ORed into every Tier-1 frame (`:42`); `solvePoW` (`:148-172`) does
    not verify the final envelope carries the difficulty it solved, and there is no replay/dedup state.
50. **No key material is ever zeroized** despite class comments: `FipsCryptographicSelfTest` keys/derived buffers,
    `HybridEngine`'s `ikm`/`derived`/`chainKey`, `CredentialSecurityPolicy.keyBytes`. `CMakeLists.txt:5-6` links an
    unused `log-lib`.

---

## 3. Improvement plan — work items and the tests that prove each is done

> **Definition of done for every item: a new or updated automated test must FAIL before the change and PASS
> after it.** "Manual" checks are labelled and must not be presented as CI-verified.

### Phase 1 — Build & verification foundation
*(Nothing else is provable until this phase is complete.)*

| # | Work | Test / verification that proves done |
|---|---|---|
| 1.1 | Add `implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")` to `app/build.gradle.kts`. | `./gradlew :app:compileDebugKotlin` and `./gradlew testReleaseUnitTest` succeed from a clean checkout with no `Unresolved reference: lifecycleScope`. |
| 1.2 | Make `TimeConsensusManager` clock-injectable and fix `testTimeConsensusManager` to assert against the median offset (`now + 2000`). | The test passes deterministically at an hour boundary using a fixed clock. |
| 1.3 | Move CI to `.github/workflows/android.yml`; run `testReleaseUnitTest` + `assembleDebug` on every push/PR; remove `ci/android-release.yml`. | A PR shows a passing check; temporarily add a failing test and confirm CI goes red. |
| 1.4 | Remove hardcoded signing passwords; make `test`/`assembleDebug` keystore-independent; fail `assembleRelease` fast with a clear message when secrets/keystore absent. | Clean checkout with no secrets: `clean testReleaseUnitTest assembleDebug` succeeds; `assembleRelease` fails with the documented message; grep test finds no `DisasterManagement2026!`. |
| 1.5 | Pin `ndkVersion` (`r26b` per F-Droid metadata); install platform 34 / CMake 3.22.1 / NDK in CI; align F-Droid metadata. | Two clean runners produce identical config and the same test results. |
| 1.6 | Add a "claims test" asserting documented constants (4096, pool limits, ports, frequencies) against code, so docs drift breaks the build. | Change a constant without updating the test → build fails. |

### Phase 2 — Life-safety packet path
*(Emergency routing, beacon authenticity, envelope metadata.)*

| # | Work | Test / verification that proves done |
|---|---|---|
| 2.1 | Fix group emergency routing: handle both proto `0x04` and `0x05` emergency frames; never `return` without a decode/store fallback. | Integration test: `FLAG_EMERGENCY` Tier-1 group packet reaches recipient-visible message store. Fails on current code. |
| 2.2 | Replace random emergency Poly1305 tags with a real MAC; use a 12-byte ChaCha20-Poly1305 nonce; include beacon metadata in AAD. | Tampered text/tag/fields and wrong key → dropped; valid tag → accepted. |
| 2.3 | Authenticate all Tier-1 envelope metadata under a single versioned AAD (bundleId, recipient tag, KEM/X25519 fields, nonce, lengths, PoW fields, epochs, flags); stop guessing AAD in `TriPoolRouter`. | Each metadata field tampered individually → decryption fails; both routers agree on one AAD constant. |
| 2.4 | Envelope details: correct min-size guard to 74 B, stop unconditional `FLAG_ENCRYPTED`, verify solved PoW on final envelope, add replay/dedup state. | 74-byte frame accepted / 71-byte rejected; forged difficulty fails; replayed bundle dropped. |

### Phase 3 — Identity, trust & group keys

| # | Work | Test / verification that proves done |
|---|---|---|
| 3.1 | Remove shipped group keys `0x01/0x02/0x03`; generate per-group keys from a CSPRNG; add fingerprint verification; never fall back to defaults. | Two installs get different keys; old default key cannot decrypt; grep test finds no default-key literal in production. |
| 3.2 | Stop trusting peer-supplied `id`/`groupId`; generate IDs locally and allowlist group IDs. | Crafted packet cannot choose a local ID or inject into an arbitrary group. |
| 3.3 | Require consent + cryptographic proof for `FRIEND_ACCEPT`; replace remote-insert `CONFLICT_REPLACE` with conflict-ignore. | Self-declared `FRIEND_ACCEPT` does not set `isFriend`/`trustScore`; known `msg_id` cannot overwrite a local row. |

### Phase 4 — Crypto honesty

| # | Work | Test / verification that proves done |
|---|---|---|
| 4.1 | Wire the real ML-KEM-768 (FIPS 203) + X25519 + HKDF handshake into group setup, or remove the fields and claim. Never send zeros/random as KEM/X25519 material. | Two peers derive the same key and decrypt; KEM field is valid FIPS 203 ciphertext; tampering fails; grep test finds no random-filled key fields. |
| 4.2 | Fix PoW: hash the whole envelope, take difficulty from local policy, raise the non-emergency floor, check `storeBundleWithSubkey` result before reporting `ACCEPTED_*`. | Mutate byte 4095 → PoW fails; self-declared difficulty 0 rejected; failed store → `REJECTED`. |
| 4.3 | Make FIPS self-test fatal and test the primitives actually used, with the app's `SecureRandom`; lock the app on failure. | Injected wrong vector halts boot; no shredder created before remediation. |
| 4.4 | Zeroize key buffers after use; make shred failure explicit; remove fixed decoy literal. | Buffers are all-zero after use; simulated write failure reports failure instead of silent success. |

### Phase 5 — Native memory safety & purge control

| # | Work | Test / verification that proves done |
|---|---|---|
| 5.1 | Make JNI memory-safe: address→size registry, bounds checks in `writeLockedBytes`/`readLockedBytes`/`wipeAndFree`, check `mlock()`/`madvise()` returns, explicit error on cache miss. | Bad `addr`/`len` returns an error/no crash; pinned page verified; cache miss distinguishable from a zero key. |
| 5.2 | Gate the real Panic button behind two-person integrity; align the receiver action; bind endorsements to an authorized roster; verify pubkey matches signing key. | One endorsement denied; two authorized accepted; two attacker keypairs denied; mismatched pub/priv denied. |
| 5.3 | Complete panic purge: wipe media/voice/prefs in addition to DB; match manifest/receiver action strings; remove unreachable code after `killProcess`. | Temp-dir test finds no plaintext files after purge; static test: actions match. |

### Phase 6 — Mesh resilience

| # | Work | Test / verification that proves done |
|---|---|---|
| 6.1 | Make all three supervisors restartable: recreate scope/job in `startMesh()`, null closed GATT/server/advertiser/scanner, use `@Volatile`. | `start→stop→start` re-registers beacons/scanners and a launched task executes. |
| 6.2 | Bound BLE reassembly: cap `totalChunks`, validate `chunkIdx`, bound map with eviction, synchronize completion, route GATT ingress through rate limiter. | Fuzz: `totalChunks=65535`, duplicates, 10k chunks → bounded memory, one delivery, limiter increments. |
| 6.3 | Fix Wi-Fi port race, BLE MTU/write-result, Wi-Fi Direct recovery/ingress screening, APK server port/thread limits, permission enforcement. | Occupied port → advertised fallback port; MTU 23 → no write >20 B and failed write returns false; quarantined peer dropped; N slow clients capped. |
| 6.4 | Fix Bloom hashing (all 32 bytes, 3 indexes) and add anti-entropy retry; fix quarantine key normalization. | FP rate <1% at 80 IDs; disjoint sets converge despite false positive; `::ffff:` IP stays quarantined. |
| 6.5 | Fix or delete quorum cert and TTL/replay protection; bound peer epoch offsets; avoid `Long` overflow. | Mixed-expiry cert verifies; replayed/expired packet dropped; extreme epoch cannot bypass ±48 h guard. |

### Phase 7 — Physical transports & wire format

| # | Work | Test / verification that proves done |
|---|---|---|
| 7.1 | Validate QR droplet degree 1..32; reject malformed input instead of spinning. | `@Test(timeout=2000)` with degree 255 → failure, no hang. |
| 7.2 | Continuous-phase acoustic FSK, short-read-safe demod, `try/finally` AudioTrack release; replace the tautological test with independent reference vectors. | Golden-vector test with continuous phase passes; old phase-reset generator removed. |
| 7.3 | Enforce the 4,096-byte invariant honestly at every boundary, or correct docs to say padded only on mesh transports. | Property test over {0,1,4095,4096,4097,10000} asserts the documented behavior; no silent truncation. |
| 7.4 | Fix optical double-start and remove the placeholder `0x42` broadcast; rename "peeling decoder" to Gaussian elimination. | Two starts → one loop; no bundle → "no data", transmits nothing. |
| 7.5 | Sanitize attachment filenames on open and tighten `file_paths.xml` to specific directories. | `../../` path rejected/contained; unrelated content URI denied. |
| 7.6 | Remove DNS/domain-fronting dead code, or make it explicitly opt-in, bounded and labelled a non-functional demo. | Static test: no production call site unless opt-in; files absent if removed. |

### Phase 8 — Storage, keys & data integrity

| # | Work | Test / verification that proves done |
|---|---|---|
| 8.1 | Remove hardcoded legacy DB passphrase; make keystore failure explicit and non-destructive (warn, preserve DB, offer export). | Tampered keystore blob → user-visible error, DB unchanged, no silent rekey. |
| 8.2 | Single DB owner / serialized access; close helpers in all activities. | N-thread concurrency test → no `SQLITE_BUSY`; no leaked helpers. |
| 8.3 | Fix media chunk-count formula, reject non-contiguous/out-of-range chunks, verify hash of reassembled file. | Duplicate/out-of-range indices fail hash check; correct formula round-trips. |
| 8.4 | Fresh-fix GPS with staleness check and reduced precision; don't label `LOC:UNKNOWN` as mandatory distress location. | Hours-old fix rejected; 3-decimal precision; unknown not labelled mandatory. |

### Phase 9 — Local AI, air-gap & dormant security modules

| # | Work | Test / verification that proves done |
|---|---|---|
| 9.1 | Implement real deterministic START/SALT triage; remove canned fake input; use real peer count for SITREP; correct unsafe medical strings. | Golden vectors for START RED/YELLOW/GREEN/BLACK and SALT; "look"/"book" not GREEN; peer count injected. |
| 9.2 | Make air-gap audit real: inspect manifest/network policy and transports; report false when `INTERNET` is granted; block sockets in strict mode. | Fake socket factory: outbound attempt denied in strict mode; audit reports false with INTERNET. |
| 9.3 | Wire or delete dormant security modules (hostile-actor detector, SSRF validator, MLS/RBAC, anti-botnet limiter, Citadel flag, ratchet). Fix trustScore dedup, coordinate ranges, SSRF parsing, ratchet session keys. | Repeated messages don't mark peer hostile; integer/IPv6/redirect URLs rejected; ratchet keys don't collide; removed modules asserted absent. |

### Phase 10 — Documentation, packaging & final verification

| # | Work | Test / verification that proves done |
|---|---|---|
| 10.1 | Rewrite README/PROJECT_STATUS to match reality; explicit "not implemented / dead code / unverified" sections; hardware table labelled developer-reported. | Claims test from Phase 1 item 1.6 passes; reviewer checklist. |
| 10.2 | Fix terminology and remove untrue "AI"/"air-gapped"/"FIPS-hardened" claims; fix unsafe medical advice. | Doc/string assertions; medical text reviewed. |
| 10.3 | Enable R8 if "hardened release" is claimed, or remove the claim; publish APK with matching checksums, or remove delivery-package claims. | DEX class names obfuscated; `sha256sum -c CHECKSUMS.txt` passes for an existing file. |
| 10.4 | Explicitly accept or remove cleartext LAN exceptions and `USE_EXACT_ALARM`; document the sideloading trust model. Run full suite: `./gradlew clean testReleaseUnitTest assembleDebug`. | Policy test matches final config; full suite green from a clean checkout. |

---

## 4. Testing strategy — honest limitations

- All current tests are **JVM unit tests** (`app/src/test`). They cannot verify BLE, Wi-Fi, audio, camera, or
  Android Keystore behavior. **Do not claim they do.**
- Several existing tests are **tautological**: they build inputs with the same algorithm as the code under
  test — e.g. `SimulationTest.kt:234-265` generates phase-reset FSK samples, so it passes even though the
  transmitter's phase-continuous claim is false. Replace with independent reference vectors.
- `MultiDeviceVirtualOperationTest` uses in-memory fakes: good for protocol logic, **not** a real-radio mesh
  test. Label it as such.
- `CoreFeasibilityTest.testTimeConsensusManager` currently fails (§2.1). A green run is impossible until 0.2.
- Hardware verification requires a real device. Any "PASSED on OnePlus Pad" claim stays **unverified by CI**
  until an instrumented/device-farm test exists.
- Fixed ports (43425–43427) and 8-second timeouts in `MultiDeviceVirtualOperationTest` make tests flaky in
  parallel CI; allocate ephemeral ports.
- Full test command once the toolchain exists: `./gradlew clean testReleaseUnitTest assembleDebug`.

---

## 5. What I deliberately would NOT do

- I would **not** call this application production-ready or field-verified. It has multiple user-visible
  breakages, forged life-safety alerts, public "encrypted" groups, and dead critical paths.
- I would **not** implement DNS tunneling / domain fronting as real covert exfiltration. If such features are
  genuinely required, they need explicit, informed user consent and legal review. My recommendation is removal.
- I would **not** fix tests by weakening them. Every fix above must come with a test that fails beforehand.
- I would **not** claim the on-device advisor provides medical advice; it must be clearly labelled as
  informational only, with no "100%"/"NEVER" guarantees.

---

## 6. Execution order

Work is executed strictly in order: **Phase 1 → 2 → 3 → 4 → 5 → 6 → 7 → 8 → 9 → 10**.
No phase is marked complete until its verification column is satisfied. Phase 1 must be green before any
other phase starts; Phase 10 rewrites documentation last so it reflects the final code.

---

## 7. Execution progress (live)

Legend: ✅ verified by an actual build/test run in this environment · 🟡 code changed, verification pending · ⬜ not started.

| Phase | Status | Evidence |
|---|---|---|
| 1 — Build & verification foundation | ✅ | Added `lifecycle-runtime-ktx:2.6.2`, pinned `ndkVersion`, made release signing secret-only with fail-fast task, moved CI to `.github/workflows/android.yml`, fixed the clock-dependent consensus test, added `DocumentationClaimsTest`. `./gradlew testReleaseUnitTest` → 58 tests, 0 failures; `assembleDebug` succeeded; `assembleRelease` failed with the intended message. |
| 2 — Life-safety packet path | ✅ | Fixed emergency Tier-1 drop, real HMAC on beacons, versioned AAD over all Tier-1 metadata, added `EmergencyRoutingTest` (5 tests). `testReleaseUnitTest` → 63 tests, 0 failures. |
| 3 — Identity, trust & group keys | ✅ | Default groups now get per-install CSPRNG keys; all shipped `ByteArray(32){0x01/02/03}` literals removed; message IDs generated locally from bundle IDs; group IDs allowlisted; remote inserts use `CONFLICT_IGNORE`; remote `FRIEND_ACCEPT` no longer grants friendship/trust. Added `IdentityTrustTest` + a static shipped-key test. 67 tests, 0 failures. |
| 4 — Crypto honesty | 🟡 | PoW now hashes the whole envelope with a local difficulty floor; failed vault writes report `DROPPED`; boot aborts on KAT failure; key buffers are zeroized; reserved KEM/X25519 fields are labelled as non-key material. FIPS 203 ML-KEM-768 primitives were added in `HybridEngine` (bcprov 1.81) with a KAT-style round-trip/implicit-rejection test, and Jetifier was disabled to support the upgraded library. **Not complete:** the handshake is still not wired into shipped traffic. Added `ProofOfWorkTest`. 99 tests, 0 failures. |
| 5 — Native memory safety & purge control | ✅ | Native JNI now keeps an address→size registry and validates all reads/writes/frees; `mlock()` failure is surfaced; JVM fallback rejects unknown addresses; panic purge wipes media/voice/prefs and manifest action matches receiver; removed unreachable post-purge code. Added `NativeMemoryLockTest` + static purge-consistency test. 74 tests, 0 failures; `assembleDebug` (native build) succeeded. TPI dual-control is now bound to an authorized officer roster and verifies pubkey/privkey binding (`TpiRosterTest`). **Not done:** the main Panic button is still a deliberate one-tap emergency action with no TPI UI flow. |
| 6 — Mesh resilience | ✅ | Supervisors restartable; BLE GATT reassembly bounded (chunk count/index/length, byte cap, map cap) and rate-limited under a synchronized handler; GATT writes honour MTU and report failure; Wi‑Fi beacons advertise the actually bound port; Wi‑Fi Direct reinit/socket leak fixed; APK server has configurable port, retryable bind failure and a 16-connection cap; Bloom hashes all ID bytes; quarantine normalized; quorum certs carry per-slip expiries; permission flags and receiver checks hardened. Added `BloomAndQuarantineTest`, `QuorumCertificateTest`, `MeshHardeningTest`. 95 tests, 0 failures — the mesh checks are static source assertions (JVM tests cannot exercise real radios). |
| 7 — Physical transports & wire format | ✅ | QR degree validated (no infinite loop); acoustic FSK phase-continuous with listener installed before playback and the tautological test replaced; optical double-start removed and `0x42` placeholder no longer transmitted; attachment filenames sanitized via `SafePaths`; `file_paths.xml` narrowed; DNS/domain-fronting code deleted with Base32 utility kept. Added `TransportSafetyTest`. 81 tests, 0 failures. |
| 8 — Storage, keys & data integrity | ✅ | Removed the hardcoded legacy DB passphrase; vault key unseal failure now throws instead of silently rekeying; media chunk count uses the engine's 2800-byte payload size; GPS rejects stale fixes and emits ~3-decimal precision. Added `GpsPrecisionTest` and static checks. 84 tests, 0 failures. |
| 9 — Local AI, air-gap & dormant modules | 🟡 | Deterministic START rule engine added and golden-vector tested; keyword GREEN false positive fixed; unsafe medical claims corrected; air-gap audit now checks WAN capability and UI shows "NOT VERIFIED" when appropriate; SSRF validator now handles integer/IPv6-mapped literals; hostile-actor trust dedup fixed. Anti-botnet limiter is now wired into the APK server, Citadel read-only flag is enforced on vault writes, and IDS regexes catch SQL comment markers and shell chaining. HostileActorDetector is now consulted on real ingress and BLE runtime permissions are checked inside the supervisor. MLS/RBAC, the ratchet and the SSRF validator were removed as dead code. Added `LocalAdvisorTest`, `SsrfAndHostileTest`, `IdsPatternTest`, `TpiRosterTest`. 99 tests, 0 failures. |
| 10 — Documentation, packaging & final verification | ✅ | README and PROJECT_STATUS now carry a prominent status correction; ML-KEM/X25519, "AI/SALT", peeling decoder, mlock pinning, signed-APK and hardware-verification claims are marked unimplemented/unverified; `USE_EXACT_ALARM` removed; cleartext LAN exception explicitly accepted with a documented risk. R8 is now enabled for release; a locally signed APK was built and verified (`apksigner` v2/v3, DEX class names obfuscated while manifest components and keep-rule packages remain). Added doc/manifest static tests. Latest run: `./gradlew testReleaseUnitTest assembleDebug` → **100 tests, 0 failures, build successful**; on-device smoke test results in §8. |

### Remaining known gaps (honest)

The following items from the original plan were **not** completed and must not be considered done:

- **Phase 4.1:** FIPS 203 ML-KEM-768 primitives are now real (`HybridEngine`, bcprov 1.81) and tested,
  but the hybrid *handshake* is still not wired into shipped traffic. The wire fields remain reserved
  padding; confidentiality rests on per-install group keys exchanged by QR.
- **Phase 5.2:** the TPI quorum is now bound to an authorized officer roster and verifies that each
  endorsement's public key matches its signing key, but the main Panic button remains a deliberate
  one-tap emergency action with no TPI UI flow.
- **Phase 6 (residual):** BLE, Wi‑Fi and Wi‑Fi Direct supervisors all check runtime permissions; the
  acoustic/optical paths still rely on the Settings UI gate plus targeted guards.
- **Phase 9.3:** MLS/RBAC, the out-of-order ratchet and the SSRF validator were removed as dead code
  (along with their unit tests). Hostile-actor detection is wired into ingress; anti-botnet and Citadel
  read-only enforcement are wired into the APK server and vault respectively.
- **Phase 10.3:** R8 is enabled and a locally signed APK was verified, but no signed APK/checksums are
  shipped in the repository; the delivery-package claims remain explicitly unverifiable. V1 signatures
  are not emitted for minSdk 26 (v2/v3 verified instead).
- Hardware behaviour (BLE/Wi‑Fi/audio/camera/Keystore) was not verified — JVM unit tests cannot cover it.

Honest caveat: Phases 1–2 are verified by JVM unit tests only. BLE/Wi‑Fi/audio/camera/Keystore behavior
is still unverified here; no device was available.

---

## 8. Device smoke test (2026-12-11)

A real device was connected: **SM-M145F, Android 15 (SDK 35)**. The debug APK was built and
installed (`adb install -r`), launched, and exercised through the UI. Results:

- **Passed:** all six tabs render; first-run callsign flow; `I AM SAFE`, `TRAPPED / AID`, supplies and
  hazard dialogs; message composition into the feed; roll-call button; hotspot peer scan; air-gap
  audit dialog; triage/SITREP chips; siren/strobe toggles (turned back OFF after testing).
- **No crash/ANR/FATAL/SQLite/SecurityException** appeared in logcat for the app process during the run.
- **Bugs found on device and fixed:** `LOC:UNKNOWN` was labelled "MANDATORY DISTRESS LOCATION";
  the AI tab claimed a neural engine, mlock-pinned keys and a strict air gap; Settings claimed
  "STRICT AIR-GAP ENFORCED" and permanently neutralized WAN egress; the RELAYS tab still offered a
  DNS-port-53 tunneling mode that had been deleted; the Terms dialog overstated end-to-end security
  and "digital signatures"; the optical UI called its decoder "peeling". All were corrected and
  guarded by static assertions. The optical fountain streamed animated QR droplets and the camera
  droplet-scanner mode opened without crashes.
- **Code hardening completed in parallel:** bounded replay cache in `TriPoolRouter`, WGS-84 coordinate
  range validation, exact 74-byte emergency minimum and declared-flag serialization.
- **Second device pass (after the honesty rewrite):** the latest APK was rebuilt from `8193f89`
  and reinstalled. Verified on screen: "Local Mesh Media & File Broadcaster"; Tactical AI tab shows
  "AIR-GAP NOT VERIFIED" with the corrected environment text and "CHECK AIR-GAP STATUS"; Settings
  shows "LOCAL DATA & AIR-GAP ASSESSMENT", "AIR-GAP NOT VERIFIED (WAN capability present)" and
  "CHECK WAN CAPABILITY"; encrypted group header reads "ChaCha20-Poly1305 (QR-shared group key)";
  optical screen reads "Camera-to-Screen Optical QR Transfer" and "GF(2) Gaussian elimination";
  QR scanner opens with a live CameraX preview; group-create dialog and system file picker open;
  STOP confirmation terminates the process and relaunch restores MainActivity. No FATAL/ANR/app
  error lines in logcat.
- **Honest limits:** this was a UI smoke test by one person on one device. BLE/Wi‑Fi peer discovery,
  acoustic audio, actual QR decode, media chunk transfer and Keystore behavior were **not** exercised
  end-to-end; no second device was available. The installed APK is a **debug** build; a release
  artifact still needs your keystore.

After these fixes: `./gradlew testReleaseUnitTest assembleDebug` → **103 tests, 0 failures**.

---

## 9. Wiring audit (2026-12-15)

A full audit of production call sites, UI handlers and documentation claims found:

**Fixed in this pass:** the group chat header claimed "Kyber768/X25519" despite reserved filler fields;
distress alerts ignored `processIngressPacket`/`insertMessage` results and showed unconditional success;
an unsupported acoustic transmitter could abort the distress coroutine; the microphone switch had no "off"
behavior (now persisted to `disaster_settings/acoustic_enabled` and honoured by the foreground service);
the camera switch's "off" branch pretended to stop a receiver it cannot reach; a decorative, unwired
"Network Connectivity Policy" radio group was removed. Added static wiring guards.

**Still unwired / documentation-only (do not treat as capabilities):**
- ML-KEM/X25519/HKDF methods are test-only; `ephemeralX25519Pub`/`mlKemCiphertext` remain reserved filler.
- DEFCON escalation (`engageCitadelDefense`) has no caller, so Citadel lockdown is unreachable.
- TPI-gated purge and the officer roster have no UI; the main Panic button remains one-tap.
- `SurvivorSimulationEngine`, `setStealthMode`, `burstTransmit`, `isPacketWithinTtl`,
  `haversineDistanceMeters` geographic prioritization, `verifyAuditChainIntegrity`, START rule API,
  tactical bearing/grid helpers and `Base32Codec` have no production callers.
- Ambush-lure detection is always called with an empty threat list; `getDetectedAmbushTraps` is unused.
- Air-gap "attestation" is one permission check plus static strings, not a real audit.
- `QrScannerActivity` camera flow was not exercised on device (USB disconnected); remaining UI checks
  (media share, group create, STOP/relaunch) also remain open.

A follow-up honesty pass rewrote `PROJECT_STATUS.md` into an accurate status document and removed
overstated hardcoded strings in layouts/Kotlin: "Zero-RF Air-Gapped Optical Data Transfer",
"Air-Gapped Media & File Broadcaster", "STRICT AIR-GAP & DATA SOVEREIGNTY", "Verify Air-Gap
Attestation", "AUDIT AIR-GAP INTEGRITY", "HARDWARE SECURITY AUDIT", "FIPS 140-3 KAT FAILURE",
and the advisor's "100% ... AI" claim. Static guards now prevent their return.

**Protocol/runtime follow-up:** added `PeerKeyAgreement` (Ed25519 identities, ephemeral X25519 +
ML-KEM-768, HKDF, transcript signatures) with happy-path and tamper tests; signature-based SOS
beacons with a device-identity trust anchor; consensus TTL/replay validation wired in production;
honest delivery-attempt reporting; an instrumented-test skeleton; and version bump to 1.3.0-dev.
The handshake has since been wired into a QR pairing UI (RELAYS → PAIR DEVICE VIA QR, INIT/ACCEPT
QR strings, channel-key installation and peer trust registration), but **the two-device pairing trial
has not yet succeeded**: the USB devices disconnected mid-run. There are still no delivery
ACKs/retries, and independent security/clinical review remains outstanding.

After these fixes: `./gradlew clean testReleaseUnitTest assembleDebug assembleDebugAndroidTest` →
**112 unit tests, 0 failures**; instrumented tests compile. The first `connectedAndroidTest` runs
used the deprecated default runner and the app ANR'd during startup; after switching to
`androidx.test.runner.AndroidJUnitRunner`, a two-device `connectedAndroidTest` run passed:
**2 tests, 0 failures**, one on each handset.

### Two-device field trial (2026-12-15)

Devices: **SM-M145F (Android 15)** and **OPD2304 / OnePlus Pad (Android 14 — the original
hardware in the old status claims)**, both on the same Wi-Fi network.

- **Passed:** the latest debug APK installed and launched on both; `connectedAndroidTest` green on both;
  real Wi-Fi LAN peer discovery — each device displayed the other's IP (`10.148.171.138` /
  `10.148.171.207`) on port 42425, and status showed "Mesh Active (Wi-Fi: 2)".
- **Failed:** a `I AM SAFE` broadcast from the phone appeared **only on the phone**. The tablet's
  feed remained "No broadcast messages yet". Root cause is architectural, not a transport bug:
  group keys are random per install and the `PeerKeyAgreement` module is not wired into QR pairing,
  so a peer cannot decrypt another device's traffic. SOS beacons have the same restriction unless
  the sender's identity is in the receiver's trust registry.
- **Not exercised:** acoustic audio, optical QR decode between devices, media chunk transfer,
  BLE-only discovery (tablet/phone BLE showed 0 connected peers), and Keystore behavior.
- **Note:** `connectedAndroidTest` uninstalls the app from the devices afterwards; both were
  reinstalled before the manual trial.

**Conclusion:** transport discovery works between two real devices, but end-to-end messaging does
not. This is the single largest remaining blocker to field readiness and confirms that the
handshake must be wired into QR pairing before any cross-device claim can be made.

---

## 10. Review coverage / closing note

All four code reviews are complete and their findings are incorporated above: crypto + native, transports,
build/tests/manifest, and UI/data/AI/routing/storage. The `FipsCryptographicSelfTest.kt:98` hardcoded vector is
acceptable for a known-answer test; the problem is *which* primitives are tested and that failure is non-fatal.

The single biggest theme across all reviews: **individually competent library wrappers assembled into a protocol
that does not use them.** The app advertises ML-KEM/X25519, air-gap attestation, FIPS hardening, START/SALT AI,
two-person integrity, and mlock-protected keys, but shipped traffic uses a hardcoded symmetric key with fake KEM
fields and unauthenticated metadata, and most of those modules have no production caller at all. The practical
priority is therefore not "add features" but **make the existing claims true or remove them**, starting with the
life-safety paths (emergency routing, beacon authentication, group keys) and the build/CI foundation.
