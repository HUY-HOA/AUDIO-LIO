# Security Policy — AUDIO-LIO

## Reporting vulnerabilities

Do not publish vulnerability details, credentials, personal data, or exploit instructions in public Issues or Discussions.

Submit reports privately through GitHub:
https://github.com/HUY-HOA/AUDIO-LIO/security/advisories/new

If private reporting is unavailable, enable it under **Settings → Code security and analysis → Private vulnerability reporting** before accepting sensitive reports. Include the affected version/commit, impact, and safe reproduction steps using synthetic data. Never attach live tokens, passwords, signing keys, private keys, webhook URLs, session cookies, or user data.

## Safe testing

- Test only systems and accounts that you own or are explicitly authorized to test.
- Do not access or export another user's data, disrupt service, perform destructive tests, or test third-party platforms outside the project's authorization.
- Redact credentials and personal data from logs and reproduction material.
- Give the maintainer time to validate and fix the issue before public disclosure.

## Credential and data handling

- Keep production credentials in encrypted platform secret stores, not in Git, app resources, source bundles, APKs, desktop packages, or logs.
- Treat all mobile and desktop client binaries as inspectable. Obfuscation raises analysis cost but does not make embedded secrets safe.
- Enforce authentication, ownership, permissions, device enrollment, and revocation on the server. Client-side checks are not an authorization boundary.
- Use separate least-privilege credentials for this project and its environments.
- If a secret is exposed, revoke or rotate it immediately. Removing it from the latest commit does not erase it from Git history.

## Response

The maintainer will assess scope and impact, restrict affected access where necessary, rotate exposed credentials, prepare a fix, and coordinate disclosure. Security controls reduce risk but cannot guarantee that the project is vulnerability-free.


## Previous public exposure

This repository has been public. Changing it to private restricts future access but cannot revoke clones already downloaded or copies made outside GitHub. Treat any credential that was ever exposed in Git history as compromised and rotate it.
