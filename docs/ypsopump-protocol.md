# YpsoPump protocol

How the YpsoPump behaves over BLE, for the AAPS+ YpsoPump driver and its emulator (issue 6 and its stages). What only
a pump can still answer is under [Bench questions](#bench-questions).

## The pump as a system

The YpsoPump is a complete insulin pump with no phone: it delivers basal from its own programs by its own clock,
takes every order on its own menu, raises its own alarms and records what it did. BLE adds one remote control at a
time and a way to read that record. Every mechanism in this document serves one of the purposes below. Where a section
has no answer, reason from the purpose; a behaviour that contradicts one is a finding for the maintainer. The marks
are defined under [Evidence](#evidence).

| Mark | The pump | So a driver |
|---|---|---|
| `seen` | **Works alone.** Programs, clock, delivery state and history live in the pump, and its menu can change each of them while no phone is connected. | Holds no pump state of its own: after every connection it reads status and history, and what it remembers from before is a guess. |
| `maintainer` | **Records what it carried out.** History holds only what the pump did or is doing, each row under a sequence that survives reboots. A write status of 0 and a bolus notification are transport events. | Confirms delivery by the history row alone, matches rows by sequence, and settles an unknown outcome by reading history before it sends anything again. |
| `seen` | **Refuses and never adjusts.** A command outside what the pump allows is rejected whole with a code (130, 134, 135), leaving state and history as they were. Nothing is clamped or replaced. The pump's own range is wider than its menu's (temporary basal to 500 %, the menu to 200 %), so a limit in the menu or the vendor app says nothing about the pump's own. | Sends exact values, takes a listed code on the final frame as "nothing happened", and enforces its own limits without counting on the pump's. |
| `maintainer` | **Delivers only what it is sure of.** With an unknown insulin level or an empty cartridge it delivers nothing, a rewind leaves it in Stop, and a Stop ends a temporary basal for good. | Reports "not delivering" as a normal state, which the user ends at the pump. |
| `inferred` | **Carries every value twice.** A message is either GLBs (a value and its complement) or closed by a checksum, inside encryption that already protects the link: the firmware's guard against a corrupted value, independent of the radio. Date and time reads are the exception. | Builds and parses every message through one codec that checks the redundancy, and treats a failed check as not read. |
| `seen` | **Lets the key holder read its programs, not change them.** Basal programs and the active program can be read and the clock can be set, but every setting value write is refused (8) and the setting keeps its value. | Reads the programs and the active one, and has no way to change them. |
| `once` | **Obeys one key holder.** The tag proves an order comes from the key holder (138 otherwise), and a new key exchange ends the previous key. | Stops and asks for a new key when a response fails to authenticate. |
| `maintainer` | **Obeys each order once.** The write counter proves an order is not a replay (139 otherwise): higher than the last accepted is the whole rule. | Keeps one write counter per key that only rises and is saved before each send. Sends a selector write refused with 139 again, at 1, 2, 4 and so on above the last counter, at most 32 times. Sends a command write once, only on a link where the pump has accepted a write, and takes a 139 on it as an unknown outcome. |
| `maintainer` | **Counts reboots so that counters can restart.** The counter tail carries the reboot counter. A reboot raises it and resets the write counter, and the read counter restarts at 1: every earlier message is stale. | Takes the reboot counter from a decrypted response before its first write, and treats a change as the rare, deliberate event it is: it reads clock, status and history afresh. |
| `seen` | **Exposes registers, not a conversation.** A read is a plain read of a small fixed register; a larger store (settings, history) is a selector register and a value register. Selectors are pump state that outlives the link, and all reads share one continuation register. | Runs one operation at a time from start to end, and takes no value without evidence of where the selector stood: a selector write the pump accepted, or a history row's own ring index. |
| `maintainer` | **Keeps the user's time.** The clock is local wall time, set by hand, and it drifts. History is stamped with it, and a clock change writes a row stamped with the clock it replaced. | Orders rows by sequence and uses timestamps as labels, placed in real time through the change rows. |

## Evidence

Everything observed comes from one pump on firmware V05.00.52 (master and supervisor), with one Samsung phone for
legacy and one Android 15 phone for this repository's bench sessions (issue 11). The vendor's user manual is the
English edition 2019-09 (document 700015878/10169255-AU-en/V01) and the Polish edition 2020-05 (document
700018308/10169172-PL-pl/V02), which agree on every figure used here and name no firmware; page numbers are the
same in both.

In every table the mark is the first column, and each row carries its own mark. A byte-layout
table has no Mark column: the marked sentence that introduces it gives its mark.

| Mark | Basis |
|---|---|
| `daily use` | Legacy's final code depends on it on a path its months of daily therapy exercised. The strongest evidence here. |
| `seen` | Seen on that pump: on legacy's bench, in legacy's use or on this repository's bench. It may rest on a single bench run. |
| `once` | Seen a single time. |
| `firmware not stated` | Its source does not give the firmware. |
| `maintainer` | The maintainer's statement, from using this pump daily. Authoritative, though not observed over BLE. |
| `manual` | Stated by the vendor's user manual, which describes the pump's menu and never the link; page numbers follow. |
| `legacy code` | In legacy's code, never seen on the pump. |
| `reported` | Stated by a source, never seen on this pump: the research repositories (static analysis of the vendor apps, never run against a pump), the SDK (verified on V05.02.03), or a legacy issue or note. |
| `inferred` | Reasoned from the purpose of a mechanism. Neither observed nor stated by the maintainer. |
| `unknown` | No source answers it. |

Reported claims lose wherever legacy disagrees; a disagreement is mentioned where a reader who met the claim elsewhere
might act on it. A legacy workaround is evidence of what the pump did, not a recommendation. Legacy issues and pull
requests are those of `Baz00k/AndroidAPS`. The sources, dates and observations behind each statement are in this
file's git history, in the last version that still has the fact tables (`git log -- docs/ypsopump-protocol.md`).

This document names formats, never a pump: no serial number, Bluetooth address, key, access password, salt or therapy
value of the maintainer appears here.

## GATT

Every pump characteristic except the standard ones and the system history ones is `669a0c20-0008-969e-e211-` followed
by the suffix below. Version strings are unencrypted ASCII ending in one NUL; every other read and write is encrypted
unless marked.

| Mark | Characteristic | Use | Note |
|---|---|---|---|
| `seen` | `fcbeb2147bc5` | access password | write, unencrypted |
| `seen` | `fcbeb0147bc5`, `fcbeb1147bc5` | master, supervisor firmware | 10 bytes `Vxx.yy.zz` + NUL; both `V05.00.52` |
| `seen` | `fcbee08b7bc5` | control service version | `1.3` |
| `seen` | `fcbee43b7bc5` | history service version | `1.4` |
| `seen` | `fcbee23b7bc5`, `fcbee33b7bc5` | base, settings service version | `1.1`, `1.7` |
| `seen` | `fcbee48b7bc5` | system status | read |
| `seen` | `fcbee28b7bc5` | bolus status | read |
| `seen` | `fcbee18b7bc5` | bolus start and stop | write |
| `seen` | `fcbee38b7bc5` | temporary basal start and stop | write |
| `seen` | `fcbee58b7bc5` | bolus notification | notify, unencrypted; enable with `01 00` to descriptor `00002902-0000-1000-8000-00805f9b34fb` |
| `seen` | `fcbeb3147bc5`, `fcbeb4147bc5` | setting selector, setting value | |
| `seen` | `fcbedc3b7bc5`, `fcbedd3b7bc5` | date, time | read and write |
| `seen` | `fcbecb3b7bc5`, `fcbecc3b7bc5`, `fcbecd3b7bc5` | event history count, index, value | |
| `seen` | `fcbec83b7bc5`, `fcbec93b7bc5` | alarm history count, index | |
| `reported` | `fcbeca3b7bc5` | alarm history value | 19-byte rows, same layout as event rows |
| `seen` | `fcff000000ff` | extended read: frames 2..n of every multi-frame read | |
| `seen` | `86a5a431-d442-2c8d-304b-19ee355571fc` | system history count | |
| `seen` | `381ddce9-e934-b4ae-e345-eb87283db426` | system history index | |
| `reported` | `ae3022af-2ec8-bf88-e64c-da68c9a3891a` | system history value | 19-byte rows, same layout as event rows |

| Mark | Subject | Statement |
|---|---|---|
| `seen` | Status service | System status, bolus status and control version sit in service `fb349b5f-8000-0080-0010-0000feda0000`. |
| `seen` | Extended-read service | The extended read sits in service `fb349b5f-8000-0080-0010-0000feda0002`. |
| `unknown` | Other services | Which service holds each other characteristic. |
| `firmware not stated` | Advertised name | `YpsoPump_` and its 8-digit serial, as Android's Bluetooth settings show it. The research notes' `mylife YpsoPump XXXXXX` is wrong for this pump. |
| `reported` | Scan filter | The research notes give a scan-filter service `669a0c20-0008-969e-e211-ffffffffffff`. |
| `seen` | Serial | 8 decimal digits starting with `10`. |
| `seen` | Bluetooth address | `EC:2A:F0`, then (serial − 10,000,000) as three octets, most significant first; the pump's own serial and address follow this rule. |
| `unknown` | Device Information serial | Whether the standard serial characteristic (`0000180a-…`, `00002a25-…`) is usable; the advertised name carries the serial. |
| `reported` | Status notifications | System status and bolus status also notify. |
| `reported` | Key exchange | `fcff0000000a` (the pump's public key and challenge, 64 bytes) and `fcff0000000b` (key exchange write) serve it; the driver does not do it. |

## Connecting: bond, password and key

Three separate checks: the Android Bluetooth bond, the access password written after connecting, and the 32-byte
session key that authenticates every encrypted message, which the driver imports.

| Mark | Subject | Statement |
|---|---|---|
| `seen` | Password | MD5 over the six address octets in display order, then a fixed 10-byte protocol salt (in legacy's code and the SDK document). |
| `seen` | Password write | Its 16 bytes go unencrypted to the password characteristic. |
| `reported` | PIN | The password needs no PIN or passkey. |
| `daily use` | Bonded phone | Connection, password and encrypted traffic work. |
| `unknown` | Unbonded phone | Whether the pump accepts one: legacy never connected unbonded. The research notes say pairing gives no protection; the SDK bonds when not bonded. |
| `firmware not stated` | Pairing prompt | Pairing raises Android's confirmation and passkey prompt. |
| `firmware not stated` | Pairing on Samsung | The settings list hid the unpaired pump until the developer option to show unsupported LE devices was on. |
| `firmware not stated` | Lost bond | Android once dropped the bond after `HCI_ERR_KEY_MISSING`; pairing again restored everything. |
| `reported` | Key | 32 bytes, from an X25519 exchange with the pump's factory public key passed through HChaCha20. |
| `reported` | Key source | The vendor app and its backend perform the exchange. |
| `once` | New key | A key exchange by another app invalidates the previous key: the pump went on sending complete responses that no longer authenticated under the old key. |
| `legacy code` | One device per key | Only one device should use a key at a time, legacy's notes say; so does the research. |
| `reported` | Delay after password | The SDK waits 300 ms before encrypted reads and 500 ms before writes. |

Key lifetime is `unknown`, and the sources disagree:

| Mark | Source | Says |
|---|---|---|
| `reported` | legacy issue 211; the maintainer confirms it | Keys last at most 28 days. |
| `seen` | legacy | Code 140 appeared after prolonged use of one key. |
| `reported` | research | The 28-day limit is the vendor app's alone; the pump does not check a key's age. |
| `reported` | SDK | About an hour, ended by time, not by another app pairing. |
| `reported` | research | The vendor app records the key's creation time (`sharedKeyDate`), which the key extractor gives as `created_at`. |
| `once` | this repository's bench | A key extracted 17 days earlier still opened encrypted reads. |

## Framing

| Mark | Subject | Statement |
|---|---|---|
| `daily use` | Frame | At most 20 bytes: a header byte, then up to 19 payload bytes. Every frame but the last is exactly 20 bytes. |
| `daily use` | Header | High nibble the 1-based frame number, low nibble the total; a 6-frame read has headers `0x16` to `0x66`. |
| `unknown` | Frame total 0 | Never seen. |
| `reported` | Frame total 0 | The SDK reads it as 1. |
| `daily use` | Reads | Plain GATT reads: frame 1 from the named characteristic, frames 2..n from the extended-read characteristic. |
| `daily use` | Reads | No request write and no notification; the research notes' request-and-notify flow is wrong for this pump. |
| `once` | One read at a time | Only one multi-frame read may run at a time: all characteristics share the extended read, so overlapping reads take each other's frames. |
| `seen` | Writes | Framed the same way and written frame by frame, each after the previous frame's write callback. |
| `seen` | Encrypted message | Plaintext + 12-byte counter tail + 16-byte tag + 24-byte nonce. |
| `seen` | Frame counts | An 8-byte GLB (selector write; history count, index and setting selector reads) is 4 frames, the last of 4 bytes; system status 4 frames; bolus status 6. |

## Checksum and GLB

| Mark | Subject | Statement |
|---|---|---|
| `seen` | Checksum input | Zero-pad the input to a multiple of 4 and reverse each 4-byte block. |
| `seen` | Checksum CRC | CRC-32 over it with polynomial `0x04C11DB7`, initial value `0xFFFFFFFF`, MSB first, no final XOR. |
| `seen` | Checksum output | Append the low 16 bits little-endian. |
| `seen` | Checksum present | Inside the plaintext, before the counter tail, on system status, bolus status and history values, and on the bolus command. |
| `seen` | Checksum absent | Temporary basal command, selector writes, setting values, history counts, and date and time reads and writes. |
| `seen` | Checksum on date and time | The SDK puts one on date and time; that is wrong here. A clock write with one appended is refused with 138 (see [Pump clock](#pump-clock)). |
| `seen` | Notification checksum | The last 2 bytes are the checksum of the first 11. |
| `seen` | GLB (safe variable) | The value as u32 little-endian, then its bitwise complement as u32 little-endian; 8 bytes. |

## Encryption and counters

| Mark | Subject | Statement |
|---|---|---|
| `daily use` | Cipher | XChaCha20-Poly1305 (IETF), no associated data. |
| `daily use` | Message order | Ciphertext, 16-byte tag, then a random 24-byte nonce. The research text agrees; its example code puts the nonce first. |
| `daily use` | Counter tail | The last 12 plaintext bytes: the reboot counter (u32) and a counter (u64), both little-endian; the research notes' big-endian is wrong. |
| `daily use` | Counter tail | In a response the u64 is the pump's read counter, in a write the app's write counter. Every encrypted response carries the tail. |
| `seen` | Encrypted | System status, bolus status, bolus and temporary basal commands, setting selector and value, date, time, history count, index and value. |
| `seen` | Unencrypted | Access password, version strings, bolus notification. |
| `seen` | Read counter | Rises with each encrypted response within a reboot generation, across connections and idle links. |
| `unknown` | Read counter after a new key | Whether a new key restarts it. |

### Write counter

The write counter stops replay: a captured command sent again is rejected. The pump accepts a write whose counter is
higher than the last one it accepted and returns 139 on the final frame otherwise.

| Mark | Subject | Statement |
|---|---|---|
| `maintainer` | Jump | Any jump is accepted; only the counter itself is bounded, by its u64 field (see the counter tail). |
| `daily use` | Below the last accepted | 139; raising the counter recovers. |
| `once` | Equal to the last accepted | 139; the event selector did not move. |
| `daily use` | Unknown floor | A driver cannot assume it knows the pump's last accepted value: a new key holder does not, and the value was seen to move by an unrecorded cause. |
| `maintainer` | Reboot | A rise of the reboot counter resets the write counter. |
| `reported` | Reboot counter change | Apps reset to 0 and must decrypt one response before the first write (research notes and SDK). |
| `seen` | After a 139 | Three writes refused with 139 (two selector writes and a bolus start) did not move the last accepted value: the next counter above it was accepted at once. |
| `unknown` | Refusals in a row | Whether a pump tolerates some thirty 139s in a row on one link. |
| `unknown` | Key exchange | Whether a key exchange resets the last accepted value. |
| `unknown` | Other writers | Whether another key holder can write while a link is up. |
| `unknown` | Order of checks | Whether the pump checks the counter before a selector's value, so that a refusal with another code also means the counter was above the last accepted. |

## Status codes

A command's result is the GATT status of the write callback for its final frame; earlier frames return 0. In every
observed rejection the pump state and event history were unchanged. Names are the vendor app's.

| Mark | Code | Meaning on this pump |
|---|---|---|
| `seen` | 0 | Accepted at the transport. Not proof that the command took effect. |
| `seen` | 8 `0x08` | Not one of the pump's codes: Bluetooth's own ATT error "insufficient authorization" (`GATT_INSUFFICIENT_AUTHORIZATION`). The answer to every setting value write, in Run and in Stop; the setting kept its value. |
| `seen` | 130 `0x82` | Value invalid: a temporary basal out of range, with no effect; a standard bolus with its total also in the combination field; a standard bolus of 30.1 U with a higher level. |
| `seen` | 131 `0x83` | Invalid ID: returned as an ATT error on a setting value read. |
| `seen` | 133 `0x85` | Android's generic GATT error; connection attempts failed with it before authentication. |
| `seen` | 134 `0x86` | Temporary basal start while one runs; not started. Research's "invalid shared key" is wrong here. |
| `seen` | 135 `0x87` | Temporary basal start while the pump is in Stop, set on the menu or by the pump itself at 0 U; standard bolus start in either Stop, or while a standard bolus started on the menu delivers. Not started. |
| `reported` | 136 | Key exchange blocked or busy. |
| `seen` | 138 `0x8A` | Decryption error: returned for a write with one tag byte flipped, and for a clock write whose tag was intact and whose body had the wrong length (a checksum appended). Selector, status and clock were unchanged. |
| `daily use` | 139 `0x8B` | Counter error: write counter below the last accepted; equal to it, seen once (see [Write counter](#write-counter)). The SDK's "busy or timeout" is wrong here. |
| `seen` | 140 `0x8C` | The key is no longer accepted; the status of a read callback. |
| `reported` | 141 | Reassembly error. |
| `reported` | 176 | Temporary basal command temporarily unavailable. |

| Mark | Subject | Statement |
|---|---|---|
| `unknown` | Other results | A code on an earlier frame, a missing callback or an unlisted code has no measured meaning: treat it as an unknown outcome. |
| `unknown` | 138 | Whether a 138 used up the write counter, which a driver that never reuses a counter need not know. |
| `seen` | 138's meaning | The SDK's "wrong length" holds here. Research's "counter mismatch" is wrong here: a counter below or equal to the last accepted returns 139. |
| `inferred` | 8 | The pump does not let this key holder write setting values, which is what the error means. |
| `unknown` | 140 on the password write | Whether 140 also comes there; legacy handles it there. |
| `inferred` | 139 | The write was not carried out: a replay that took effect would defeat the counter. |
| `seen` | 139 on a bolus write | Nothing was delivered: 19 status reads over 10 s all idle, the level unchanged, no history row. On selector writes the selector did not move (below). |
| `daily use` | 139 | It comes on any encrypted write, as legacy's notes record. |
| `seen` | 139 on selector writes | The selector did not reach the requested index. |

## System status

`daily use` The decrypted body is 20 bytes: these 18, then the checksum. Fields are unsigned little-endian.

| Offset | Size | Field |
|---:|---:|---|
| 0 | 1 | mode |
| 1 | 4 | reservoir, centi-units |
| 5 | 1 | battery, bars |
| 6 | 4 | current basal rate after any temporary basal, centi-units per hour |
| 10 | 4 | temporary basal percent |
| 14 | 4 | temporary basal minutes remaining |

| Mark | Subject | Statement |
|---|---|---|
| `seen` | Mode | 3 is Stop, 10 is running; no other value has been seen. The pump has Stop, no Pause. |
| `seen` | Mode at 0 U | When the level reached 0 during a bolus the pump ended the bolus and read mode 3, as after a Stop on the menu, with level 0 and basal 0; no type 14 row was written for it. |
| `seen` | Mode | The SDK and research describe a 6-byte status with modes 0–7 and battery percent; that is wrong for V05.00.52. |
| `seen` | Battery | Bars 0–5; 2 and 3 seen. |
| `seen` | Basal | The scheduled rate scaled by the temporary percent, rounded to 0.01 U/h; 0 in Stop. A 0 % temporary basal reads 0 in the first status read after its start. |
| `seen` | No temporary basal | Percent reads 100 and remaining 0. |
| `maintainer` | Unknown level | The reservoir reads `0xFFFFFFFF` when the pump does not know its insulin level, because it has not run its detection procedure since a rewind or a hard reboot. |
| `once` | Unknown level after a rewind | Read `03 ffffffff 03 00000000 64000000 00000000 76be`, which is mode Stop with basal 0. |
| `maintainer` | Delivery at unknown level | The pump delivers nothing: no basal, and boluses are disabled. |
| `maintainer` | Empty cartridge | At a level of 0 U the pump delivers no basal and boluses are disabled. It raises an alarm the user has to confirm, and repeats it until the cartridge is changed. |
| `manual` | Alarms | Every alarm ends all delivery in progress, and a bolus or temporary basal ended by an alarm or by Stop is not resumed: the user programs it again (pp. 61, 157, 161). |
| `manual` | Low level | The "Cartridge level low" warning comes when the next 12 hours of programmed basal, temporary basal included, plus the rest of a running bolus reach the level (p. 152). It ends no delivery (p. 151). |
| `manual` | Auto stop | An alarm stops delivery after 24 hours in Run without operation; delivery restarts when it is confirmed (p. 170). |
| `maintainer` | Auto stop | A Bluetooth link counts as operation, so it does not come while a driver talks to the pump. |
| `legacy code` | Empty cartridge | A legacy code comment says an empty cartridge reads `0xFFFFFFFF`; nothing else records that. |
| `maintainer` | Cartridge | The pump cannot detect whether a cartridge is in it and keeps reporting a level when one is taken out. The level is always its own count, and it delivers with no cartridge in. |
| `once` | No cartridge | A rewind and priming with no cartridge in left the level reading 49.9 U. |
| `maintainer` | Cartridge size | 160 U by specification; about 175 U when filled to the maximum. The same for every pump. |
| `maintainer` | Reading | Depends on how far the user fills the cartridge and on the calibration after the rewind. |

## Bolus status

`seen` The decrypted body is 44 bytes: these 42, then the checksum.

| Offset | Size | Field |
|---:|---:|---|
| 0 | 1 | fast block status |
| 1 | 4 | fast block bolus sequence |
| 5 | 4 | fast injected, centi-units |
| 9 | 4 | fast programmed total, centi-units |
| 13 | 1 | slow block status |
| 14 | 4 | slow block bolus sequence |
| 18 | 4 | slow injected, centi-units |
| 22 | 4 | slow programmed total, centi-units |
| 26 | 4 | combination immediate part injected, centi-units |
| 30 | 4 | combination immediate part total, centi-units |
| 34 | 4 | minutes elapsed |
| 38 | 4 | minutes programmed |

| Mark | Subject | Statement |
|---|---|---|
| `seen` | Block status | 0 idle, 1 delivering, 3 the extended part of a combination bolus (slow block). |
| `seen` | Block status 2 | Read three times, each in a single read with the block still carrying its bolus's values (Q36). The protocol module decodes it as `BolusState.SUSPENDED`. |
| `reported` | Block status 4 | Not read on this pump; the protocol module decodes it as `BolusState.FINISHED` on either block and counts it as not delivering. |
| `seen` | Blocks | A standard bolus uses the fast block. Square and combination boluses use the slow block; the fast block stays idle for both. |
| `seen` | Slow block | Its total is the whole amount; for a combination its injected amount includes the immediate part, which offsets 26 and 30 report alone. |
| `seen` | Immediate part | During a combination's immediate part the slow block reads 1, its injected amount and offset 26 counting up together; it reads 3 once the immediate part is complete. |
| `seen` | Sequence | That of the bolus's history row. |
| `seen` | Running block | A delivering fast block reads its sequence, the amount injected so far and the total. Injected equal to total was read once only, on a 0.1 U bolus: the block usually reads idle before it shows the full amount. |
| `daily use` | Finished block | Reads idle whether it completed or was cancelled, and its sequence and amounts are cleared, so a later read cannot name the bolus. |
| `seen` | Menu bolus | A bolus given on the pump's menu reads the same in status as one sent over the link. |
| `seen` | Progress | A captured 0.50 U square bolus over 15 minutes read 0.17 U injected at minute 5. |
| `seen` | Square bolus start | A square bolus delivers a first portion at once: 9 of 100 cU within 2 s, then nothing more in the first minute (over the link and from the menu). |
| `seen` | Combination extended part | Its first portion came at minute 3: 10 cU of a 1.0 U extended part over 30 minutes; 7 cU of a 0.7 U one, and 7 more at minute 6. |
| `seen` | Minutes elapsed | Read 1 about 50 s after a square bolus started. |

## Bolus and cancel commands

`seen` Bolus start goes to `fcbee18b7bc5`: 13 bytes, the checksum appended, then encrypted.

| Offset | Size | Field |
|---:|---:|---|
| 0 | 4 | total, centi-units (u32 LE) |
| 4 | 4 | duration, minutes (u32 LE); 0 for a standard bolus |
| 8 | 4 | combination immediate part, centi-units (u32 LE); 0 otherwise |
| 12 | 1 | type: 1 standard, 2 extended or combination |

What the pump delivered:

| Mark | Bolus |
|---|---|
| `seen` | standard, square and combination (an immediate part, the rest over 15 minutes) |
| `daily use` | 0.1 U and 0.1 U steps; the largest is under Pump maximum |
| `daily use` | extended durations of 15 minutes to 12 hours in 15-minute steps |

| Mark | Subject | Statement |
|---|---|---|
| `maintainer` | Largest bolus | The vendor app lets a user enter up to 30.0 U and legacy took its limit from there. |
| `seen` | Pump maximum | A standard bolus of 30.1 U with a higher level returned 130 and delivered nothing. The largest accepted over the link was 5.0 U; 30.0 U was not tried. |
| `manual` | Menu ranges | Standard and extended bolus 0.1–30.0 U, combination 0.2–30.0 U; extended and combination durations 15 minutes to 12 hours in 15-minute steps. There is no maximum-bolus setting (pp. 71, 73–76, 195). |
| `reported` | SDK limit | The SDK clamps the total to 0.01–25.00 U. |
| `unknown` | Other rejections | Which other amounts and durations the pump rejects, and with which code. |
| `seen` | Refusal | Every refused bolus start returned 0 on frames 1 to 3 and its code on the final frame, and left nothing in bolus status, no history row, the level unchanged and the link usable. |
| `seen` | In Stop | A standard bolus returns 135, in a Stop set on the menu and in the pump's own Stop at 0 U. |
| `maintainer` | In Stop | The pump's screen shows nothing for the refusal. |
| `seen` | During a standard bolus | A standard bolus sent while a standard bolus started on the menu delivers returns 135; the running bolus goes on to its full amount. |
| `maintainer` | During a standard bolus | The pump then shows its bolus-cancelled message, after the running bolus has finished. |
| `maintainer` | Standard bolus during a square bolus | A standard bolus starts while a square bolus runs, and both deliver. |
| `seen` | Standard bolus during a combination | A standard bolus sent during a combination bolus's extended part is accepted and delivered, and the combination bolus goes on. |
| `seen` | With a message displayed | A standard bolus sent while the pump's bolus-cancelled message waited for confirmation was accepted and delivered; the screen showed the delivery, then the message again. |
| `manual` | With a message displayed | No bolus function is available on the menu while the pump displays an alarm or a warning (p. 71). Over the link this did not hold for the bolus-cancelled message (the row above). |
| `maintainer` | More than the level | The vendor app refuses a bolus larger than the level the pump reports. |
| `seen` | More than the level | A 5.0 U standard bolus with the level at 2.26 U was accepted with 0. The pump delivered 2.28 U in about 5 s and ended the bolus itself: the row became type 2 with 228 and the fast block read idle. See [System status](#system-status) for the Stop that followed. |
| `maintainer` | More than the level | The pump showed its bolus-cancelled message, and at the empty level a "no insulin" alarm. |
| `seen` | Cancel | 13 zero bytes except byte 12, 1 for the fast block and 2 for the slow; checksum appended. |
| `seen` | Cancel | Stops a standard bolus on the link that started it, and square and combination boluses after a reconnection. |
| `seen` | Cancel at once | A fast-block cancel written right after the bolus write's answer, before any status read, was answered with 0 and stopped the bolus: one status read still showed it delivering, the next idle, and the row read type 2 with what was given. |
| `seen` | Cancel with nothing running | A fast-block cancel sent after the standard bolus had ended returned 0 on every frame and changed nothing in status or history; the link went on working. |
| `seen` | Cancel on the pump | A standard bolus cancelled on the pump's screen leaves the ordinary type 2 row with the delivered amount. |
| `maintainer` | Cancel on the pump | It leaves no message: the bolus-cancelled message is for an end the user did not cause (no insulin, occlusion and the like). |
| `maintainer` | Stop during a standard bolus | While a standard bolus delivers, the pump's screen can be left only by cancelling the bolus or by waiting for its end, so the menu cannot put the pump in Stop then. |
| `seen` | Speed | A standard bolus delivers 0.45 to 0.56 U per second: 2 U in about 4.5 s, 5 U in about 9 s. A combination's 3.0 U immediate part took about 6.7 s. |
| `manual` | Speed | 0.555 U per second during a bolus (p. 179). |
| `seen` | Answer | The pump answers a standard bolus write about 0.37 to 0.44 s after the write begins. |
| `seen` | Start in status | The first bolus status read after the answer, 548 to 601 ms after it, showed the fast block delivering in every accepted run, for 0.1 U, 2 U and 5 U; no bolus read idle before it had read delivering. The read cycle was about 0.55 s, so nothing earlier was read. In one run that read did not decode because the slow block read 2; its fast block byte was 1. |
| `seen` | Acknowledgement | It does not report the delivered amount; the history row does. |

## Temporary basal command

`daily use` `fcbee38b7bc5`: 16 bytes, no checksum, then encrypted: percent (u32 LE), its complement, minutes (u32 LE),
its complement.

| Mark | Subject | Statement |
|---|---|---|
| `daily use` | Range | 0–500 % in 1 % steps, 15–1440 minutes in 1-minute steps. |
| `manual` | Menu range | 0–90 % and 110–200 %, 15 minutes to 24 hours in 15-minute steps; no percent step is stated (p. 57). |
| `seen` | Out of range | 510 %, and durations of 1–14 or 1455 minutes, returned 130 with no effect. Other values were not tried. 0 minutes is a stop (the table below). |
| `reported` | SDK's range | 0–200 %, in multiples of 15 minutes. |
| `reported` | Other rejections | The SDK says a centi-percent value is rejected with 130 and a payload of another length with 138. |

What a command does depends on the pump's state:

| Mark | Command | None running | One running | Pump in Stop |
|---|---|---|---|---|
| `seen` | X % (X ≠ 100), N ≥ 15 minutes | starts | 134, not started | 135, not started |
| `daily use` | any %, 0 minutes | accepted, no effect | ends it at once | accepted, no effect |
| `daily use` | 100 %, N ≥ 15 minutes | accepted, no effect | ends it | not measured |

| Mark | Subject | Statement |
|---|---|---|
| `daily use` | Change | There is no replace: a change is a stop, then a start. |
| `daily use` | Status | A started temporary basal shows in system status within one second; remaining minutes may already read one below the request. |
| `seen` | Status | A system status read begun 3 ms after the start's answer already showed it. |
| `seen` | At 0 U | In the pump's own Stop at 0 U a start returned 135 and never showed in status; a stop with none running returned 0 and did nothing. |
| `maintainer` | Screen | A temporary basal started and stopped over the link left no warning or alarm on the pump's screen; neither did a bolus refused with 130. |
| `daily use` | Pump Stop | A pump Stop ends a running temporary basal, and Run does not restore it. |
| `daily use` | With a bolus | A temporary basal and a bolus, immediate or extended, run together; stopping the temporary basal leaves an extended bolus running. |

## Bolus notification

`seen` `fcbee58b7bc5`, notify, unencrypted, 13 bytes:

| Offset | Size | Field |
|---:|---:|---|
| 0 | 1 | fast block status |
| 1 | 4 | fast block bolus sequence (u32 LE) |
| 5 | 1 | slow block status |
| 6 | 4 | slow block bolus sequence (u32 LE) |
| 10 | 1 | unknown: rose by one per notification across four captures |
| 11 | 2 | checksum of bytes 0–10 |

| Mark | Subject | Statement |
|---|---|---|
| `seen` | Status 1 | When a block starts delivering, for example `01edbb000000000000005f4fb3`. |
| `seen` | Status 4 | When a block stops, for completion and cancellation alike; a cancelled extended bolus gave `000000000004ecbb00005e543c`. |
| `seen` | Status on a BLE cancel | That BLE cancel gave 4, not the 3 that the SDK and research give for a cancel. |
| `unknown` | Status 3 | Whether any notification carries 3, for example after a cancel on the pump's menu. |
| `seen` | Delay | In one capture the end notification came about one second after delivery stopped. |
| `seen` | Sequence | That of the bolus's history row, so a bolus that ends before any status read can still be matched. |
| `unknown` | Menu bolus | Whether a bolus given on the pump's menu also notifies. |

## Settings and basal programs

`seen` To read a setting, write an encrypted GLB of the setting ID to the setting selector (a write that uses a
counter), read the selector back for the selected ID, then read the value as an encrypted 8-byte GLB.

| Mark | Setting | Meaning |
|---|---|---|
| `seen` | 1 | active program: 3 for A, 10 for B |
| `seen` | 14–37 | program A's hourly rates for 00:00 to 23:00, centi-units per hour |
| `seen` | 38–61 | program B's hourly rates, the same way |

| Mark | Subject | Statement |
|---|---|---|
| `once` | Setting selector | Reading a value did not move it, for one setting. |
| `seen` | Event selector | Reading a value does move it (see [Reading rows](#reading-rows)). |
| `seen` | Menu program switch | Adds one type 6 row per switch (see [Event types](#event-types)). |
| `maintainer` | Menu program switch | The menu does not switch programs while a temporary basal runs. |
| `seen` | Value writes | Selecting a setting returns 0 and reads back its ID, but the encrypted GLB written to the value returns 8 on its final frame (earlier frames 0), in Run and in Stop: 10 to setting 1 while A is active, 3 to setting 1 while it holds 3, and an hourly rate of the inactive program. The setting reads back its old value and no history row is added. |
| `maintainer` | Value writes | No official vendor app (myLife, CamAPS) can change the basal: switching programs and programming basal is impossible, or needs an authorization that a key holder does not have. |
| `seen` | SDK's writes | The SDK writes a rate as GLB(ID) to the selector, then GLB(rate in centi-units per hour) to the value, and switches program by writing 3 or 10 to setting 1. On this pump both are refused with 8. |

## History

`seen` A history value decrypts to 19 bytes: this 17-byte payload, then the checksum. Fields are unsigned
little-endian. Event, alarm and system rows share this layout; the alarm and system value characteristics are
`reported`.

| Offset | Size | Field |
|---:|---:|---|
| 0 | 4 | pump wall-clock seconds since 2000-01-01 00:00:00 |
| 4 | 1 | event type |
| 5 | 2 | value 1 |
| 7 | 2 | value 2 |
| 9 | 2 | value 3 |
| 11 | 4 | event sequence |
| 15 | 2 | ring index at the time of the read |

### Reading rows

| Mark | Subject | Statement |
|---|---|---|
| `seen` | Counts and indexes | Of event, alarm and system history alike, encrypted 8-byte GLBs. |
| `seen` | Row selection | Write an encrypted GLB index to the index characteristic; reading it returns the current index. |
| `seen` | Index | 0 is the newest row, and indexes shift as rows are appended: identify a row by its sequence, never its index. |
| `seen` | Selector | Pump state: it keeps its position between reads and across reconnects. |
| `seen` | Selector | It keeps a position left by an earlier write whose result was unknown. |
| `seen` | Event selector | Reading a value advances it by one, toward older rows. |
| `seen` | Ring size | The event ring holds 3000 rows; the count stayed 3000 when a row was added. Alarm and system counts read 200 and 600. |
| `seen` | Alarm and system ring sizes | Event, alarm and system counts read 3000, 200 and 600 before and after an alarm on the pump: the counts are the rings' sizes and cannot show a new row. |
| `manual` | Ring sizes | The pump stores 3000 therapy events and 200 alarms, overwriting the oldest (p. 113). |
| `reported` | Alarm and system rows | Both rings hold 19-byte rows in the event layout and are read by writing an index to `ALARM_INDEX` or `SYSTEM_HISTORY_INDEX` and reading `ALARM_VALUE` or `SYSTEM_HISTORY_VALUE`. Reading a value advances the alarm or system selector as it does the event selector; the driver still writes the index before every row. The protocol module carries both value characteristics and `selectAlarm` / `selectSystemHistory`, and decodes the rows with `YpsoHistory.decodeRow`. The pump screen can read the newest rows of both rings on demand: known alarms from the alarm ring and known system rows (date or time set, battery removed, cannula priming finished, delivery status change) become AAPS therapy events; other rows go to the log. |
| `unknown` | Alarm and system row contents | Which types and values the two rings hold on a pump: no pump row has been decoded yet. Reported: the system ring uses the event types above (12, 13, 24, 25 and 150 among them). The emulator's alarm types cycle through the event ring's known alarms and its system rows carry type 0 and zero values as placeholders. |
| `seen` | Sequence | One counter shared by all event families, so consecutive boluses have gaps. It continued across reboots, and history was kept. |
| `seen` | Sequence gaps | Numbers missing from the event ring fell around the pump's messages after a refused bolus start, a Stop, the pump's own Stop at 0 U and its alarms, and a rewind and priming: consistent with the counter being shared with the alarm and system rings. Which event took each number was not read. |
| `daily use` | Timestamp | The pump's wall clock, not UTC: 842796136 is 2026-09-15 14:02:16, the time the pump showed. |
| `daily use` | Timestamp | Research reads it as UTC since 2000, the SDK as Unix time; both are wrong here. |

### Event types

`daily use` Running rows become finished rows in place, keeping sequence and timestamp: 1 → 3, 19 → 2, 17 → 18.

| Mark | Type | Event | Values |
|---|---|---|---|
| `seen` | 19 | standard bolus running | v1 programmed centi-units; v2 and v3 0 |
| `seen` | 2 | standard bolus done | v1 delivered centi-units, partial after a cancel; no field says menu or BLE |
| `seen` | 1 | extended bolus running | v1 programmed centi-units, v2 programmed minutes, v3 0 |
| `daily use` | 3 | extended bolus done | v1 delivered centi-units; v2 elapsed whole minutes, the programmed duration on completion, less when cancelled |
| `seen` | 17 | combination running | v1 programmed total, v2 immediate part, v3 programmed minutes |
| `seen` | 18 | combination done | v1 delivered total, v2 immediate part, v3 elapsed minutes |
| `seen` | 9 | temporary basal started | v1 percent, v2 requested minutes |
| `seen` | 10 | temporary basal ended | v1 percent kept; v2 elapsed whole minutes |
| `daily use` | 14 | Stop or Run | v1 3 on Stop, 10 on Run |
| `seen` | 12 | date set | v1 day, v2 month, v3 year − 2000 of the new date; keeps the time of day |
| `seen` | 13 | time set | v1 hour, v2 minute, v3 second of the new time; keeps the date |
| `seen` | 4 | priming finished | v1 read 100 after a priming that fits 1.00 U; v2 and v3 not understood |
| `legacy code` | 4 | priming finished | v1 primed amount, centi-units |
| `seen` | 16 | rewind finished | values not understood |
| `seen` | 101 | alarm: battery empty | v1 read 65535 or small numbers of unknown meaning |
| `seen` | 103 | alarm: no cartridge | |
| `seen` | 104 | alarm: cartridge empty | |
| `reported` | 100 | alarm: no battery (battery removed) | no parameter |
| `reported` | 102 | alarm: electronic error | v1, v2 and v3 parameters |
| `reported` | 105 | alarm: occlusion | v1 a parameter |
| `reported` | 106 | alarm: auto stop | no parameter |
| `reported` | 107 | alarm: charge internal rechargeable battery | v1 a parameter |
| `reported` | 108 | alarm: battery not suitable | v1 a parameter |
| `seen` | 6 | basal program changed | v1 the new program, 3 for A, 10 for B; v2 and v3 0 |
| `once` | 23 | daily total | v1 the day's total in centi-units, v2 and v3 0; stamped 23:59:59 of that day (reported: v1 low and v2 high word) |
| `reported` | 24 | battery removed | no values |
| `reported` | 25 | cannula priming finished | v1 amount centi-units, v2 motion status |
| `reported` | 150 | delivery status changed | v1 10 active, 3 inactive |
| `unknown` | 29-31 | bolus aborted | values unknown; never observed (Q38) |
| `unknown` | 32 | temporary basal aborted | values unknown; never observed (Q38) |

| Mark | Subject | Statement |
|---|---|---|
| `seen` | Type 3 | Keeps the start timestamp. The SDK calls value 2 a second amount; that is wrong here. |
| `seen` | Running row | A bolus's running row (19, 1 or 17) is in history at the first row read after the write's answer, about 0.6 s; a 0.1 U bolus's row already read type 2 there once. When the bolus ends the same row, with the same sequence and the timestamp of the second it began, becomes the done row. |
| `seen` | Done before idle | The row can read type 2 while the status read just before it still shows the fast block delivering. |
| `seen` | Menu start | A bolus started on the pump's menu can show its running row one read cycle (status then row, about 1.3 s) before the status shows its block delivering; no gap of more than one cycle was seen, for standard, square and combination boluses. |
| `seen` | Menu bolus | Leaves the same rows as one sent over the link. |
| `seen` | Cancel on the pump | Turns the running row into the done row with the delivered amount, for standard (2), square (3) and combination (18) boluses; no type 29 to 31 row. |
| `seen` | Type 14 | None was written for the pump's own Stop at 0 U. |
| `seen` | Type 9 | Written at the start, before status shows it running. When the temporary basal ends the same row (same sequence, start timestamp) becomes type 10. |
| `seen` | Type 10 value 2 | The requested minutes on expiry; fewer after a BLE stop, a menu cancel or a pump Stop; 0 within the first minute. |
| `daily use` | Type 32 | No type 32 row was written for any temporary basal end, a menu cancel included. |
| `maintainer` | Rejected command | Adds no row: history holds only what the pump carried out. |
| `daily use` | Rejected command | Seen for rejected temporary basal commands (130, 134, 135). |
| `seen` | Rejected command | Seen for setting value writes refused with 8, clock writes refused with 138, and bolus starts refused with 130, 135 and 139. |
| `daily use` | Stop during a temporary basal | First rewrites its row, then appends 14. |
| `seen` | Types 12 and 13 | Stamped with the clock they replaced: a row written when the date was moved back from the next day carries the next day's date. |
| `once` | Type 12 | A date write of the date the pump already held added no row. |
| `once` | Type 23 | After the date was moved one day ahead, a type 23 row with values 0 0 0, stamped on the new date, was in history: the date move did not write the total of the day it ended. |
| `maintainer` | Type 23 | The pump's screen shows the same daily total, rounded to 0.1 U. |
| `reported` | System history rows | Same 19-byte layout as event rows and the event types above; reported types include 12, 13, 24, 25 and 150. Which types the ring holds on a pump is unknown (Q37). |
| `manual` | Alarm names | The alarm history holds nine alarms: No battery, Battery empty, Battery not suitable, Charge internal rechargeable battery, Occlusion, No insulin, Cartridge empty, Auto stop, Electronic error. None is named "no cartridge"; the nearest is No insulin, raised in Run when no priming follows a rewind within 5 minutes. Warnings are not stored (pp. 120, 151, 160–171). |
| `reported` | Other types | 5, 7, 8, 20-22, 26-34: from the SDK's and research's code, which agree and may share one ancestor. |
| `reported` | SDK document | Differs again (8 temporary basal started, 14 date or time set, 102 occlusion), and is wrong for 8 and 14 here. |

## Pump clock

| Mark | Subject | Statement |
|---|---|---|
| `seen` | Read | Date decrypts to 4 bytes (year u16 LE, month, day) and time to 3 (hour, minute, second), with no checksum. |
| `seen` | Read | Bytes `ea 07 09 10` and `17 35 1c` read 2026-09-16 23:53:28, matching the phone. |
| `legacy code` | Midnight | Date and time are two reads, so a pair taken around midnight can straddle two days. |
| `reported` | Midnight | A reader re-reads the date when the time reads 00:00:00 or 00:00:01; the clock sync does so. |
| `firmware not stated` | Local time | Set by hand: no DST change and no time zone; the user sets it to the minute. |
| `maintainer` | Drift | The pump keeps its own clock, and it drifts: tens of seconds against the phone were seen. |
| `seen` | Set | Every set that changed the clock wrote one change row (types 12 and 13). |
| `once` | Forward time save | After one on the pump, BLE was unavailable for a while. |
| `reported` | Vendor app | Refuses to connect when the two clocks differ too much, as legacy issue 307 reports. |
| `seen` | Time write | Encrypted to `fcbedd3b7bc5`: 3 bytes (hour, minute, second), no checksum. It returns 0, and the pump then reads that time with its date unchanged. |
| `seen` | Date write | Encrypted to `fcbedc3b7bc5`: 4 bytes (year u16 LE, month, day), no checksum. It returns 0, and the pump then reads that date with its time of day unchanged. |
| `seen` | SDK's writes | The SDK writes the same layouts with a checksum appended; that is wrong here. Such a write returns 138 on its final frame and leaves the clock unchanged. |
| `reported` | Sequence reset | The clock restarts and no change row is written; none happened in legacy's use. |

The pump screen has a `Set pump clock` action. It syncs the pump to the phone's wall clock only when no bolus or temporary basal runs and the clock differs by more than a minute: it writes time first and then date, both without a checksum, reads the clock back, and queues a status and history read afterwards. Without a usable key or before a restart has been acknowledged nothing is written.

## Reboot

| Mark | Subject | Statement |
|---|---|---|
| `once` | Storage mode | Stop, battery out for five minutes, restart (user manual §7.6, p. 138): reboots the pump. |
| `once` | Storage mode | The reboot counter rose by one, the read counter restarted at 1, the same key kept working, and the pump ran its self-test. |
| `maintainer` | Storage mode | After the restart the pump shows only the request for date and time. Neither its menu nor Bluetooth works until both are set. |
| `maintainer` | After a reboot | Setting the date and time adds a history row. Basal programs, history, alarms and settings survive; only date and time do not. |
| `seen` | Later reboots | Each kept history and sequence. |
| `seen` | Rewind | Shows the boot screen and self-test but does not change the reboot counter; the read counter continues. |
| `reported` | Battery removal | Removing the battery for a moment does not reboot the pump: an internal rechargeable supply keeps it running. |
| `maintainer` | Restarts | The pump is built so that a reboot is nearly impossible and always intentional: a handful in years of daily use. |

## Timings

Bolus speed, notification delay and temporary basal appearance are in their sections.

| Mark | What | Took |
|---|---|---|
| `firmware not stated` | GATT traffic | about 60 ms per frame |
| `firmware not stated` | connection attempts in daily use | many failed, each within 1–4 s, most between 00:00 and 03:00 |
| `seen` | event history rows, read one after another | about 0.365 s a row (300 rows in 109 s) |

| Mark | Subject | Statement |
|---|---|---|
| `once` | Idle link | The pump did not end an idle link within 900 s. |
| `unknown` | Idle link | How long the pump keeps one, and how it advertises after ending one: nothing longer than 900 s was tried. |
| `once` | GATT client closed | After the phone closed its GATT client without a disconnect call, the pump was advertising about 9 s later. |
| `once` | Phone Bluetooth off | No disconnect reached the transport within 10 s, the link still read ready, and the phone reported the pump as bonded. |
| `unknown` | Phone out of range | What the link does when the phone is carried out of range. |

## Bench questions

Each is answered by one observation on a bench pump connected to no one; record the date, firmware and counter
values. When one is answered, write the answer into the section it concerns and delete the question. Questions 36
and 38 need boluses delivered.

Waiting for a later stage:

| Q | Question | Issue | Note |
|---|---|---|---|
| Q36 | On a bench pump connected to no one, what does state 2 of a bolus block mean, and when does a block read it? | 17, 18 | Read three times, each in one read: the slow block while a 0.1 U standard bolus delivered beside a combination bolus's extended part, the same bolus reading 3 before and after; the slow block right after that combination bolus was cancelled on the pump, the next read idle; the fast block right after a standard bolus was cancelled on the pump, the next read idle and the row already type 2. Not seen after a cancel over the link, at a bolus's natural end or during a combination's immediate part. The protocol module decodes it as `BolusState.SUSPENDED`. |
| Q37 | What are the layouts and values of the alarm and system history rows, read through their value characteristics? | 21 | Static analysis answers the layout, both value UUIDs and the row selection (see [History](#history)); the protocol module and emulator now read both rings, and the bench step `ring-rows` reads their newest rows. What types and values the rings actually hold on a pump, and whether a value read advances their selectors, still needs one bench observation. The counts cannot show a new row. |
| Q38 | On a bench pump connected to no one, which end of a bolus or temporary basal writes a type 29 to 32 row, and with which values? | 17 | None was seen: not after a cancel on the pump's screen or over the link, the pump's own Stop at 0 U, or any temporary basal end. |
