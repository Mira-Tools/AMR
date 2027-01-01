# Transfer over the local network

Protocol 1. AMR is the server (`transfer/TransferServer.kt`), Mira, a browser or another phone the client. Open only while AMR's page 「与电脑、手机互传」 is on the screen.

## 1. Finding and connecting

- Plain HTTP/1.1, port 38311, or another free one when that is taken. One request to a connection (`Connection: close`).
- The page shows the address, a code of 8 letters and digits (`ABCDEFGHJKLMNPQRSTUVWXYZ23456789`, 40 bits) and a QR code with `http://<address>:<port>/#<code>`. The code follows the `#`, so it is never part of a request.
- AMR announces `_amr-transfer._tcp` by DNS-SD (mDNS), instance `AMR <model>`, TXT `v=1`. A client can list phones with it and only ask for the code. Typing the address must stay possible: some networks filter mDNS.
- A new code each time the page is opened. When the app goes to the background it takes no new requests and answers again, with the same code, when it is back in front.
- Connections from addresses that are not private, link-local or loopback are closed, and so are those that come in over a mobile network or a VPN.

Every request below carries the code in the header `X-AMR-Key` (case, spaces and dashes do not matter). Without it: 401. Ten wrong codes from one address, or a hundred in all: 429 until the page is opened again. Two requests need no code:
- `GET /`: a page for browsers without any data in it. Its script reads the code from the `#` part or asks for it.
- `GET /d/<ticket>`: one download that was asked for with the code (see tickets).

There is no encryption: in a public network the traffic can be read. AMR says so on the page. Nothing leaves the local network.

Errors are `{"error": "<English text>"}` with a status: 400, 401, 404, 405, 411, 413, 416, 422, 429, 500, 507.

## 2. Reading

| Request | Answer |
|---|---|
| `GET /v1/hello` | `{"protocol":1,"app":"AMR 1.3.0","device":"<model>","mods":1149,"game":"<package>","gameVersion":"<versionId>"}` |
| `GET /v1/mods` | `{"mods":[…]}`, every version, see below |
| `GET /v1/mods/<id>/file` | the bundle; `Range: bytes=a-b` (one range) gives 206 |
| `GET /v1/mods/<id>/previews/<n>` | picture `n` (from 0) of `previews`; WebP, JPEG or PNG |
| `GET /v1/mods/<id>/pack` | the version as an archive (`preset-exchange.md`, section 3). Its length is not stated; when it cannot be written to the end the connection is reset |
| `GET /v1/presets` | all presets (`preset-exchange.md`, section 2) |
| `POST /v1/tickets` with `{"ids":["…"]}` | 201 `{"path":"/d/…"}`; `GET` it once for an archive of these versions, all of them when `ids` is empty |

An entry of `mods`:

```json
{
  "id": "0f3a…", "name": "…", "author": "…", "note": "…", "tags": ["…"], "link": "…",
  "bundle": "chararts/char_002_amiya.ab", "parts": ["art:char_002_amiya_2"],
  "file": "char_002_amiya.ab", "size": 2033664, "sha1": "…", "cut": true,
  "source": "<sha1 of the bundle as imported>", "sourceSize": 6100000,
  "platform": 13, "gameVersion": "<versionId it was measured with>",
  "importedAt": 1797700000000, "batch": "…", "inUse": true, "previews": 1
}
```

Empty and default fields may be missing. `platform` is Unity's (13 Android, 5/19 Windows). Versions with the same `batch` came in one import.
`<id>` is looked up in the library, never used as a path. An unknown id is 404.

What a client should do: read `/v1/mods`, skip versions it has (by `source` and part, else by `sha1`), fetch the rest with `/file` (resume with `Range` after a break; compare `sha1`), and put each through its normal import with `name`, `author`, `note`, `tags` and `link` filled in. Two or three downloads at a time are plenty; the server works on six.

## 3. Sending to the phone

`POST /v1/uploads?name=<percent-encoded file name>` with the file as the body.

- `Content-Length` is required (411 without, chunked bodies are not taken). At most 16 GiB (413).
- 507 when the phone has less than twice the size plus 256 MB free: an import needs room for the file and what it unpacks to.
- `X-Content-SHA1`: optional; a mismatch is 422 and the file is dropped. `Expect: 100-continue` is answered, so a refusal comes before the body.
- 201 `{"id":"3","size":48200000}` means received, not imported. AMR then asks on the phone what to call it, as after picking a file; files that arrive within a second or so of one another are one import. The result is not reported back.
- The name is a label. It loses folders and forbidden characters and is never used as a path; the file is stored under a number.
- What can be sent is what AMR can import: archives, `.ab`, archives of AMR. Mira should send the untouched Android bundle from `OriginalBundles`, zipped with its previews when there are several, and versions made on the PC as pictures.

`POST /v1/presets` with a document of `preset-exchange.md`, section 2 (at most 4 MB): 201 `{"added":1}`. They are added to the list, nothing is switched.

There is no request that deletes, renames, switches or applies anything.

## 4. For the Mira side

1. A page with the phones found by mDNS and a field for an address; then the code. `GET /v1/hello` checks both and the protocol number.
2. Two lists by operator: only on the phone, only on the computer. The sections above cover both directions.
3. Expect the phone to stop answering at any time: the page may be left. Keep what was finished and continue with `Range`.
4. Tested against a loopback server in `TransferServerTest`; a client can be tested the same way by running that server.
