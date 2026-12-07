# Security Policy

## Reporting a Vulnerability

If you discover a security vulnerability in **HomeLine** (Android or macOS), please report it **privately** rather than opening a public GitHub issue:

1. Use **GitHub Private Vulnerability Reporting** under **Security -> Advisories -> Report a vulnerability** in the `NexVolf/HomeLine` repository.
2. Include:
   - Affected platform (`Android` / `macOS`) and version (`Settings -> Version`)
   - Protocol layer or file involved (for example TCP signaling, UDP audio, overlay, or call recording)
   - Reproduction steps or proof of concept (with all personal IPs/device names removed)

## Security Design Notes

- HomeLine operates exclusively on trusted local WiFi networks without cloud servers or accounts.
- Never commit keystores (`*.jks`, `*.keystore`), Apple signing certificates (`*.p12`), `local.properties`, logs, or call recordings to git.
- Do not include real personal names, device hostnames, or WiFi IP logs in issues or pull requests.
