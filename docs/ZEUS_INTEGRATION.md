# ZEUS integration

This branch keeps the Hiddify sing-box core, Android VPN service, and existing Riverpod connection lifecycle. ZEUS activation, authenticated server sync, and smart server selection will integrate through Hiddify's profile and proxy repositories.

## Planned flow

1. Redeem a one-time activation code through the MirzaBot backend.
2. Bind the code atomically to the first device and issue a revocable bearer token.
3. Store the token in Android Keystore-backed secure storage.
4. Fetch only the authenticated user's active services on app launch/resume.
5. Reconcile returned subscription profiles using Hiddify's existing profile repository.
6. Use Hiddify URL-test support to measure latency and select a healthy low-latency route.
7. Connect through Hiddify's existing connection notifier and sing-box core.

## Security

Production API endpoints must use HTTPS. Never embed panel credentials or database secrets in the APK. The backend must enforce one-time activation in a database transaction, rate-limit redemption, and return only user-owned services. Device identifiers are not hardware attestation.

## Status

This is an integration plan only. The live MirzaBot schema and payment/provisioning flow must be inspected before implementing the API adapter. No production API endpoint or APK is configured by this document.
