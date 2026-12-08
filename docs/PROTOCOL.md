# HomeLine Network Protocol Specification (v2 / v2.2)

HomeLine Android, macOS, and Windows use an identical, zero-internet LAN protocol over the active local WiFi or hotspot interface.

---

## 1. Discovery & Ports

| Channel | Transport | Port / Identifier | Purpose |
|---|---|---|---|
| mDNS / Bonjour | DNS-SD | `_homeline._tcp` (`domain = local.`) | Zero-config LAN service advertisement with TXT metadata |
| Discovery Broadcast | UDP | `45454` | Periodic JSON `HB` heartbeats on subnet broadcast + `255.255.255.255` |
| Call Control & Relay | TCP | `45455` | Newline-delimited JSON signaling (`\n` terminated) |
| Voice Media | UDP | Dynamically bound `localAudioPort` | Bidirectional single-socket RTP-free voice & RTCP-style RR frames |

- Discovery TXTs carry `uuid`, `name`, `port`, and `v=2` (or `v=1` compatibility).
- Audio packets set DSCP EF / IPv4 Traffic Class `0xB8`.

---

## 2. Signaling JSON Messages (`TCP 45455`, newline-delimited)

Every message includes `"t"` (type) and `"v"` (`1` or `2`).

### Identity & Discovery Helpers
- **`HELLO`** (`"v":2`): `{"t":"HELLO","v":2,"uuid":"<uuid>","name":"<name>","color":"#RRGGBB"}`
- **`PEERS`** (Gossip, `"hop"` `1..2`): `{"t":"PEERS","v":2,"hop":1,"list":[{"uuid","name","ips":[...],"port":45455,"ts":<epochMs>}]}`
- **`WHOAMI` / `IAM`**: Manual IP probe `{"t":"WHOAMI","v":2}` -> `{"t":"IAM","v":2,"uuid","name","port":45455}`
- **UDP Heartbeat (`45454`)**: `{"t":"HB","v":2,"uuid","name","port":45455,"ts":<ms>?,"rssi":<dBm>?,"color":"#RRGGBB"?}`

### 1:1 Call Setup & Keepalive
- **`INVITE`**: `{"t":"INVITE","v":2,"uuid":"<callerUuid>","name":"<callerName>","audioPort":<udpPort>,"callId":"<callId>","caps":{"codecs":["opus","pcm16"],"fec":true,"relay":true},"via":"<relayUuid>"?,"to":"<targetUuid>"?,"conf":"<confId>"?,"host":"<hostUuid>"?}`
- **`RINGING`**: `{"t":"RINGING","v":2,"callId":"<callId>"}`
- **`WAITING`**: `{"t":"WAITING","v":2,"callId":"<callId>"}`
- **`ACCEPT`**: `{"t":"ACCEPT","v":2,"callId":"<callId>","audioPort":<udpPort>,"caps":{...}}`
- **`REJECT` / `BUSY` / `END`**: `{"t":"REJECT"|"BUSY"|"END","v":2,"callId":"<callId>"}`
- **`HOLD` / `RESUME`**: `{"t":"HOLD"|"RESUME","v":2,"callId":"<callId>"}`
- **`PING` / `PONG`** (5 s interval, 15 s timeout): `{"t":"PING"|"PONG","v":2,"callId":"<callId>","ts":<senderMs>?}`

### v2.2 Recording & Conference Messages (`"v":2`)
- **`REC`**: `{"t":"REC","v":2,"callId":"<callId>","on":true|false}` — notifies connected peer(s) to show a visible Recording badge/banner.
- **`ADD`**: `{"t":"ADD","v":2,"callId":"<callId>","uuid":"<peerUuid>","name":"<peerName>"}` — host notifies existing leg(s) that a new participant is being invited (invite carries `"conf"` and `"host"`).
- **`CONF`**: `{"t":"CONF","v":2,"confId":"<confId>","members":[{"uuid","name"}]}` — host broadcasts active participant roster (max 4 total).
- **`LEAVE`**: `{"t":"LEAVE","v":2,"callId":"<callId>"}` — participant leaves conference cleanly without ending remaining legs.

---

## 3. Codec Negotiation & Conference Topology

- **Codec Selection**: Receiver picks the first caller-offered codec present in its local capability list (`opus` preferred, falling back to `pcm16` for v1 peers).
- **QR / Share URI**:
  - QR JSON: `{"app":"homeline","v":2,"uuid":"<uuid>","name":"<name>","ip":"<ipv4>","port":45455}`
  - Share URI: `homeline://peer?uuid=<uuid>&name=<encodedName>&ip=<ipv4>&port=45455` (receivers accept both `homeline://` and legacy `localcall://`).
- **Star-Topology Mix-Minus Conference**:
  - The host device initiates conference legs (`max 4` total: host + up to 3 remote peers).
  - Each participant sends audio only to the host; the host decodes each stream, sums all active voices, subtracts each leg's own voice (mix-minus), and encodes/transmits on the same bound UDP socket.

---

## 4. UDP Voice Media Packet Formats

- **v1 Legacy (`PCM16`, 644 bytes)**:
  - Bytes `0..3`: big-endian `uint32` sequence number `seq`
  - Bytes `4..643`: `640` bytes mono 16 kHz 16-bit LE PCM (`20 ms`)
- **v2 Adaptive Audio (`8-byte` header + payload)**:
  - Byte `0`: `0x02` (protocol version)
  - Byte `1`: codec byte (`0x00` = `PCM16`, `0x01` = `Opus`)
  - Bytes `2..5`: big-endian `uint32` `seq`
  - Bytes `6..7`: big-endian `uint16` `payloadLen`
  - Bytes `8 ..< 8+payloadLen`: primary Opus or PCM16 frame
  - Optional trailing **RED-lite** previous frame (`seq - 1`): `[2-byte big-endian uint16 redLen][redLen bytes payload]`
- **Receiver Report (`RR`, 8 bytes)**:
  - Byte `0`: `0x52` (`'R'`)
  - Byte `1`: `lossPercent` (`0..100`)
  - Bytes `2..3`: big-endian `uint16` `jitterMs`
  - Bytes `4..7`: big-endian `uint32` `highestSeqReceived`
