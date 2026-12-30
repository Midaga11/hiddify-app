# ZEUS API contract

The MirzaBot backend implementation lives in `Midaga11/mirzabot`.

## Base URL

Set the production origin at build time. Do not hard-code credentials or panel secrets in the Android app.

```bash
flutter build apk --release --dart-define=ZEUS_API_BASE_URL=https://y6.sahoria.ir
```

The production API base URL is `https://y6.sahoria.ir`.

The full endpoint is `https://y6.sahoria.ir/api/zeus.php`. HTTPS is required in production. The hostname was supplied by the project owner; TLS, DNS, and endpoint reachability still need to be verified on the VPS.

## Redeem a one-time activation code

`POST /api/zeus.php`

```json
{
  "action": "redeem",
  "activation_code": "ABCDEFGHIJ",
  "device_id": "a-persistent-random-device-installation-id"
}
```

Success returns a bearer token. The code is single-use, expires 48 hours after issuance, and the customer account is permanently bound to the first device installation ID that redeems a code. Store both the installation ID and bearer token in platform-protected storage. Never log the token or activation code.

## Refresh the customer's services

`GET /api/zeus.php?action=servers`

Headers:

- `Authorization: Bearer <access_token>`
- `X-ZEUS-Device: <same-device-installation-id>`

The response contains the customer's active service profiles, subscription URLs, traffic and expiry. The server verifies both the bearer token and the bound device before returning any service data.

## Important implementation notes

- The app must use the existing Hiddify profile repository and core; do not create a second VPN engine.
- Upsert each returned `subscription_url` through `ProfileRepository.upsertRemote`. Activate the selected/best profile through the existing active-profile and connection notifiers.
- The API token is scoped to the customer's MirzaBot account; no panel API credentials are sent to the app.
- A device ID is an installation identifier, not hardware attestation. Clearing app data or reinstalling may create a new identifier and require an administrator-assisted device reset workflow.
- The backend changes have been committed but still require deployment and live integration tests against the production database and panel.
