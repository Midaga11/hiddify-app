# ZEUS integration

This branch is based on Hiddify and retains its sing-box core, Android VPN service, profile repository, and connection lifecycle.

## Implemented in this branch

1. Android activation screen for one-time MirzaBot codes.
2. Activation request to `https://y6.sahoria.ir/api/zeus.php`.
3. Persistent random installation ID and bearer token encrypted with an AES-GCM key held by Android Keystore.
4. Authenticated service refresh on app launch and each foreground/resume.
5. Subscription profile upsert through Hiddify's existing `ProfileRepository.upsertRemote`; the first returned profile is activated only when no active profile exists.
6. Android application label and service/widget labels branded as ZEUS.

## Backend contract

The app sends `POST /api/zeus.php` with `action=redeem`, `activation_code`, and `device_id`. It refreshes with `GET /api/zeus.php?action=servers`, `Authorization: Bearer ...`, and `X-ZEUS-Device`.

The production API contract is documented in [ZEUS_API_CONTRACT.md](ZEUS_API_CONTRACT.md). The domain was supplied by the project owner. DNS, TLS, PHP deployment, database migration, and live API behavior still need to be verified on the VPS.

## Security and operational notes

- The Android app does not contain panel credentials or database secrets.
- The bearer token and installation ID are encrypted at rest using Android Keystore AES-GCM.
- Device binding is to a persistent app-installation ID, not hardware attestation. Clearing app data or reinstalling may require an administrator-assisted device reset.
- The backend should add rate limiting for failed activation attempts and operational monitoring before production rollout.
- A server profile is imported only when its API response includes a non-empty `subscription_url`.
- This branch has not yet been built or runtime-tested. No APK is being represented as ready.

## Remaining work

1. Build and analyze the Flutter/Android project with the repository's pinned Flutter and JDK versions.
2. Deploy the MirzaBot backend changes and run end-to-end activation and server-sync tests.
3. Finish the ZEUS-specific server list, latency-based Smart Connect behavior, and account/usage screen.
4. Verify VPN connect/disconnect and foreground/background behavior on a physical Android device.
