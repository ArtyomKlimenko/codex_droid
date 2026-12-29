# Connect away from home

[По-русски](REMOTE.md) · [PC setup](SETUP.md) · [Security](../SECURITY.md)

Use Codex Droid 1.3.0 or newer on both devices for the new commands and address switching. Version 1.2.0 accepts a private IPv4 address with `--host`. Upgrade before switching an existing installation to keep its pairing and drafts. Use **More → Check for updates** on Android.

Keep the PC awake and signed in to Codex CLI. Run the bridge as the same Linux user, in the same project and with the same `CODEX_DROID_HOME` if you set one. Finish active tasks before stopping the old bridge. Leave the identity and pairing intact.

## Tailscale

1. Install Tailscale on [Linux](https://tailscale.com/docs/install/linux) and [Android](https://tailscale.com/docs/install/android). Connect both devices to the same tailnet and allow the phone to reach the PC port.
2. Run `codex-droid --tailscale` in your project directory. The bridge checks the [Tailscale client](https://tailscale.com/docs/reference/tailscale-cli) and uses this PC's address. Startup stops if there is no active Tailscale IPv4. For a first pairing with 1.2.0 you can pass the private address manually with `codex-droid --host "$(tailscale ip -4)"`.
3. On Android use the address printed by the bridge, for example `100.91.12.34:18765`. Keep Tailscale connected at home and on mobile data. Other private networks also work with `--host` and an appropriate private IPv4.

## Your own VPS

Use this option if you control a Linux VPS and prefer to connect directly from the phone without running a VPN there. The VPS forwards encrypted bytes. HTTPS terminates on your PC. The relay can observe network addresses, timing and traffic volume. A public TCP listener can attract unrelated connections and denial-of-service traffic. Restrict its sources where possible. Prefer private networking when you can.

```text
Android → VPS 19443/TCP → VPS 127.0.0.1:19765 → SSH → PC 127.0.0.1:18765 → Codex
```

These example ports are independent of any existing services. Leave the PC and home router closed to inbound internet traffic. Keep port 19765 on VPS loopback only. Keep the PC identity, TLS keys, chat data and pairing codes off the VPS.

### On the VPS

1. Use a dedicated SSH login and key for this connection. Limit it to remote forwarding on `127.0.0.1:19765` using [OpenSSH restrictions](https://man.openbsd.org/sshd_config) such as `AllowTcpForwarding remote`, `PermitListen 127.0.0.1:19765` and `GatewayPorts no`. Keep administration access separate.
2. Copy the [socket](relay/codex-droid-relay.socket) and [service](relay/codex-droid-relay.service) templates. Replace the documentation address `192.0.2.10` in `ListenStream` with the correct interface address on your VPS. Check the path to [systemd-socket-proxyd](https://www.freedesktop.org/software/systemd/man/latest/systemd-socket-proxyd.html). Select unused ports and allow the selected public TCP port through the VPS firewall. This input needs raw TCP pass-through with no HTTP proxy or TLS termination.
3. Check for any existing units with these names. From the directory containing the reviewed files on the VPS run the following.

   ```bash
   systemd-analyze verify codex-droid-relay.socket codex-droid-relay.service
   sudo install -m 0644 codex-droid-relay.socket codex-droid-relay.service /etc/systemd/system/
   sudo systemctl daemon-reload
   sudo systemctl enable --now codex-droid-relay.socket
   ```

### On the PC

Define a dedicated `droid-vps` alias in `~/.ssh/config` with the correct host, user and identity. Verify the SSH host key through a trusted channel on first use. The bridge requires a known SSH host key and noninteractive authentication. Replace the example hostname with your VPS's DNS name with an A record or its public IPv4.

```bash
codex-droid --relay droid.example.org:19443 --ssh droid-vps
```

By default the bridge binds only to PC loopback, starts a [reverse SSH forward](https://man.openbsd.org/ssh) and retries if the connection drops. Repeat the command to resume this mode. Change the VPS loopback port with `--forward-port` and the PC port with `--port`. Omit `--ssh` if you already manage a dedicated TCP tunnel. Ctrl+C stops the foreground process. To retire the public entry, close the VPS firewall rule and run these commands on the VPS.

```bash
sudo systemctl disable --now codex-droid-relay.socket
sudo systemctl stop codex-droid-relay.service
```

### Keep your Wi-Fi address

To keep an existing local route, add `--also-lan 192.168.1.5` to the relay command with your private PC IPv4. Keep the original PC port and profile. If the private IP is unavailable at startup the bridge warns and continues serving the VPS. Restart the bridge once the address is available to enable the additional listener.

Use `codex-droid check --lan` for the private path. For a first pairing through that address, use `codex-droid pair --lan` for the matching fingerprint and code. The certificates have different fingerprints but the same key. Switching an existing phone between these addresses is manual.

## Connect and verify

- **Already paired** — choose **More → Change PC address** on Android. Enter the address printed by the bridge. Include the full `https://` prefix and port for a relay, for example `https://droid.example.org:19443`. Tap **Verify and connect**. The app checks the same PC key and the existing credential before saving the address.
- **New installation** — enter the address and check all five groups of the fingerprint on both devices. Stop on any mismatch. When they match, enter the ten-digit code. Generate a fresh code with `codex-droid pair` in another PC terminal.
- **Test** — run `codex-droid check` in the same PC profile to verify the advertised TLS path from the computer. Turn off Wi-Fi on the phone, refresh the list and send a test message over mobile data. Check the reply. Turn Wi-Fi back on and refresh the chat again.
- **Troubleshooting** — check `tailscale status` for private networking. For SSH check host trust, login, forwarding permission, DNS and both VPS ports. If the certificate key differs, verify the PC and its state directory. For stalled transfers use **More → Data transfer** and try 64 KiB or 11 KiB chunks.

Treat the phone as access to your Codex account. Use `codex-droid unpair` on the PC if the phone is lost. Android updates use a separate path and work with the PC offline.
