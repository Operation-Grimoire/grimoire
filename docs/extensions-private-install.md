# Private extension installation and loading

Grimoire installs and updates Android extensions inside its own app-private
storage by default (`PRIVATE` mode), loading them with the same parent-first
`PathClassLoader` used for system-installed extension APKs. Users can switch
back to the Android system package installer (`SYSTEM` mode) at any time in
**Settings › Browse**, and system-installed ("shared") extension APKs are
always discovered in both modes.

## Storage layout and Android 14+ DCL safety

Private extensions live under `filesDir/exts/`:

```text
filesDir/exts/
  <pkg>.ext                    Committed APK, mode r--r--r-- (read-only)
  <pkg>.json                   Sidecar receipt, rewritten atomically
  .staging/<pkg>-<uuid>.part   In-flight download; deleted on error and swept on startup
```

- **Read-only enforcement (Android 14+ Safer Dynamic Code Loading):**
  `PrivateExtensionStore` marks every staged file read-only (`setReadOnly()` and
  asserts `!canWrite()`) before atomically renaming it into `<pkg>.ext`.
  `ExtensionLoader` re-verifies read-only permissions and canonical containment
  inside `filesDir/exts/` before constructing a `PathClassLoader`, surfacing
  `ExtensionLoadFailure.INVALID_FILE` instead of letting ART throw
  `SecurityException`.
- **Parent-first class loading:** `ExtensionLoader` uses
  `PathClassLoader(apkPath, context.classLoader)`. Parent-first delegation is
  required so host API interfaces (`Source`, `SourceCookies`, `SourceBrowser`)
  resolve from the host process rather than the extension's bundled copies.
- **Backup exclusion:** Both `res/xml/backup_rules.xml` and
  `res/xml/data_extraction_rules.xml` are include-only allowlists covering only
  `database/.`, `file/covers/`, and `file/epub_covers/`, so `file/exts/` is
  never backed up or transferred (guarded by `BackupRulesTest` and
  `AndroidBackupRulesTest`; Android Lint rejects `<exclude>` rules outside
  included paths). Restored devices re-download extensions from configured
  repositories, preserving library rows because source IDs derive from package
  names.

## Verification and trust model

Because Android's package installer does not run during private installs,
`PrivateExtensionInstaller` and `ExtensionTrust` verify every archive before
commit (and before any dex code loads):

1. **Integrity:** Downloaded bytes must match the index entry's SHA-256 digest
   and stay within the 50 MiB size cap. Custom-repository entries without a
   `sha256` fall back to the Android system installer.
2. **Archive contract:** The APK must parse cleanly, match the index entry's
   `pkg` and `versionCode`, declare `grimoire.extension=true` and a non-blank
   `grimoire.extension.class`, declare `hasCode=true`, and contain no native
   libraries (`lib/**`).
3. **API compatibility:** `grimoire.extension.minApi` is validated against
   `BuildConfig.EXTENSIONS_API_VERSION` via `supportsExtensionApi` before
   commit.
4. **Signer verification:**
   - Unsigned archives are rejected.
   - Official repository (`Operation-Grimoire/grimoire-extensions`) installs
     must be signed by the pinned certificate SHA-256 in
     `BuildConfig.OFFICIAL_EXTENSION_SIGNER_SHA256`.
   - Optional `signerSha256` pins in the repository index are enforced when
     present.
   - Signer continuity is enforced against any already-installed shared Android
     app copy and any existing private copy (supporting APK Signature Scheme v3
     key rotation).
   - First-time private installs from custom (non-official) repositories use
     trust-on-first-use (TOFU) per package: Grimoire displays the repository
     name, package name, and signer fingerprint (first 8 bytes) for one-time
     confirmation; subsequent updates signed by the same key install silently.
5. **Anti-downgrade:** Installs with `versionCode` lower than the highest
   installed shared or private copy are rejected unless the extension is removed
   first.
6. **Load-time re-check:** On the first scan per process (and whenever a file's
   length, timestamp, or receipt changes), `ExtensionManager` re-parses each
   `.ext` file and verifies its signing certificates against the receipt and
   pinned official key (or TOFU store), keeping untrusted files unloaded
   (`ExtensionLoadFailure.UNTRUSTED`) but manageable.

### Security posture trade-off

In `PRIVATE` mode, users no longer see a system confirmation dialog per
extension and Google Play Protect no longer scans extension APKs. The
compensating controls are the pinned official signer, signer continuity, index
SHA-256 verification, per-package TOFU confirmation for custom repositories,
and read-only non-backed-up storage.

## Coexistence with system-installed APKs

`ExtensionManager` discovers both system-installed ("shared") APKs and private
`.ext` files and picks one winner per package (`selectExtensionCandidate`):

| Shared & private state | Winner | Behavior |
| --- | --- | --- |
| Only one copy | That copy | Normal load |
| Both, different signers | Shared | Private is flagged as a conflict and never loaded; UI offers removing either copy |
| Both, same signer, private newer | Private | Private takes over immediately; Extensions shows a non-blocking hint and banner to uninstall shadowed Android apps |
| Both, same signer, shared newer or equal | Shared | Shared wins (tie-breaker keeps `adb install` fixtures authoritative); stale private copy is deleted on scan |

Uninstalling a private-only extension deletes `<pkg>.ext` and `<pkg>.json`
immediately with no system UI. Uninstalling when both copies exist deletes the
private copy and launches `ACTION_UNINSTALL_PACKAGE` for the Android app copy.

## Play Store compliance note

Grimoire distributes directly from GitHub releases with an in-app updater.
Google Play's Device and Network Abuse policy prohibits downloading executable
code (`dex`) from sources other than Google Play. Private extension loading
is incompatible with a Google Play listing; if a Play flavor is ever introduced,
`PRIVATE` installation must be compiled out for that flavor.

## Rollout and rollback

- Switching **Settings › Browse › Install extensions inside Grimoire** off
  restores the Android system installer path immediately (with a FIFO queue so
  batch updates no longer drop prompts), while keeping already-installed private
  extensions discoverable.
- Rolling back to an older Grimoire build without private discovery leaves
  `filesDir/exts/` unused on disk; extensions appear as Available to reinstall
  and library rows remain intact because source IDs derive from package names.
