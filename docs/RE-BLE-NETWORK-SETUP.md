# Bluetooth network setup (QR `action=128`)

Notes from reading the bytecode of Carbit Ride 2.4 (`net.easyconn.easyride.wws`) for
interoperability with the WMoto Nexy 180, whose dash QR is `modelid=44002&action=128&ssid=kt_ap_…&bm=…`.

**Status: static analysis only.** Nothing here has been seen on the air or sent to a dash.

## Flow

1. `action` bit 128 selects the app's `TYPE_NET_BLE` connection type. `bm` is the dash's Bluetooth address.
2. The phone connects over BLE (GATT) and sends a handshake.
3. The phone asks the dash to set up a network. The dash replies with a status.
4. On "phone must build", the phone creates its own Wi-Fi (on Android 10+ with 5 GHz support, a
   Wi-Fi Direct group) and sends its details to the dash.
5. The dash joins that network.

The role of the QR's `ssid=kt_ap_…` / `pwd` in this flow was not found.

## Frame

| Offset | Content |
|---|---|
| 0 | `0x24` (`$`) |
| 1 | command |
| 2 | payload length + 4 (low byte) |
| 3 … | payload |
| n+3 | XOR of `0x24`, command, length byte and every payload byte |
| n+4 | `0x0A` |

Total length is payload + 5. Frames are split into MTU-sized writes; the next write waits for the
write callback (3 s timeout). The receiver restarts its buffer on a chunk beginning with `$`.

Payloads can be encoded by a table-based, base64-like transform (`vl/c`). A flag chosen when the
GATT characteristic is found turns it on. Which service turns it on is **not yet decoded**.

## Commands

| Command | Direction | Payload |
|---|---|---|
| `0x30` | phone → dash | handshake, JSON `PhoneInfo` (`phoneID`) |
| `0x30` / `0x58` / `0x59` | dash → phone | handshake reply: old (JSON) or new (fixed binary fields) |
| `0x50` | phone → dash | empty: "build network" request |
| `0x52` | dash → phone | build status, JSON |
| `0x52` | phone → dash | JSON `{"ssid","pwd","auth","mac","ip"}` (`ip` optional) |
| `0x54` | phone → dash | extended client info (phone name, network addresses); only for some replies |
| `0x60` | phone → dash | licence verification result |

Build status values: `0` succeeded, `1` phone must create the network, `2` use the phone's access
point (carries a frequency), `-1` authorisation pending, `-2` authorisation failed.

The handshake is retried after 1 s; with no reply after 6 s the app falls back to an older online check.

## Licence check

After a `0x58` reply, or a `0x59` reply with `blesdk == 1`, Carbit's app checks a licence with the
vendor's server and then sends `0x60` to the dash. The older `0x30` reply has no such step.
We don't know which reply this dash sends. 675Link must not call the vendor's licence server or
send a made-up licence result without that being looked at first.

## GATT services

Candidates seen in the app; which one this dash advertises is **unknown**:

- `00001c00-d102-11e1-9b23-000efb0000b2` / `…c3` / `…c6`, `00001c0f-…`
- `0000474d-…`, `0000474e-…`, `00004b59-…` (Bluetooth base UUID)
- `0000b360-d6d8-c7ec-bdf0-eab1bfc6bcbc` (characteristics `b362`–`b364`)
- generic serial services `ffe0` / `fff0`

## To confirm on the bike

1. With the pairing screen open, scan the `bm` address with a BLE scanner app (e.g. nRF Connect)
   and note its services and characteristics.
2. Capture a Carbit Ride connection with Android's Bluetooth HCI snoop log. That settles the
   service, the payload encoding and which handshake reply the dash sends.

## EYLink (ZXMOTO) — a different protocol

ZXMOTO dashes show "Scan to download APP" plus a name such as `ZXMOTO-999992`, and pair with
EYLink (`com.eryanet.eylink` 1.4.39, read from the APK; not yet tried on a bike).

The pairing QR is a URL. EYLink reads `name`, `key`, `mac`, `device`, `IP`, `ssid`, `pwd`,
`port1`, `port2`:

- `name=AP` → join `ssid` / `pwd`, then connect to `IP` with `port1` / `port2` ("JPEG" mode).
- any other `name` → Wi-Fi Direct group `name`, passphrase `key`, P2P address `mac`, BLE name `device`.
- only `device` → BLE only.

675Link parses these in `QrData.parseEylink`. The photo of the dash showed only the download QR, so
the real pairing QR (or whether the dash uses the BLE path) is still to confirm.

BLE: EYLink uses 16-bit characteristics `aaa0`–`aaaa` (base `0000xxxx-0000-1000-8000-00805f9b34fb`);
`aaa7` returns vehicle info and `aaa8` firmware-upgrade info. The P2P details also arrive over BLE
(`LinkFragment` builds a `P2PQRScanResult` from a characteristic read); the framing isn't decoded yet.

